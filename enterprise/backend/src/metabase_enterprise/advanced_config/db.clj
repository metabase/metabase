(ns metabase-enterprise.advanced-config.db
  "Application database queries for the advanced-config module, so no other namespace in the module runs a query itself."
  (:require
   [metabase.api-keys.schema :as api-keys.schema]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.users.schema :as users.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.schema :as warehouses.schema]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize]))

(mu/defn query-executions-between-reducible
  "Reducible of the raw query execution rows with `started_at` in `[start, end)`, newest first."
  [start :- ms/TemporalInstant
   end   :- ms/TemporalInstant]
  ;; A bare range on `started_at` lets the DB use the `started_at` index and partition pruning.
  (mdb/streaming-reducible
   ;; `streaming-reducible` sets a fetch size of 500 so rows stream via a cursor; realize each row before the cursor moves on.
   (fn [conn]
     (eduction (map t2.realize/realize)
               (t2/reducible-select :conn conn :query_execution
                                    {:order-by [[:started_at :desc]]
                                     :where    [:and
                                                [:>= :started_at start]
                                                [:< :started_at end]]})))))

(mu/defn api-key-by-name
  "The ApiKey named `api-key-name`, or nil."
  [api-key-name :- :string]
  (t2/select-one :model/ApiKey :name api-key-name))

(mu/defn api-key-prefix-exists?
  "Whether an ApiKey with `prefix` exists."
  [prefix :- :string]
  (t2/exists? :model/ApiKey :key_prefix prefix))

(mu/defn insert-api-key!
  "Insert `api-key` and return the new instance. `::api-keys/unhashed-key` has a special meaning to the ApiKey
  model's before-insert hook: it is hashed into `:key` and used to derive `:key_prefix`."
  [api-key :- ::api-keys.schema/api-key.create]
  (t2/insert-returning-instance! :model/ApiKey api-key))

(mu/defn user-by-email
  "The User with `email`, or nil."
  [email :- :string]
  (t2/select-one :model/User :email email))

(mu/defn user-columns-by-email
  "The `columns` of the User with `email`, or nil."
  [columns :- [:sequential :keyword]
   email :- :string]
  (t2/select-one (into [:model/User] columns) :email email))

(mu/defn insert-user!
  "Insert `user` and return the new instance."
  [user :- ::users.schema/user.update]
  (t2/insert-returning-instance! :model/User user))

(mu/defn update-user!
  "Apply `changes` to the User with `user-id`."
  [user-id :- ::lib.schema.id/user
   changes :- ::users.schema/user.update]
  (t2/update! :model/User :id user-id changes))

(mu/defn sample-database-exists?
  "Whether the sample Database exists."
  []
  (t2/exists? :model/Database :is_sample true))

(mu/defn database-by-name
  "The `:id` and `:is_stub` of the Database named `database-name`, or nil."
  [database-name :- :string]
  (t2/select-one [:model/Database :id :is_stub] :name database-name))

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id [:auto/param database-id]))

(mu/defn insert-database!
  "Insert `database` and return the new instance."
  [database :- ::warehouses.schema/database.update]
  (t2/insert-returning-instance! :model/Database database))

(mu/defn update-database!
  "Apply `changes` to the Database with `database-id`."
  [database-id :- ::lib.schema.id/database
   changes :- ::warehouses.schema/database.update]
  (t2/update! :model/Database :id database-id changes))

(mu/defn delete-database!
  "Delete the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/delete! :model/Database :id database-id))
