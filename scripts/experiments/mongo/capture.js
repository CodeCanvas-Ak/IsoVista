function captureDuty(input, name, emit) {
  if (!input || (input.schedule !== 'concurrent' && input.schedule !== 'staggered' && input.schedule !== 'serial')) {
    throw new Error('invalid schedule');
  }
  if (input.doctors !== 2 && input.doctors !== 3) {
    throw new Error('invalid doctors');
  }

  const mongo = db.getMongo();
  const testDb = mongo.getDB('dbtest');
  const coll = testDb.getCollection(name);
  const schedules = {
    concurrent: ['a_update', 'b_update', 'a_count', 'b_count', 'a_end', 'b_end'],
    staggered: ['a_update', 'b_update', 'a_count', 'a_end', 'b_count', 'b_end'],
    serial: ['a_update', 'a_count', 'a_end', 'b_update', 'b_count', 'b_end']
  };
  const tx = {
    a: { doctor: 1, session: null, canCommit: false },
    b: { doctor: 2, session: null, canCommit: false }
  };
  let created = false;

  function roster(event) {
    const docs = coll.find({}).readConcern('majority').sort({ _id: 1 }).toArray();
    const onDuty = docs.filter(d => d.onDuty === true).map(d => d._id);
    const reserve = docs.filter(d => d.onDuty === false).map(d => d._id);
    if (docs.length !== input.doctors || onDuty.length + reserve.length !== docs.length) {
      throw Error('Invalid roster');
    }
    emit({ event, input, onDuty, reserve, complete: true });
  }

  function runStep(step) {
    const tag = step.charAt(0);
    const action = step.slice(2);
    const state = tx[tag];

    if (action === 'update') {
      state.session = mongo.startSession();
      state.session.startTransaction({
        readConcern: { level: 'snapshot' },
        writeConcern: { w: 'majority' },
        readPreference: 'primary'
      });
      state.collection = state.session.getDatabase('dbtest').getCollection(name);
      const res = state.collection.updateOne(
        { _id: state.doctor, onDuty: true },
        { $set: { onDuty: false } }
      );
      if (res.acknowledged !== true || res.matchedCount !== 1 || res.modifiedCount !== 1) {
        throw new Error(tag + '_update failed');
      }
      emit({ event: tag + '_update', doctor: state.doctor, affected: res.modifiedCount, complete: true });
      return;
    }

    if (action === 'count') {
      const onDuty = state.collection.find({ onDuty: true }).sort({ _id: 1 }).toArray().map(d => d._id);
      state.canCommit = onDuty.length > 0;
      emit({ event: tag + '_count', count: onDuty.length, onDuty: onDuty, complete: true });
      return;
    }

    if (action === 'end') {
      if (state.canCommit) {
        state.session.commitTransaction();
        emit({ event: tag + '_end', outcome: 'committed', complete: true });
      } else {
        state.session.abortTransaction();
        emit({ event: tag + '_end', outcome: 'rolled_back', complete: true });
      }
      return;
    }

    throw new Error('invalid schedule step: ' + step);
  }

  try {
    testDb.createCollection(name);
    created = true;

    const seed = [];
    for (let i = 1; i <= input.doctors; i += 1) {
      seed.push({ _id: i, onDuty: true });
    }
    const insertRes = coll.insertMany(seed, { ordered: true, writeConcern: { w: 'majority' } });
    if (insertRes.acknowledged !== true || Object.keys(insertRes.insertedIds).length !== input.doctors) {
      throw new Error('initial insert failed');
    }

    roster('initial');

    const order = schedules[input.schedule];
    for (let i = 0; i < order.length; i += 1) {
      runStep(order[i]);
    }

    roster('final');
  } finally {
    try {
      if (tx.a.session) tx.a.session.endSession();
    } finally {
      try {
        if (tx.b.session) tx.b.session.endSession();
      } finally {
        if (created) coll.drop();
      }
    }
  }
}
