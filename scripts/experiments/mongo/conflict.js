function conflictControl(name) {
  const col = db.getCollection(name);
  const txnOptions = {
    readConcern: { level: "snapshot" },
    writeConcern: { w: "majority" }
  };
  db.createCollection(name);
  let sA, sB;
  try {
    col.insertOne({ _id: 1, v: 0 }, { writeConcern: txnOptions.writeConcern });
    sA = db.getMongo().startSession();
    sB = db.getMongo().startSession();
    const aCol = sA.getDatabase(db.getName()).getCollection(name);
    const bCol = sB.getDatabase(db.getName()).getCollection(name);
    sA.startTransaction(txnOptions);
    const initial = aCol.findOne({ _id: 1 }).v;
    if (initial !== 0) throw Error("Invalid initial snapshot");

    const bRes = bCol.updateOne(
      { _id: 1 }, { $set: { v: 2 } }, { writeConcern: txnOptions.writeConcern }
    );
    if (!bRes.acknowledged || bRes.modifiedCount !== 1) throw Error("B majority write failed");

    let conflict;
    try {
      aCol.updateOne({ _id: 1 }, { $set: { v: 1 } });
    } catch (err) {
      if (err.code !== 112 || !err.errorLabels.includes("TransientTransactionError") ||
          err.errorLabels.includes("UnknownTransactionCommitResult")) throw err;
      conflict = { code: err.code, labels: err.errorLabels };
    }
    if (!conflict) throw Error("Stale write succeeded");
    sA.abortTransaction();

    sA.startTransaction(txnOptions);
    const retryRead = aCol.findOne({ _id: 1 }).v;
    if (retryRead !== 2) throw Error("Retry did not observe B");
    const update = aCol.updateOne({ _id: 1 }, { $set: { v: 3 } });
    if (update.modifiedCount !== 1) throw Error("Retry write failed");
    // A commit error must propagate, never trigger a fresh transaction.
    sA.commitTransaction();
    const final = col.find({ _id: 1 }).readConcern("majority").next().v;
    return { initial, ...conflict, retryRead, final };
  } finally {
    try {
      if (sA) sA.endSession();
    } finally {
      try {
        if (sB) sB.endSession();
      } finally {
        col.drop();
      }
    }
  }
}
