(ns metabase.warehouses.serialization
  "The SerDes of Databases."
  (:require
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.premium-features.core :as premium-features]
   [metabase.warehouses.db :as warehouses.db]
   [metabase.warehouses.schema :as warehouses.schema]))

(set! *warn-on-reflection* true)

(defn import-dependencies
  "The router Database each of the Database `entities` depends on, if any."
  [entities]
  (mapv (fn [{:keys [router_database_id]}]
          (cond-> #{} router_database_id (conj [:model/Database router_database_id])))
        entities))

(defn import-complete
  "A transform fn importing every value as `\"complete\"`."
  [_store _entities values _opts]
  (mapv (constantly "complete") values))

(defn import-false
  "A transform fn importing every value as `false`."
  [_store _entities values _opts]
  (mapv (constantly false) values))

(def ^:private instance-local-settings
  "Database-local settings that are about this instance's warehouse, not content: an export leaves them out, and an
  import keeps the values of the database it updates. A copied workspace schema would point the target's transforms
  at another schema while its remap rows still point at the old one."
  [:database-workspace-schema
   :database-transform-table-remapping-enabled
   :database-transform-table-remapping-schema])

(defn- export-settings
  "Exports the `:settings` of Databases without [[instance-local-settings]]."
  [_store _rows values _opts]
  (mapv #(if (map? %) (not-empty (apply dissoc % instance-local-settings)) %) values))

(defn- import-settings
  "Imports the `:settings` of Databases normalized by their schema, keeping the [[instance-local-settings]] of the
  Databases they update, and the raw ciphertext of settings the model could not decrypt as it is."
  [_store entities values _opts]
  (let [name->target (warehouses.db/database-settings-by-name (into [] (keep :name) entities))]
    (mapv (fn [{db-name :name} settings]
            (let [settings (lib/normalize [:maybe ::warehouses.schema/database.settings] settings)
                  target   (name->target db-name)
                  kept     (when (map? target) (select-keys target instance-local-settings))]
              ;; nil when the exported Database had only instance-local settings
              (if (or (map? settings) (nil? settings))
                (not-empty (merge (apply dissoc settings instance-local-settings) kept))
                settings)))
          entities values)))

(def settings-transform
  "The serialization transform of the `:settings` of Databases, which leaves out [[instance-local-settings]]."
  {:export export-settings
   :import import-settings})

(defn storage-paths
  "The storage path of each of the Database `entities`, a directory for the database with a same-named file inside."
  [entities _ctx]
  (mapv (fn [{:keys [name]}]
          [{:label "databases"} {:label name :key name} {:label name :key name}])
        entities))

(defn assert-not-h2!
  "Validate db is not h2 for serialization import"
  [row]
  (when (= :h2 (keyword (:engine row)))
    (throw (ex-info "h2 is not supported for serialization import"
                    {:engine (:engine row) :name (:name row)}))))

(defn assert-sqlite-not-hosted!
  "Refuse to import a SQLite Database on a hosted instance. SQLite is blocked as a warehouse on Metabase Cloud (only
  the bundled Sample Database, which serdes never exports, is allowed); serialization import is the one write path
  that never tests the connection, so without this an archive could persist a SQLite row whose attacker-chosen `:db`
  path is later opened by sync. Mirrors [[assert-not-h2!]]. Self-hosted instances import SQLite normally."
  [row]
  (when (and (= :sqlite (keyword (:engine row)))
             (premium-features/is-hosted?))
    (throw (ex-info "SQLite is not available as a data warehouse on Metabase Cloud."
                    {:engine (:engine row) :name (:name row) :status-code 400}))))

(defn- keep-local-audit-columns
  "The load `item` of a Database, keeping the local values of `is_audit` and of the columns its entity lacks when it
  updates the internal analytics Database, whose engine, details and timezone belong to this instance."
  [{:keys [entity local] :as item}]
  (if (:is_audit local)
    (update item :row #(apply dissoc % :is_audit (remove (set (keys entity)) (keys %))))
    item))

(defn check-imported-row
  "Refuse the Database `row` of an import when it is H2, or SQLite on a hosted instance."
  [row]
  (assert-not-h2! row)
  (assert-sqlite-not-hosted! row))

(defn sanitized-row
  "The Database `row` of an import with its connection details sanitized by its driver."
  [row]
  (cond-> row
    (:details row)            (update :details driver/sanitize-db-details)
    (:write_data_details row) (update :write_data_details driver/sanitize-db-details)
    (:admin_details row)      (update :admin_details driver/sanitize-db-details)))

(defn before-load
  "The Database load `items`, keeping the local values of the internal analytics Database's instance columns."
  [items]
  (mapv keep-local-audit-columns items))
