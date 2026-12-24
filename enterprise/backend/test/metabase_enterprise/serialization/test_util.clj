(ns metabase-enterprise.serialization.test-util
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.ingest :as serdes.ingest]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-migrations-test.impl :as schema-migrations-test.impl]
   [metabase.native-query-snippets.models.native-query-snippet :as native-query-snippet]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.impl :as data.impl]
   [metabase.util.compress :as u.compress]
   [metabase.util.files :as u.files]
   [next.jdbc]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn create! [model & {:as properties}]
  (let [row (merge (mt/with-temp-defaults model) properties)
        row (cond-> row
              (and (= :model/NativeQuerySnippet model) (not (contains? properties :template_tags)))
              (assoc :template_tags (#'native-query-snippet/snippet-template-tags
                                     row (#'native-query-snippet/name->id [row])))

              (and (= :model/Action model) (:model_id row) (not (contains? properties :collection_id)))
              (assoc :collection_id (t2/select-one-fn :collection_id :model/Card :id (:model_id row))))]
    (first (t2/insert-returning-instances! model row))))

;; TODO (Cam 2026-03-30) -- give this a clearer name, like `with-current-h2-app-db`

(defmacro with-db
  "Run `body` with one of the H2 application databases created by [[with-dbs]]."
  [app-db & body]
  `(mdb/with-application-db ~app-db
     (with-open [conn# (.getConnection (mdb/app-db))]
       (binding [t2.conn/*current-connectable* conn#]
         ;; TODO mt/with-empty-h2-app-db! also rebinds some perms-group/* - do we want to do that too?
         ;;   redefs not great for parallelism
         (testing (format "\nApp DB = %s" (pr-str (-> conn# .getMetaData .getURL)))
           ~@body)))))

(defn- do-with-in-memory-h2-db [f]
  (schema-migrations-test.impl/do-with-temp-empty-app-db*
   :h2
   (fn [^javax.sql.DataSource data-source]
     ;; Keep the in-memory database alive between calls to with-db.
     (with-open [conn (.getConnection data-source)]
       (next.jdbc/execute! conn ["RUNSCRIPT FROM ?" (str @data/h2-app-db-script-empty)])
       (let [app-db (mdb/application-db :h2 data-source)]
         (mdb/with-application-db app-db
           (mdb/finish-db-setup!))
         ;; Prewarming would add an unexpected Database to serialization extracts.
         (binding [data.impl/*skip-dataset-prewarm?* true]
           (f app-db)))))))

(defn do-with-dbs
  "Given a function with the given arity, create an in-memory db for each argument and then call the fn with these dbs"
  [arity f]
  (if (zero? arity)
    (f)
    (recur (dec arity)
           (fn [& args]
             (do-with-in-memory-h2-db
              (fn [app-db]
                (apply f app-db args)))))))

(defmacro with-dbs
  "Bind each symbol to a fresh, initialized H2 application database. Use [[with-db]] to switch between them."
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
      (ingest-errors [_] [])
      (ingest-path [_ _k] nil))))

(defn write-files
  "Writes `files`, a map from path to text or bytes, under the directory `dir`."
  [dir files]
  (doseq [[path content] files
          :let           [file (io/file dir path)]]
    (io/make-parents file)
    (io/copy content file)))

(defn post-bytes
  "The response to the bytes `archive` that `user` sends to the SerDes `endpoint`."
  [user status endpoint archive]
  (mt/user-http-request user :post status (str "ee/serialization/" endpoint)
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        {:file archive}))

(defn post-archive
  "The response to `files`, a map from paths to texts, that an admin sends to the SerDes `endpoint` as an archive."
  [status endpoint files]
  (post-bytes :crowberto status endpoint
              (u.compress/tgz-bytes
               (into {} (map (fn [[path text]] [(str "export/" path) (.getBytes ^String text "UTF-8")])) files))))

(defn unpacked
  "The text of each file of the `archive` of a response, by path under its one directory."
  [archive]
  (into (sorted-map)
        (for [[path content] (u.compress/untgz-files archive)]
          [(subs path (inc (str/index-of path "/"))) (String. ^bytes content "UTF-8")])))
