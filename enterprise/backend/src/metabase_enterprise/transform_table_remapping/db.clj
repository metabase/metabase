(ns ^{:instrument/args true} metabase-enterprise.transform-table-remapping.db
  "App DB queries of the table remapping module."
  (:require
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn active-table-names-in-schema :- [:set :string]
  "The set of those of `candidate-names` that name an active Table of the Database with `database-id` in `schema`."
  [database-id     :- ::lib.schema.id/database
   schema          :- :string
   candidate-names :- [:sequential :string]]
  (set (app-db/select-batched-set #(t2/select-fn-set :name :model/Table
                                                     :db_id database-id :schema schema :active true :name [:in %])
                                  candidate-names)))
