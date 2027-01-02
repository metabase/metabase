(ns ^{:instrument/args true} metabase-enterprise.database-replication.db
  "Application database queries for the database-replication module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn do-with-database-locked
  "Call `(f stub?)` in a transaction that holds the lock on the Database row with `database-id`, where `stub?` is the
  row's `is_stub`, and return what it returns."
  [database-id :- ::lib.schema.id/database
   f           :- fn?]
  (t2/with-transaction [_conn]
    (f (boolean (:is_stub (t2/query-one {:select [:is_stub]
                                         :from   [(t2/table-name :model/Database)]
                                         :where  [:= :id database-id]
                                         :for    [:update]}))))))
