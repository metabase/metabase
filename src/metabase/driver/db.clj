(ns metabase.driver.db
  "Application database queries for the driver module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [toucan2.core :as t2]))

(mu/defn databases
  "Every Database."
  []
  (t2/select :model/Database))

(mu/defn database-exists?
  "Whether the Database with `database-id` exists."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/Database :id database-id))

(mu/defn table-field-names
  "The names of the Fields of the Table with `table-id`."
  [table-id :- ::lib.schema.id/table]
  (t2/select-fn-vec :name [:model/Field :name] :table_id table-id))

(mu/defn json-field-names-with-unfolding-disabled
  "The names of the JSON Fields of the Table with `table-id` that have JSON unfolding disabled."
  [table-id :- ::lib.schema.id/table]
  (t2/select-fn-set :name [:model/Field :name]
                    :table_id table-id
                    :base_type :type/JSON
                    :json_unfolding false))

(mu/defn sensitive-field-names
  "The names of the Fields of the Table with `table-id` that are sensitive (\"Do not include\")."
  [table-id :- ::lib.schema.id/table]
  (t2/select-fn-set :name [:model/Field :name]
                    :table_id table-id
                    :visibility_type :sensitive))
