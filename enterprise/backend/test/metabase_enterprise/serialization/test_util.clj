(ns metabase-enterprise.serialization.test-util
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-migrations-test.impl :as schema-migrations-test.impl]
   [metabase.collections.models.collection :as collection]
   [metabase.native-query-snippets.models.native-query-snippet :as native-query-snippet]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.impl :as data.impl]
   [metabase.util.files :as u.files]
   [next.jdbc]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; TODO -- this is a bad name, how is anyone supposed to know what this does without reading the docstring?
(defmacro with-temp-dpc
  "Wraps with-temp*, but binding `*allow-deleting-personal-collections*` to true so that temporary personal collections
  can still be deleted."
  [model-bindings & body]
  `(binding [collection/*allow-deleting-personal-collections* true]
     (mt/with-temp ~model-bindings ~@body)))

(defn create! [model & {:as properties}]
  (let [row (merge (mt/with-temp-defaults model) properties)
        row (cond-> row
              (and (= :model/NativeQuerySnippet model) (not (contains? properties :template_tags)))
              (assoc :template_tags (#'native-query-snippet/snippet-template-tags
                                     row (#'native-query-snippet/name->id [row])))

              (and (= :model/Action model) (:model_id row) (not (contains? properties :collection_id)))
              (assoc :collection_id (t2/select-one-fn :collection_id :model/Card :id (:model_id row))))]
    (first (t2/insert-returning-instances! model row))))

(defn -data-source-url [^metabase.app_db.data_source.DataSource data-source]
  (.url data-source))

;; TODO (Cam 2026-03-30) -- give this a clearer name, like `with-current-h2-app-db`
(defmacro with-db
  "Execute `body` with the current app DB bound to an H2 `data-source`."
  [data-source & body]
  `(mdb/with-application-db (mdb.connection/application-db :h2 ~data-source)
     (with-open [conn# (.getConnection (mdb.connection/current-application-db))]
       (binding [t2.conn/*current-connectable* conn#]
         ;; TODO mt/with-empty-h2-app-db! also rebinds some perms-group/* - do we want to do that too?
         ;;   redefs not great for parallelism
         (testing (format "\nApp DB = %s" (pr-str (-data-source-url ~data-source)))
           ~@body)))))

(defn- do-with-in-memory-h2-db [f]
  (schema-migrations-test.impl/do-with-temp-empty-app-db*
   :h2
   (fn [^javax.sql.DataSource data-source]
     ;; DB should stay open as long as `conn` is held open.
     (with-open [_conn (.getConnection data-source)]
       (next.jdbc/execute! data-source ["RUNSCRIPT FROM ?" (str @data/h2-app-db-script-empty)])
       (with-db data-source (mdb/finish-db-setup!))
       ;; These app DBs should contain only data loaded by the test. Prevent `with-temp` from prewarming the
       ;; test-data Database, which would add an unexpected Database to serialization extracts.
       (binding [data.impl/*skip-dataset-prewarm?* true]
         (f data-source))))))

(defn do-with-dbs
  "Given a function with the given arity, create an in-memory db for each argument and then call the fn with these dbs"
  [arity f]
  (if (zero? arity)
    (f)
    (recur (dec arity)
           (fn [& args]
             (do-with-in-memory-h2-db
              (fn [data-source]
                (apply f data-source args)))))))

(defmacro with-dbs
  "Create and set up in-memory H2 application databases for each symbol in the bindings vector, each of which is then
  bound to the corresponding data-source when executing the body. You can then use [[with-db]] to make any of these
  data-sources the current application database.

  This is particularly useful for load/dump/serialization tests, where you need both a source and application db."
  {:style/indent [:defn]}
  [bindings & body]
  (let [arity (count bindings)
        bindings (mapv (fn [binding]
                         (vary-meta binding assoc :tag 'javax.sql.DataSource))
                       bindings)]
    `(do-with-dbs ~arity (fn ~bindings ~@body))))

(defn random-dump-dir [prefix]
  (str (u.files/get-path (System/getProperty "java.io.tmpdir") prefix (mt/random-name))))

(defn do-with-random-dump-dir [prefix f]
  (let [dump-dir (random-dump-dir (or prefix ""))]
    (testing (format "\nDump dir = %s\n" (pr-str dump-dir))
      (try
        (f dump-dir)
        (finally
          (when (.exists (io/file dump-dir))
            (.delete (io/file dump-dir))))))))

(defmacro with-random-dump-dir {:style/indent 1} [[dump-dir-binding prefix] & body]
  `(do-with-random-dump-dir ~prefix (fn [~dump-dir-binding] ~@body)))

(defn extract-one
  "The first exported `model-name` entity matching `where`: its primary key, its entity id, a Honey SQL clause, or nil."
  [model-name where]
  (let [model (keyword "model" model-name)
        pk    (first (t2/primary-keys model))
        rows  (t2/select model {:where    (cond
                                            (nil? where)    nil
                                            (number? where) [:= pk where]
                                            (string? where) [:= :entity_id where]
                                            :else           where)
                                :order-by [[pk :asc]]
                                :limit    1})]
    (first (into [] (serialization/export model rows)))))

(defn ingestion-in-memory
  "An Ingestable serving the exported `entities` under their keys."
  [entities]
  (let [by-key (into {} (map (juxt serialization/key-of identity)) entities)]
    (reify serdes.ingest/Ingestable
      (ingest-list [_] (map serialization/key-of entities))
      (ingest-many [_ ks] (mapv by-key ks))
      (ingest-errors [_] []))))
