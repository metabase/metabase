(ns metabase.transforms-base.output
  "What a transform run writes to: the target that the transform names, or the copy of it that a remote sync worktree
  has in its workspace. The code of a run asks its output, and does not need to know which one it has."
  (:require
   [potemkin :as p]))

(set! *warn-on-reflection* true)

(p/defprotocol+ TransformOutput
  "The table that the runs of one transform write in the remote sync worktree they run in."
  (write-target [output]
    "The target map of the table that a run writes: the transform's target, or one with another schema and name.")
  (check-current! [output]
    "Throws a 409 when the transform now writes somewhere else, since its worktree's workspace changed. Otherwise that
    stays as it is until the current transaction ends.")
  (written! [output]
    "Called when a run's write has returned, so that the worktree reads what it wrote. Can be repeated. Throws a 409 as
    [[check-current!]] does.")
  (sync! [output]
    "Syncs the table that a run wrote, so that the worktree shows it. Returns the Table row of the transform's target,
    or nil when the sync did not make one.")
  (dropped! [output]
    "Called when the table was dropped, so that nothing reads it any more."))
