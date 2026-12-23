(ns metabase-enterprise.workspaces.table-copy
  "The copy of a table that a transform run in a remote sync worktree wrote into the worktree's workspace. Sync describes
  the copy as an ordinary Table at its place in the warehouse, and the remapping links that Table to the one that the
  copy stands in for, whose ids the worktree reads the copy under."
  (:require
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.core :as sync]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(mr/def ::place
  [:map {:closed true}
   [:schema [:maybe :string]]
   [:name   :string]])

(mu/defn- sync-and-link!
  "[[sync-copy!]], which throws when it fails."
  [database :- ::lib.schema.metadata/database
   target   :- ::place
   copy     :- ::place]
  (let [table      (sync/ensure-table! database (assoc target
                                                       :is_writable    false
                                                       :data_authority :computed
                                                       :data_source    :metabase-transform))
        copy-table (sync/ensure-table! database copy)]
    (sync/sync-table! copy-table)
    ;; the Fields come before the link, since a linked table shows only the columns that have a Field
    (cond
      (not (sync/ensure-fields-of-copy! table copy-table))
      (log/warnf "Sync found no columns in %s.%s of Database %d, so the worktree does not show the output of the run"
                 (:schema copy) (:name copy) (:id database))

      (not (ws.table-remapping/link-transform-target-mapping! (:id database) target copy (:id table) (:id copy-table)))
      (log/warnf "%s.%s in Database %d is no longer remapped, so its copy is not linked"
                 (:schema target) (:name target) (:id database)))
    table))

(mu/defn sync-copy! :- [:maybe :metabase.warehouse-schema.schema/table]
  "Sync `copy`, the table of `database` that a transform run wrote in place of `target`, and link the remapping of
  `target` to it. Returns the Table of `target`, inserted inactive when `database` has none, and with an inactive Field
  for each column of the copy that it had no Field of. Returns the Table too when the sync finds no copy, and nil when a
  step fails. Does not throw: a copy that is not synced is logged, which does not fail the run, and the worktree then
  reads the columns of `target` as stored."
  [database :- ::lib.schema.metadata/database
   target   :- ::place
   copy     :- ::place]
  (try
    (sync-and-link! database target copy)
    (catch Throwable e
      ;; an interrupt is for the caller too, which this function does not throw to
      (when (some #(instance? InterruptedException %) (u/full-exception-chain e))
        (.interrupt (Thread/currentThread)))
      (log/warnf e "The copy of %s.%s in Database %d could not be synced"
                 (:schema target) (:name target) (:id database))
      nil)))
