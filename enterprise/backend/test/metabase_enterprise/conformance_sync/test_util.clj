(ns metabase-enterprise.conformance-sync.test-util
  "Helpers for the tests that sync a blank one-off H2 database with the `:conformance-sync` feature."
  (:require
   [clojure.java.jdbc :as jdbc]
   [metabase.test :as mt]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defmacro with-blank-db
  "Run `body` with the `:conformance-sync` feature, against a blank one-off H2 database."
  [& body]
  `(mt/with-premium-features #{:conformance-sync}
     (one-off-dbs/with-blank-db
       ~@body)))

(defn exec!
  "Run the SQL `statements` against the one-off H2 database."
  [& statements]
  (doseq [statement statements]
    (jdbc/execute! one-off-dbs/*conn* [statement])))

(defn table-id
  "The id of the synced Table `schema`.`table-name` of the one-off database."
  [schema table-name]
  (t2/select-one-pk :model/Table :db_id (mt/id) :schema schema :name table-name))

(defn field
  "The synced Field `field-name` of the Table `schema`.`table-name`."
  [schema table-name field-name]
  (t2/select-one :model/Field :table_id (table-id schema table-name) :name field-name))

(defn field-values
  "The stored full FieldValues of the Field with `field-id`."
  [field-id]
  (:values (t2/select-one :model/FieldValues :field_id field-id :type :full)))

(defn api-values
  "The values that `GET /api/field/:id/values` gives an admin."
  [field-id]
  (:values (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))
