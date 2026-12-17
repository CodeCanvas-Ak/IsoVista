// Run only inside the disposable replica set created by mongo_duty.py.
function publish(record) {
    print("DUTY: " + JSON.stringify(record));
}

function primary() {
    for (let i = 0; i < 60; ++i) {
        const status = db.adminCommand({replSetGetStatus: 1});
        if (status.set === "duty" && status.members.length === 3 &&
            status.members.filter(m => m.stateStr === "SECONDARY").length === 2 &&
            status.members.every(m => m.health === 1)) {
            const leader = status.members.find(m => m.stateStr === "PRIMARY");
            if (leader) return leader.name;
        }
        sleep(500);
    }
    throw Error("Expected a healthy primary and two secondaries");
}

function election(name) {
    const before = primary();
    const session = db.getMongo().startSession();
    const table = db.getCollection(name);
    const wc = {w: "majority", wtimeout: 10000};
    db.createCollection(name);
    try {
        table.insertOne({_id: 1, v: 0}, {writeConcern: wc});
        session.startTransaction({readConcern: {level: "snapshot"}, writeConcern: wc});
        const writer = session.getDatabase("dbtest").getCollection(name);
        if (writer.updateOne({_id: 1}, {$set: {v: 1}}).modifiedCount !== 1) throw Error("Missing write");
        // No commit is requested. Interrupt the live transaction, then try to continue it.
        db.adminCommand({replSetStepDown: 60, secondaryCatchUpPeriodSecs: 10});
        const after = primary();
        let failure;
        try {
            writer.updateOne({_id: 1}, {$set: {v: 2}});
        } catch (e) {
            failure = {code: e.code, labels: e.errorLabels};
        }
        if (!failure || after === before) throw Error("Transaction survived stepdown");
        session.abortTransaction();
        const prior = table.find({_id: 1}).readConcern("majority").next().v;
        table.updateOne({_id: 1}, {$set: {v: 3}}, {writeConcern: wc});
        const recovered = table.find({_id: 1}).readConcern("majority").next().v;
        return {before, after, ...failure, prior, recovered};
    } finally {
        session.endSession();
        table.drop();
    }
}

function controls() {
    const failover = election("election_" + new ObjectId().toHexString());
    const conflict = conflictControl("conflict_" + new ObjectId().toHexString());
    publish({failover, conflict, remaining: db.getCollectionNames()});
}

function runDuty(input) {
    const leader = primary();
    const name = "shift_" + new ObjectId().toHexString();
    publish({primary: leader, database_version: db.version(), driver_version: version()});
    const start = process.hrtime.bigint();
    function record(event) {
        const item = {event, elapsed_ns: Number(process.hrtime.bigint() - start)};
        if (event.event.endsWith("_update")) {
            const active = db.getSiblingDB("admin").aggregate([
                {$currentOp: {allUsers: true, idleSessions: true}},
                {$match: {"transaction.parameters.autocommit": false}},
                {$project: {_id: 0, level: "$transaction.parameters.readConcern.level"}}
            ]).toArray();
            item.snapshot_sessions = active.filter(x => x.level === "snapshot").length;
        }
        publish(item);
    }
    captureDuty(input, name, record);
    publish({remaining: db.getCollectionNames(), final_primary: primary()});
}
