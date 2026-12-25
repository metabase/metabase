(ns metabase-enterprise.serialization.api-test
  "Tests of the parameters, permissions, errors and events of the SerDes endpoints, over a few entities. What the
  endpoints do to the entities is in [[metabase-enterprise.serialization.corpus-test]]."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.archive :as archive]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.compress :as u.compress]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defmacro ^:private do-in-empty-app-db
  "Evaluates `body` in an empty app DB with the feature that the endpoints need."
  [& body]
  `(mt/with-premium-features #{:serialization}
     (search.tu/with-index-disabled
       (mt/with-empty-h2-app-db!
         ~@body))))

(defn- export
  "The response to an export with `params`, with the status `status`."
  [status params]
  (apply mt/user-http-request :crowberto :post status "ee/serialization/export" {} (mapcat identity params)))

(defn- built-in?
  "Whether the file at `path` is in every export: the log, or an entity that each instance has."
  [path]
  (or (= "export.log" path)
      (str/starts-with? path "transforms/")
      (str/starts-with? path "python_libraries/")))

(defn- exported-files
  "The files of an export with `params`, without the [[built-in?]] ones."
  [params]
  (into (sorted-map) (remove (comp built-in? key)) (ts/unpacked (export 200 params))))

(def ^:private first-id "first_collection_0000")
(def ^:private second-id "second_collection_000")

(def ^:private first-files #{"collections/main/first.yaml" "collections/main/first/in_first.yaml"})
(def ^:private second-files #{"collections/main/second.yaml" "collections/main/second/in_second.yaml"})
(def ^:private root-files #{"collections/main/in_root.yaml"})
(def ^:private content-files (into root-files cat [first-files second-files]))
(def ^:private field-values-files
  #{"databases/data/schemas/public/tables/orders/fields/status___fieldvalues.yaml"})
(def ^:private data-model-files
  #{"databases/data/data.yaml"
    "databases/data/schemas/public/tables/orders/orders.yaml"
    "databases/data/schemas/public/tables/orders/fields/status.yaml"})

(defn- insert-entities!
  "Inserts the entities that [[export-parameters-test]] exports, and returns the primary key of the first Collection.
  `mt/with-temp` would add the test Database too, since the defaults of a Table refer to it."
  []
  (let [first-pk  (t2/insert-returning-pk! :model/Collection {:name "First" :entity_id first-id})
        second-pk (t2/insert-returning-pk! :model/Collection {:name "Second" :entity_id second-id})
        dashboard {:creator_id (mt/user->id :crowberto) :parameters []}
        db-id     (t2/insert-returning-pk! :model/Database {:name "Data" :engine :postgres :details {}})
        table-id  (t2/insert-returning-pk! :model/Table {:name "orders" :schema "public" :db_id db-id :active true})
        field-id  (t2/insert-returning-pk! :model/Field {:name          "status"
                                                         :table_id      table-id
                                                         :base_type     :type/Text
                                                         :database_type "text"})]
    (t2/insert! :model/FieldValues {:field_id field-id :values ["open"]})
    (t2/insert! :model/Dashboard (assoc dashboard :name "In root"))
    (t2/insert! :model/Dashboard (assoc dashboard :name "In first" :collection_id first-pk))
    (t2/insert! :model/Dashboard (assoc dashboard :name "In second" :collection_id second-pk))
    first-pk))

(deftest export-parameters-test
  (do-in-empty-app-db
   (let [first-pk (insert-entities!)]
     (let [all-files (exported-files {:field_values true})]
       (doseq [[params expected]
               {{}                                                        (into #{"settings.yaml"} cat [content-files data-model-files])
                {:field_values true}                                      (into #{"settings.yaml"} cat [content-files data-model-files field-values-files])
                {:settings false}                                         (into content-files data-model-files)
                {:settings false :data_model false}                       content-files
                {:settings false :all_collections false}                  data-model-files
                {:data_model false :all_collections false}                #{"settings.yaml"}
                {:settings false :data_model false :collection first-pk}  first-files
                {:settings false :data_model false :collection first-id}  first-files
                {:settings false :data_model false :collection (str "eid:" first-id)}
                first-files
                {:settings false :data_model false :collection [first-pk second-id]}
                (into first-files second-files)}]
         (testing params
           (let [files (exported-files params)]
             (is (= expected (set (keys files))))
             (testing "the files are those of a full export"
               (is (= (select-keys all-files (keys files)) files)))))))
     (testing "a Collection that does not exist"
       (is (= "Could not find Collection with entity ID: unknown_collection_00"
              (export 400 {:collection "unknown_collection_00"})))
       (is (= (str "Could not find Collection with ID: " Integer/MAX_VALUE)
              (export 400 {:collection Integer/MAX_VALUE}))))
     (testing "an id that is not one"
       (is (=? {:errors {:collection string?}} (export 400 {:collection "short"})))))))

(deftest export-full-field-values-only-test
  (testing "An export with list values takes the full FieldValues of a Field, never its advanced ones"
    (do-in-empty-app-db
     (insert-entities!)
     (let [params   {:field_values true :all_collections false :settings false}
           path     (first field-values-files)
           field-id (t2/select-one-pk :model/Field :name "status")
           expected (get (exported-files params) path)]
       (is (str/includes? expected "type: full")
           "premise: the file holds the full FieldValues")
       ;; The advanced FieldValues are the newer row, which an export reads last.
       (t2/insert! :model/FieldValues {:field_id field-id :type :advanced :hash_key "sandbox" :values ["closed"]})
       (is (= #{[:full false] [:advanced true]}
              (t2/select-fn-set (juxt :type (comp some? :hash_key)) :model/FieldValues :field_id field-id))
           "premise: the Field has its full FieldValues and advanced ones")
       (let [files (exported-files params)]
         (testing "the file of the Field holds the full FieldValues"
           (is (= expected (get files path))))
         (testing "no file holds advanced FieldValues"
           (is (= [] (filter #(re-find #"hash_key|type: advanced" (val %)) files)))))))))

(deftest export-dirname-test
  (mt/with-premium-features #{:serialization}
    (let [params {:all_collections false :data_model false :settings false}]
      (testing "the directory of the archive"
        (is (= #{"my-export"}
               (into #{} (map #(first (str/split (key %) #"/")))
                     (u.compress/untgz-files (export 200 (assoc params :dirname "my-export")))))))
      (testing "the name of the archive"
        (is (= "attachment; filename=\"my-export.tar.gz\""
               (-> (mt/user-http-request-full-response :crowberto :post 200 "ee/serialization/export" {}
                                                       :dirname "my-export" :all_collections false
                                                       :data_model false :settings false)
                   (get-in [:headers "Content-Disposition"])))))
      (doseq [dirname ["../export" ".export" "a/b" (apply str (repeat 256 "a"))]]
        (testing dirname
          (is (=? {:errors {:dirname string?}} (export 400 (assoc params :dirname dirname)))))))))

(deftest export-missing-reference-test
  (do-in-empty-app-db
   (mt/with-temp [:model/Collection    {first-pk :id}  {:name "First"}
                  :model/Collection    {second-pk :id} {:name "Second"}
                  :model/Card          {card-id :id}   {:name "Outside" :collection_id second-pk}
                  :model/Dashboard     {dash-id :id}   {:name "In first" :collection_id first-pk}
                  :model/DashboardCard _               {:dashboard_id dash-id :card_id card-id}]
     (let [params {:collection first-pk :data_model false :settings false}]
       (testing "an export that would lack what its entities refer to fails"
         (is (str/starts-with? (export 400 params) "Serialization failed: 1 reference(s) could not be satisfied")))
       (testing "and with `continue_on_error` leaves it out and logs that"
         (let [files (ts/unpacked (export 200 (assoc params :continue_on_error true)))]
           (is (contains? files "collections/main/first/in_first.yaml"))
           (is (str/includes? (get files "export.log") (str "references Card " card-id)))))))))

(defn- collection-file
  "The text of the file of a Collection named \"First\", with the keys `extra`."
  [extra]
  (serialization/yaml-content (merge {:name        "First"
                                      :slug        "first"
                                      :entity_id   first-id
                                      :serdes/meta [{:model "Collection" :id first-id :label "first"}]}
                                     extra)))

(def ^:private collection-path "collections/main/first.yaml")

(defn- import-log
  "The log of an import of `files` with the query string `params`, with the status `status`."
  [status params files]
  (slurp (io/input-stream (ts/post-archive status (str "import" params) files))))

(deftest import-parameters-test
  (do-in-empty-app-db
   (let [valid  {collection-path (collection-file {})}
         broken {collection-path (collection-file {:parent_id "unknown_collection_00"})}]
     (testing "an import that fails responds with its log"
       (let [log (import-log 500 "" broken)]
         (is (str/includes? log "unknown_collection_00"))
         (is (not (t2/exists? :model/Collection :entity_id first-id)))
         (testing ", which has stack traces with `full_stacktrace`"
           (is (not (str/includes? log "\tat ")))
           (is (str/includes? (import-log 500 "?full_stacktrace=true" broken) "\tat ")))))
     (testing "an import rebuilds the search index, but not with `reindex=false`"
       (doseq [[params expected] {"" 1, "?reindex=true" 1, "?reindex=false" 0}]
         (testing params
           (let [calls (atom 0)]
             (mt/with-dynamic-fn-redefs [search/reindex! (fn [& _] (swap! calls inc) (future nil))]
               (import-log 200 params valid))
             (is (= expected @calls))))))
     (is (t2/exists? :model/Collection :entity_id first-id)))))

(defn- field-values-file
  "The text of a file of FieldValues of the Field `status` of [[insert-entities!]], with the keys `extra`."
  [extra]
  (serialization/yaml-content (merge {:field_id    ["Data" "public" "orders" "status"]
                                      :values      ["closed"]
                                      :serdes/meta [{:model "FieldValues"}]}
                                     extra)))

(deftest import-advanced-field-values-test
  (testing "An import skips the advanced FieldValues that older exports hold, and loads the full ones"
    (do-in-empty-app-db
     (insert-entities!)
     (let [field-id     (t2/select-one-pk :model/Field :name "status")
           path         "databases/data/schemas/public/tables/orders/fields/status___fieldvalues.yaml"
           field-values #(t2/select-fn-set (juxt :type :values) :model/FieldValues :field_id field-id)]
       (doseq [hash-key ["first" "second"]]
         (testing (str "advanced FieldValues with the hash key " hash-key)
           (import-log 200 "?reindex=false" {path (field-values-file {:type "advanced" :hash_key hash-key})})
           (is (= #{[:full ["open"]]} (field-values)))))
       (testing "full FieldValues"
         (import-log 200 "?reindex=false" {path (field-values-file {:type "full"})})
         (is (= #{[:full ["closed"]]} (field-values))))
       (testing "FieldValues without a type, which are full"
         ;; Their ref has no type, so they would not update the full FieldValues that the Field has.
         (t2/delete! :model/FieldValues :field_id field-id)
         (import-log 200 "?reindex=false" {path (field-values-file {:values ["pending"]})})
         (is (= #{[:full ["pending"]]} (field-values))))))))

(deftest lint-status-test
  (mt/with-premium-features #{:serialization}
    (is (=? {:status "passed", :results []}
            (ts/post-archive 200 "lint" {collection-path (collection-file {})})))
    (is (=? {:status "failed", :results [{:file collection-path}]}
            (ts/post-archive 200 "lint" {collection-path (collection-file {:name 1})})))))

(def ^:private copy-path "collections/main/z_copy.yaml")

(def ^:private second-collection-file
  (serialization/yaml-content {:name        "Second"
                               :slug        "second"
                               :entity_id   second-id
                               :serdes/meta [{:model "Collection" :id second-id :label "second"}]}))

(def ^:private duplicate-files
  "Two files with the entity id `first-id`, and one file with `second-id`."
  {collection-path                (collection-file {})
   copy-path                      (collection-file {:name "Copy"})
   "collections/main/second.yaml" second-collection-file})

(deftest lint-duplicate-entity-test
  (mt/with-premium-features #{:serialization}
    (testing "two files with one entity id are two errors"
      (is (=? {:status  "failed"
               :summary {:errors 2 :warnings 0 :files 3}
               :rules   {:duplicate-entity {:severity "error"}}
               :results [{:rule_id "duplicate-entity" :file collection-path}
                         {:rule_id "duplicate-entity" :file copy-path}]}
              (ts/post-archive 200 "lint" duplicate-files))))
    (testing "an entity that refers to the entity of two files is no error"
      (let [child-path "collections/main/child.yaml"
            table-path "databases/data/tables/orders.yaml"
            database   (serialization/yaml-content {:name "Data" :serdes/meta [{:model "Database"}]})
            referrers  {child-path (collection-file {:entity_id second-id :parent_id first-id})
                        table-path (serialization/yaml-content {:name                    "orders"
                                                                :db_id                   "Data"
                                                                :active                  true
                                                                :show_in_getting_started false
                                                                :is_upload               false
                                                                :field_order             "database"
                                                                :data_authority          "unconfigured"
                                                                :data_layer              "internal"
                                                                :serdes/meta             [{:model "Table"}]})}
            files      {collection-path            (collection-file {})
                        copy-path                  (collection-file {:name "Copy"})
                        "databases/data/data.yaml" database
                        "databases/data/copy.yaml" database}
            found      (fn [files]
                         (set (map (juxt :rule_id :file) (:results (ts/post-archive 200 "lint" files)))))]
        (is (= (set (for [path (keys files)] ["duplicate-entity" path]))
               (found (merge files referrers))))
        (testing ", and one that refers to an entity of no file is"
          (is (= #{["missing-entity" child-path] ["missing-database" table-path]}
                 (found referrers))))))))

(deftest import-duplicate-entity-test
  (testing "an import of two files of one entity fails, names both, and loads nothing"
    (do-in-empty-app-db
     (let [log (import-log 500 "?reindex=false" duplicate-files)]
       (is (str/includes? log (str "Cannot import 2 file(s): " collection-path ", " copy-path)))
       (is (not (t2/exists? :model/Collection :entity_id [:in [first-id second-id]]))))))
  (testing "an import with `continue_on_error` loads neither file of the entity, and loads the rest"
    (do-in-empty-app-db
     (let [log (import-log 200 "?reindex=false&continue_on_error=true" duplicate-files)]
       (is (str/includes? log (format "More than one file holds an entity: Collection \"%s\" is in %s, %s"
                                      first-id collection-path copy-path)))
       (is (not (t2/exists? :model/Collection :entity_id first-id)))
       (is (t2/exists? :model/Collection :entity_id second-id))))))

(deftest normalize-errors-test
  (mt/with-premium-features #{:serialization}
    (testing "files that do not read or do not match their schema"
      (doseq [text [(collection-file {:name 1}) "name: [" "name: First"]]
        (testing text
          (is (string? (ts/post-archive 422 "normalize" {collection-path text}))))))))

(deftest normalize-duplicate-entity-test
  (mt/with-premium-features #{:serialization}
    (testing "normalize refuses two files of one entity, and names the entity"
      (is (= (format "More than one file holds Collection \"%s\": %s" first-id collection-path)
             (ts/post-archive 422 "normalize" duplicate-files))))))

(deftest permissions-test
  (let [endpoints ["export" "import" "lint" "normalize"]]
    (testing "only an admin can use the endpoints"
      (mt/with-premium-features #{:serialization}
        (doseq [endpoint endpoints]
          (testing endpoint
            (is (= "You don't have permissions to do that."
                   (ts/post-bytes :rasta 403 endpoint (byte-array 0))))
            (is (= "Unauthenticated"
                   (mt/client :post 401 (str "ee/serialization/" endpoint))))))))
    (testing "the endpoints need the feature"
      (mt/with-premium-features #{}
        (doseq [endpoint endpoints]
          (testing endpoint
            (mt/assert-has-premium-feature-error "Serialization" (ts/post-bytes :crowberto 402 endpoint (byte-array 0)))))))))

(deftest archive-errors-test
  (mt/with-premium-features #{:serialization}
    (doseq [endpoint ["import" "lint" "normalize"]]
      (testing endpoint
        (testing "a file that is not an archive"
          (ts/post-bytes :crowberto 422 endpoint (.getBytes "text" "UTF-8")))
        (testing "an archive without a directory of an export"
          (ts/post-archive 400 endpoint {"other/first.yaml" (collection-file {})}))
        (testing "an archive with two directories of an export, which names both"
          (let [body (ts/post-bytes :crowberto 400 endpoint
                                    (u.compress/tgz-bytes
                                     (update-vals {(str "one/" collection-path) (collection-file {})
                                                   (str "two/" collection-path) (collection-file {})}
                                                  #(.getBytes ^String % "UTF-8"))))]
            ;; An import answers with its log.
            (is (str/includes? (if (string? body) body (slurp (io/input-stream body))) "one, two"))))
        (testing "an archive over the limits"
          (with-redefs [archive/unpack-limits {:max-entries 0}]
            (ts/post-archive 422 endpoint {collection-path (collection-file {})})))))))

(deftest temporary-files-test
  (testing "the endpoints delete the files they unpack"
    (do-in-empty-app-db
     (let [files #(set (.list (io/file archive/parent-dir)))
           known (files)
           valid {collection-path (collection-file {})}]
       (import-log 200 "?reindex=false" valid)
       (import-log 500 "?reindex=false" {collection-path (collection-file {:name 1})})
       (ts/post-archive 200 "lint" valid)
       (ts/unpacked (ts/post-archive 200 "normalize" valid))
       (is (= known (files)))))))

(deftest events-test
  (do-in-empty-app-db
   (snowplow-test/with-fake-snowplow-collector
     (let [event #(:data (last (snowplow-test/pop-event-data-and-user-id!)))]
       (testing "an import"
         (import-log 200 "?reindex=false" {collection-path (collection-file {})})
         (is (=? {"event" "serialization", "direction" "import", "source" "api", "models" "Collection", "count" 1
                  "error_count" 0, "success" true, "error_message" nil}
                 (event))))
       (testing "an import that fails"
         (import-log 500 "?reindex=false" {collection-path (collection-file {:name 1})})
         (is (=? {"direction" "import", "success" false, "error_message" string?} (event))))
       (testing "an export"
         (ts/unpacked (export 200 {:collection first-id :data_model false :settings false}))
         (is (=? {"event" "serialization", "direction" "export", "source" "api", "collection" first-id
                  "all_collections" false, "data_model" false, "settings" false, "field_values" false
                  "error_count" 0, "success" true, "error_message" nil}
                 (event))))))))

(deftest import-field-values-without-type-test
  (testing "An import of FieldValues without a type updates the full FieldValues of their Field"
    (do-in-empty-app-db
     (insert-entities!)
     (let [field-id (t2/select-one-pk :model/Field :name "status")]
       (import-log 200 "?reindex=false"
                   {(first field-values-files)
                    (serialization/yaml-content {:field_id    ["Data" "public" "orders" "status"]
                                                 :values      ["closed"]
                                                 :serdes/meta [{:model "FieldValues"}]})})
       (is (= [[:full ["closed"]]]
              (t2/select-fn-vec (juxt :type :values) :model/FieldValues :field_id field-id)))))))
