(ns metabase.warehouses.serialization
  "The SerDes of Databases."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.util.log :as log]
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

(defn- exported-settings
  "The `settings` of a Database that serialization carries."
  [settings]
  (m/filter-keys setting/database-value-exportable? settings))

(defn- local-settings
  "The `settings` of a Database that stay on its instance: those not marked `:export?`, and those that no setting is
  registered for, like the ones of another version."
  [settings]
  (m/remove-keys setting/database-value-exportable? settings))

(defn- warn-of-unknown-settings!
  "Logs the names in the maps among `values` that no setting has, whose values an export leaves out."
  [values]
  (when-let [unknown (not-empty (into (sorted-set)
                                      (comp (filter map?) (mapcat keys) (remove setting/registered?))
                                      values))]
    (log/warnf "Not exporting the values of unknown Database settings: %s" (str/join ", " (map name unknown)))))

(defn- export-settings
  "Exports the `:settings` of Databases without their [[local-settings]]."
  [_store _rows values _opts]
  (warn-of-unknown-settings! values)
  (mapv #(if (map? %) (not-empty (exported-settings %)) %) values))

(defn- import-settings
  "Imports the `:settings` of Databases, normalized by their schema and without those an export leaves out.
  Raw ciphertext, of settings the model could not decrypt, is imported as it is.
  The [[local-settings]] of the Databases they update are added by [[before-load]]."
  [_store _entities values _opts]
  (mapv (fn [value]
          (let [settings (lib/normalize [:maybe ::warehouses.schema/database.settings] value)]
            (if (map? settings)
              (not-empty (exported-settings settings))
              settings)))
        values))

(def settings-transform
  "The serialization transform of the `:settings` of Databases, which leaves out their [[local-settings]]."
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

(defn- keep-local-settings
  "The load `item` of a Database, keeping the [[local-settings]] of the Database it updates."
  [{:keys [row local] :as item}]
  (let [settings (:settings row)
        kept     (when (map? (:settings local))
                   (local-settings (:settings local)))]
    (cond-> item
      (and (seq kept) (or (nil? settings) (map? settings)))
      (assoc-in [:row :settings] (merge settings kept)))))

(defn before-load
  "The Database load `items`, keeping what belongs to this instance.
  Each Database keeps the settings that an export leaves out.
  The internal analytics Database also keeps the columns its entity lacks."
  [items]
  ;; Settings go first: the other step drops `:settings` from the row when the entity has none, which keeps them all.
  ;; Adding the local settings after that would replace all of them with only those.
  (mapv (comp keep-local-audit-columns keep-local-settings) items))
