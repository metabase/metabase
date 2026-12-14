(ns metabase-enterprise.serialization.api-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.content :as remote-sync.content]
   [metabase-enterprise.serialization.api :as api.serialization]
   [metabase-enterprise.serialization.v2.extract :as v2.extract]
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.compress :as u.compress]
   [metabase.util.random :as u.random]
   [metabase.util.yaml :as u.yaml]
   [toucan2.core :as t2])
  (:import
   (java.io File)
   (org.apache.commons.compress.archivers.tar TarArchiveEntry TarArchiveInputStream)
   (org.apache.commons.compress.compressors.gzip GzipCompressorInputStream)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- open-tar ^TarArchiveInputStream [f]
  (-> (io/input-stream f)
      (GzipCompressorInputStream.)
      (TarArchiveInputStream.)))

(defn- entry-names
  "Return a seq of all entry names in the given tar.gz response."
  [f]
  (with-open [tar (open-tar f)]
    (mapv (fn [^TarArchiveEntry e] (.getName e)) (u.compress/entries tar))))

(defn- first-entry-name
  "Return the name of the first entry in the given tar.gz response."
  [f]
  (first (entry-names f)))

(defn- read-export-log
  "Extract the export.log content from a tar.gz response."
  [f]
  (with-open [tar (open-tar f)]
    (loop []
      (when-let [e (.getNextEntry tar)]
        (if (str/ends-with? (.getName ^TarArchiveEntry e) "export.log")
          (slurp (io/reader tar))
          (recur))))))

(def ^:private file-types
  [#"([^/]+)?/$"                               :dir
   #"/settings.yaml$"                          :settings
   #"/export.log$"                             :log
   #"/collections/(.*)\.yaml$"                 :collection-entity
   #"/databases/.*/schemas/(.*)"               :schema
   #"/databases/(.*)\.yaml"                    :database
   #"/transforms/(.*)\.yaml"                   :transform
   #"/python_libraries/(.*)\.yaml"             :python-library])

(defn- file-type
  "Find out entity type by file path"
  [fname]
  (some (fn [[re ftype]]
          (when-let [m (re-find re fname)]
            [ftype (when (vector? m) (second m))]))
        (partition 2 file-types)))

(defn- tar-file-types [f & [raw?]]
  (with-open [tar (open-tar f)]
    (cond->> (u.compress/entries tar)
      true       (mapv (fn [^TarArchiveEntry e] (file-type (.getName e))))
      (not raw?) (map first)
      (not raw?) set)))

(defn- export-error!
  "A replacement for [[serialization.entity/validate-export]] that fails the export of the entity with `entity-id`."
  [entity-id]
  (let [orig (mt/original-fn #'serialization.entity/validate-export)]
    (fn [model entity]
      (if (= entity-id (:entity_id entity))
        (throw (ex-info "[test] deliberate error message" {:test true}))
        (orig model entity)))))

(defmacro with-serialization-test-data!
  "Sets up standard test context: search index, snowplow, premium features, and test entities."
  [[coll dash card] & body]
  `(search.tu/with-temp-index-table
     (snowplow-test/with-fake-snowplow-collector
       (mt/with-premium-features #{:serialization}
         (mt/with-temp [:model/Collection ~coll  {}
                        :model/Dashboard  ~dash  {:collection_id (:id ~coll), :name "thraddash"}
                        :model/Card       ~card  {:collection_id (:id ~coll), :name "frobinate", :type :model
                                                  :query_type    :native
                                                  :dataset_query {:type     :native
                                                                  :database (t2/select-one-pk :model/Database :is_audit false)
                                                                  :native   {:query "SELECT 1"}}}]
           ~@body)))))

(defn- do-export
  "Helper to perform an export and return the byte array."
  [coll-id]
  (-> (mt/user-http-request :crowberto :post 200 "ee/serialization/export"
                            :collection coll-id :data_model false :settings false)
      io/input-stream
      (#'api.serialization/ba-copy)))

(deftest export-test
  (testing "Serialization API export"
    (let [known-files (set (.list (io/file api.serialization/parent-dir)))]
      (testing "Should require a token with `:serialization`"
        (mt/with-premium-features #{}
          (mt/assert-has-premium-feature-error "Serialization"
                                               (mt/user-http-request :rasta :post 402 "ee/serialization/export"))))
      (mt/with-premium-features #{:serialization}
        (testing "POST /api/ee/serialization/export"
          (mt/with-empty-h2-app-db!
            ;; The Card defaults wire database_id to an H2 test database, which is now skipped during
            ;; serdes extract. Create a non-H2 database so the data-model export still contains a Database.
            (mt/with-temp [:model/Database      _     {:name "Non-H2 DB" :engine :postgres}
                           :model/Collection    coll  {:name "API Collection"}
                           :model/Dashboard     _     {:collection_id (:id coll)}
                           :model/Card          card  {:collection_id (:id coll)}
                           :model/Collection    coll2 {:name "Other Collection"}
                           :model/Card          _     {:collection_id (:id coll2)}]
              (testing "API respects parameters"
                (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                              :all_collections false :data_model false :settings true)]
                  (is (= #{:log :settings :transform :python-library}
                         (tar-file-types f)))))
              (testing "We can export just a single collection"
                (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                              :collection (:id coll) :data_model false :settings false)]
                  (is (= #{:log :collection-entity :transform :python-library}
                         (tar-file-types f)))))
              (testing "We can export two collections"
                (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                              :collection (:id coll) :collection (:id coll2)
                                              :data_model false :settings false)]
                  (is (some #(= :collection-entity (first %))
                            (tar-file-types f true))
                      "Export should contain collection entities")))
              (testing "We can export that collection using entity id"
                (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                              ;; eid:... syntax is kept for backward compat
                                              :collection (str "eid:" (:entity_id coll)) :data_model false :settings false)]
                  (is (= #{:log :collection-entity :transform :python-library}
                         (tar-file-types f)))))
              (testing "We can export that collection using entity id"
                (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                              :collection (:entity_id coll) :data_model false :settings false)]
                  (is (= #{:log :collection-entity :transform :python-library}
                         (tar-file-types f)))))
              (testing "Default export: all-collections, data-model, settings"
                (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {})]
                  (is (= #{:transform :log :collection-entity :settings :schema :database :python-library}
                         (tar-file-types f)))))
              (testing "On exception API returns tar.gz with error in export.log"
                (mt/with-dynamic-fn-redefs [serialization.entity/validate-export (export-error! (:entity_id card))]
                  (let [res (binding [api.serialization/*additive-logging* false]
                              (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                                    :collection (:id coll) :data_model false :settings false))
                        log (read-export-log res)]
                    (testing "export.log inside the archive contains error details"
                      (is (some? log) "export.log should be present in the archive")
                      (is (re-find #"deliberate error message" log)))))))
            (testing "You can pass specific directory name"
              (let [f (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                            :dirname "check" :all_collections false :data_model false :settings false)]
                (is (str/starts-with? (first-entry-name f) "check/")))))
          (testing "Invalid entity ID returns an error instead of falling back to root collection"
            (let [fake-eid "abcdefghijklmnopqrstu"
                  res      (mt/user-http-request :crowberto :post 400 "ee/serialization/export" {}
                                                 :collection fake-eid :data_model false :settings false)]
              (is (re-find #"Could not find Collection with entity ID"
                           (str res)))
              (is (re-find #"abcdefghijklmnopqrstu"
                           (str res)))))
          (testing "Nonexistent collection ID names the collection the user asked for"
            (let [missing-id Integer/MAX_VALUE
                  res        (mt/user-http-request :crowberto :post 400 "ee/serialization/export" {}
                                                   :collection missing-id :data_model false :settings false)]
              (is (re-find #"Could not find Collection with ID"
                           (str res)))
              (is (re-find (re-pattern (str missing-id))
                           (str res)))))))
      (testing "We've left no new files, every request is cleaned up"
        ;; if this breaks, check if you consumed every response with io/input-stream
        (is (= known-files
               (set (.list (io/file api.serialization/parent-dir)))))))))

(deftest export-dirname-validation-test
  (mt/with-premium-features #{:serialization}
    (testing "dirname outside the whitelist is a 400"
      (doseq [dirname [""
                       "../backups"
                       "a/b"
                       "a\\b"
                       "a\"b"
                       "a\r\nb"
                       ".."
                       "."
                       "-rf"
                       ".hidden"
                       (apply str (repeat 256 "a"))]]
        (testing (pr-str dirname)
          (is (=? {:errors {:dirname string?}}
                  (mt/user-http-request :crowberto :post 400 "ee/serialization/export" {}
                                        :dirname dirname :all_collections false :data_model false :settings false))))))
    (testing "the 400 for a bad dirname states the rule"
      (is (=? {:errors {:dirname #".*: 1-255 characters from A-Z a-z 0-9 _ - \. %, not starting with \. or -"}}
              (mt/user-http-request :crowberto :post 400 "ee/serialization/export" {}
                                    :dirname ".hidden" :all_collections false :data_model false :settings false))))
    (testing "a plain dirname names both the archive root directory and the download file"
      (let [{:keys [body headers]} (mt/user-http-request-full-response
                                    :crowberto :post 200 "ee/serialization/export" {}
                                    :dirname "my-export_2" :all_collections false :data_model false :settings false)]
        (is (= "attachment; filename=\"my-export_2.tar.gz\""
               (get headers "Content-Disposition")))
        (is (every? #(str/starts-with? % "my-export_2/") (entry-names body)))))
    (testing "a percent-encoded dirname, as the default name has for a non-ASCII site name, is accepted"
      (is (= "attachment; filename=\"%E4%B8%AD-2026-10-27_12-00.tar.gz\""
             (-> (mt/user-http-request-full-response
                  :crowberto :post 200 "ee/serialization/export" {}
                  :dirname "%E4%B8%AD-2026-10-27_12-00" :all_collections false :data_model false :settings false)
                 (get-in [:headers "Content-Disposition"])))))
    (testing "the default dirname for a long non-ASCII site name passes the dirname rule when sent back"
      (mt/with-temporary-setting-values [site-name (apply str (repeat 40 "中"))]
        (let [default-dirname (->> (mt/user-http-request-full-response
                                    :crowberto :post 200 "ee/serialization/export" {}
                                    :all_collections false :data_model false :settings false)
                                   :headers
                                   (#(get % "Content-Disposition"))
                                   (re-find #"filename=\"(.*)\.tar\.gz\"")
                                   second)]
          (is (<= (count default-dirname) 255))
          (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                :dirname default-dirname :all_collections false :data_model false :settings false))))))

(defn- search-result-count [model search-string]
  (:total
   (search/search
    (search/search-context
     {:current-user-id       (mt/user->id :crowberto)
      :is-superuser?         true
      :is-impersonated-user? false
      :is-sandboxed-user?    false
      :is-routed-user?       false
      :models                #{model}
      :search-string         search-string}))))

(deftest export-happy-path-test
  (testing "Successful export creates valid archive with correct files and Snowplow event"
    (with-serialization-test-data! [coll dash card]
      ;; Clear entities from search index to verify export works independently
      (search/delete! :model/Dashboard [(str (:id dash))])
      (search/delete! :model/Card [(str (:id card))])
      (is (= 0 (search-result-count "dashboard" "thraddash")))
      (is (= 0 (search-result-count "dataset" "frobinate")))
      (let [res (-> (mt/user-http-request :crowberto :post 200 "ee/serialization/export"
                                          :collection (:id coll) :data_model false :settings false)
                    io/input-stream)
            ba  (#'api.serialization/ba-copy res)]
        (testing "Archive contains correct number of files"
          (is (= 13 (count (filter #(not (str/ends-with? % "/")) (entry-names ba))))))
        (testing "Snowplow export event was sent"
          (is (=? {"event"           "serialization"
                   "direction"       "export"
                   "collection"      (str (:id coll))
                   "all_collections" false
                   "data_model"      false
                   "settings"        false
                   "field_values"    false
                   "duration_ms"     (every-pred number? pos?)
                   "count"           12
                   "error_count"     0
                   "source"          "api"
                   "secrets"         false
                   "success"         true
                   "error_message"   nil}
                  (-> (snowplow-test/pop-event-data-and-user-id!) last :data))))))))

(deftest export-log-captures-extract-warnings-test
  (testing "export.log captures dependency-validation warnings emitted during the eager extract phase (GHY-3802)"
    ;; A dashboard in the exported collection references a card living in a different collection. Dependency
    ;; validation runs eagerly inside extract/extract (before storage streaming) and warns about the unsatisfied
    ;; reference. Under continue-on-error the export still completes, and that warning must land in export.log even
    ;; though extract happens outside the storage logging block.
    (mt/with-premium-features #{:serialization}
      (mt/with-temp [:model/Collection    target       {:name "Target Collection"}
                     :model/Collection    other        {:name "Other Collection"}
                     :model/Card          outside-card {:collection_id (:id other) :name "OutsideCard"}
                     :model/Dashboard     dash         {:collection_id (:id target) :name "DashWithOutsideCard"}
                     :model/DashboardCard _            {:dashboard_id (:id dash) :card_id (:id outside-card)}]
        (let [res (binding [api.serialization/*additive-logging* false]
                    (mt/user-http-request :crowberto :post 200 "ee/serialization/export" {}
                                          :collection (:id target) :data_model false :settings false
                                          :continue_on_error true))
              log (read-export-log res)]
          (is (some? log) "export.log should be present in the archive")
          (is (re-find #"not included in the export" log)
              "export.log should contain the dependency-validation warning emitted during extract"))))))

(deftest export-aborts-on-escaped-card-test
  (testing "Export fails loudly with a 4xx instead of silently emitting an empty archive when a referenced card lives outside the requested collections (#75176)"
    (mt/with-premium-features #{:serialization}
      (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization :error]]
        (mt/with-temp [:model/Collection    target       {:name "Target Collection"}
                       :model/Collection    other        {:name "Other Collection"}
                       :model/Card          outside-card {:collection_id (:id other) :name "OutsideCard"}
                       :model/Dashboard     dash         {:collection_id (:id target) :name "DashWithOutsideCard"}
                       :model/DashboardCard _            {:dashboard_id (:id dash) :card_id (:id outside-card)}]
          (let [body (binding [api.serialization/*additive-logging* false]
                       (mt/user-http-request :crowberto :post 400 "ee/serialization/export" {}
                                             :collection (:id target) :data_model false :settings false))]
            (is (re-find #"incomplete export" (str body))
                "the 4xx body explains that the export would be incomplete")
            (is (empty? (filter #(str/starts-with? (str (:message %)) "Error during serialization export")
                                (messages)))
                "the abort surfaces as a client-side 4xx, not logged as a server error")))))))

(deftest import-restores-entities-test
  (testing "Import restores deleted/renamed entities and updates search index"
    (with-serialization-test-data! [coll dash card]
      ;; Clear entities from search index
      (search/delete! :model/Dashboard [(str (:id dash))])
      (search/delete! :model/Card [(str (:id card))])
      ;; Export the data
      (let [ba (do-export (:id coll))]
        ;; Pop the export snowplow event
        (snowplow-test/pop-event-data-and-user-id!)
        ;; Modify entities in the database
        (t2/update! :model/Dashboard {:id (:id dash)} {:name "urquan"})
        (t2/delete! :model/Card :id (:id card))
        (let [re-indexed? (atom false)
              _res        (mt/with-dynamic-fn-redefs [search/reindex! (fn [& _] (reset! re-indexed? true) (future nil))]
                            (mt/user-http-request :crowberto :post 200 "ee/serialization/import?reindex=false"
                                                  {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                                  {:file ba}))]
          (testing "Entities are restored in the database"
            (is (= (:name dash) (t2/select-one-fn :name :model/Dashboard :entity_id (:entity_id dash))))
            (is (= (:name card) (t2/select-one-fn :name :model/Card :entity_id (:entity_id card)))))
          (testing "Snowplow import event was sent"
            (is (=? {"event"         "serialization"
                     "direction"     "import"
                     "duration_ms"   pos?
                     "source"        "api"
                     "models"        "Card,Collection,Dashboard,PythonLibrary,TransformJob,TransformTag"
                     "count"         12
                     "error_count"   0
                     "success"       true
                     "error_message" nil}
                    (-> (snowplow-test/pop-event-data-and-user-id!) last :data))))
          (testing "Full reindex was not triggered (reindex=false)"
            (is (false? @re-indexed?)))
          (testing "Entities are added to the search index"
            (is (= 1 (search-result-count "dashboard" "thraddash")))
            (is (= 0 (search-result-count "dashboard" "urquan")))
            (is (= 1 (search-result-count "dataset" "frobinate")))))))))

(deftest import-collection-reference-error-test
  (testing "Import fails with 500 when collection reference is invalid"
    (with-serialization-test-data! [coll _dash _card]
      (let [ba (do-export (:id coll))]
        ;; Pop the export snowplow event
        (snowplow-test/pop-event-data-and-user-id!)
        (mt/with-dynamic-fn-redefs [v2.ingest/ingest-file (let [ingest-file (mt/dynamic-value #'v2.ingest/ingest-file)]
                                                            (fn [^File file]
                                                              (cond-> (ingest-file file)
                                                                (= (.getName file) "frobinate.yaml")
                                                                (assoc :collection_id "DoesNotExist"))))]
          (let [res (binding [api.serialization/*additive-logging* false]
                      (mt/user-http-request :crowberto :post 500 "ee/serialization/import"
                                            {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                            {:file ba}))
                log (slurp (io/input-stream res))]
            (testing "Error message indicates missing collection"
              (is (re-find #"DoesNotExist.* was not found" log)))
            (testing "Snowplow failure event was sent"
              (is (=? {"success"       false
                       "event"         "serialization"
                       "direction"     "import"
                       "source"        "api"
                       "duration_ms"   int?
                       "count"         0
                       "error_count"   0
                       "error_message" #"(?s).*DoesNotExist.* was not found.*"}
                      (-> (snowplow-test/pop-event-data-and-user-id!) last :data))))))))))

(deftest import-continue-on-error-test
  (testing "Import with continue_on_error=true succeeds partially despite errors"
    (with-serialization-test-data! [coll _dash _card]
      (let [ba (do-export (:id coll))]
        ;; Pop the export snowplow event
        (snowplow-test/pop-event-data-and-user-id!)
        (mt/with-dynamic-fn-redefs [v2.ingest/ingest-file (let [ingest-file (mt/dynamic-value #'v2.ingest/ingest-file)]
                                                            (fn [^File file]
                                                              (cond-> (ingest-file file)
                                                                (= (.getName file) "frobinate.yaml")
                                                                (assoc :collection_id "DoesNotExist"))))]
          (let [res (mt/user-http-request :crowberto :post 200 "ee/serialization/import"
                                          {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                          {:file ba}
                                          :continue_on_error true)
                log (slurp (io/input-stream res))]
            (testing "Log contains the missing-collection error"
              (is (re-find #"DoesNotExist.* was not found" log)))
            (testing "Snowplow event shows partial success with error count"
              (is (=? {"success"     true
                       "event"       "serialization"
                       "direction"   "import"
                       "source"      "api"
                       "duration_ms" int?
                       "count"       12
                       "error_count" 1
                       "models"      "Card,Collection,Dashboard,PythonLibrary,TransformJob,TransformTag"}
                      (-> (snowplow-test/pop-event-data-and-user-id!) last :data))))))))))

(deftest import-invalid-archive-test
  (testing "Import with invalid archive returns 422 client error"
    (mt/with-premium-features #{:serialization}
      (let [res (mt/user-http-request :crowberto :post 422 "ee/serialization/import"
                                      {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                      {:file (.getBytes "not an archive" "UTF-8")})
            log (slurp (io/input-stream res))]
        (is (re-find #"Cannot unpack archive" log))))))

(deftest export-extraction-error-test
  (testing "Export with error still returns tar.gz with export.log containing error details"
    (with-serialization-test-data! [coll _dash card]
      (mt/with-dynamic-fn-redefs [serialization.entity/validate-export (export-error! (:entity_id card))]
        (testing "Error details are in export.log inside the archive"
          (binding [api.serialization/*additive-logging* false]
            (let [res (mt/user-http-request :crowberto :post 200 "ee/serialization/export"
                                            :collection (:id coll) :data_model false :settings false)
                  log (read-export-log res)]
              (is (some? log) "export.log should be present in the archive")
              (is (re-find #"Error extracting Card \d+" log))
              (is (re-find #"deliberate error message" log)))))
        (testing "Snowplow failure event was sent"
          (is (=? {"event"           "serialization"
                   "direction"       "export"
                   "duration_ms"     pos?
                   "source"          "api"
                   "count"           0
                   "collection"      (str (:id coll))
                   "all_collections" false
                   "data_model"      false
                   "settings"        false
                   "field_values"    false
                   "secrets"         false
                   "success"         false
                   "error_message"   #"(?s)Error extracting Card \d+.*"}
                  (-> (snowplow-test/pop-event-data-and-user-id!) last :data))))
        (testing "full_stacktrace parameter includes full stack trace in export.log"
          (binding [api.serialization/*additive-logging* false]
            (let [res (mt/user-http-request :crowberto :post 200 "ee/serialization/export"
                                            :collection (:id coll) :data_model false :settings false
                                            :full_stacktrace true)
                  log (read-export-log res)]
              (is (< 50 (count (str/split-lines log))))
              ;; Pop out the error event
              (snowplow-test/pop-event-data-and-user-id!))))))))

(deftest export-continue-on-error-test
  (testing "Export with continue_on_error=true succeeds partially despite errors"
    (with-serialization-test-data! [coll _dash card]
      (mt/with-dynamic-fn-redefs [serialization.entity/validate-export (export-error! (:entity_id card))]
        (let [res (mt/user-http-request :crowberto :post 200 "ee/serialization/export"
                                        :collection (:id coll) :data_model false :settings false
                                        :continue_on_error true)]
          (testing "Log contains skipped entity"
            (is (re-find #"Skipping Error extracting Card \d+"
                         (read-export-log res)))))
        (testing "Snowplow event shows partial success with error count"
          (is (=? {"event"           "serialization"
                   "direction"       "export"
                   "collection"      (str (:id coll))
                   "all_collections" false
                   "data_model"      false
                   "settings"        false
                   "field_values"    false
                   "duration_ms"     pos?
                   "count"           11
                   "error_count"     0
                   "source"          "api"
                   "secrets"         false
                   "success"         true
                   "error_message"   nil}
                  (-> (snowplow-test/pop-event-data-and-user-id!) last :data))))))))

(deftest export-eager-error-honors-full-stacktrace-test
  (testing "a server-side failure during eager extraction setup (before streaming) honors full_stacktrace (GDGT-2491)"
    (mt/with-premium-features #{:serialization}
      (mt/with-temp [:model/Collection {coll-id :id} {}]
        (mt/with-dynamic-fn-redefs [v2.extract/extract (fn [& _] (throw (ex-info "deliberate eager failure" {})))]
          (testing "stripped one-liner by default"
            (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization :error]]
              (mt/user-http-request :crowberto :post 500 "ee/serialization/export"
                                    :collection coll-id :data_model false :settings false)
              (let [errs (filter #(str/starts-with? (str (:message %)) "Error during serialization export")
                                 (messages))]
                (is (seq errs) "the eager failure is logged")
                (is (every? (comp nil? :e) errs)
                    "no throwable attached when full_stacktrace is off"))))
          (testing "full trace when full_stacktrace=true"
            (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization :error]]
              (mt/user-http-request :crowberto :post 500 "ee/serialization/export"
                                    :collection coll-id :data_model false :settings false
                                    :full_stacktrace true)
              (is (some :e (messages))
                  "the throwable is attached when full_stacktrace is on"))))))))

(deftest export-eager-input-error-is-not-logged-test
  (testing "a bad collection id fails eager extraction with a clean 4xx and is not logged as a server error (GDGT-2491)"
    (mt/with-premium-features #{:serialization}
      (mt/with-log-messages-for-level [messages [metabase-enterprise.serialization :error]]
        ;; well-formed (21-char) but non-existent entity id: passes endpoint validation, then
        ;; parse-target throws an ex-info carrying a :status-code, so it surfaces as a 4xx
        (mt/user-http-request :crowberto :post 400 "ee/serialization/export"
                              :collection "0123456789abcdef01234" :data_model false :settings false)
        ;; same for a well-formed but non-existent numeric id
        (mt/user-http-request :crowberto :post 400 "ee/serialization/export"
                              :collection Integer/MAX_VALUE :data_model false :settings false)
        (is (empty? (filter #(str/starts-with? (str (:message %)) "Error during serialization export")
                            (messages)))
            "client input errors are not logged as server errors")))))

(deftest serialization-permissions-test
  (testing "Only admins can export/import"
    (mt/with-premium-features #{:serialization}
      (testing "Non-admin cannot export"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "ee/serialization/export"))))
      (testing "Non-admin cannot import"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "ee/serialization/import"
                                     {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                     {:file (byte-array 0)}))))
      (testing "Non-admin cannot lint"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "ee/serialization/lint"
                                     {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                     {:file (byte-array 0)})))))))

(deftest serialization-cleanup-test
  (testing "No temp files are left behind after export/import operations"
    (let [known-files (set (.list (io/file api.serialization/parent-dir)))]
      (with-serialization-test-data! [coll _dash _card]
        (let [ba (do-export (:id coll))]
          ;; Consume the export response
          (snowplow-test/pop-event-data-and-user-id!)
          ;; Do an import to exercise that code path too
          (let [res (mt/user-http-request :crowberto :post 200 "ee/serialization/import"
                                          {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                          {:file ba})]
            ;; Consume the import response
            (slurp (io/input-stream res))
            (snowplow-test/pop-event-data-and-user-id!))))
      ;; Verify no new files were left behind
      ;; if this breaks, check if you consumed every response with io/input-stream. Or `future` is taking too long
      ;; in `api/on-response!`, so maybe add some Thread/sleep here.
      (is (= known-files
             (set (.list (io/file api.serialization/parent-dir))))))))

(deftest find-serialization-dir-test
  (testing "We are able to find serialization dir even in presence of various hidden dirs"
    (let [dst (io/file api.serialization/parent-dir (u.random/random-name))]
      (.mkdirs (io/file dst "._hidden_dir"))
      (.mkdirs (io/file dst "not_hidden_dir"))
      (is (= nil
             (#'api.serialization/find-serialization-dir dst)))
      (.mkdirs (io/file dst "real_dir" "collections"))
      (is (= "real_dir"
             (.getName ^File (#'api.serialization/find-serialization-dir dst))))
      (run! io/delete-file (reverse (file-seq dst))))))

(defn- archive-bytes
  "Byte array of an archive whose `serdes` directory holds `files`, a map from a path in it to the file's content."
  [files]
  (u.compress/tgz-bytes (into {} (map (fn [[path content]] [(str "serdes/" path) (.getBytes ^String content "UTF-8")])) files)))

(defn- post-archive
  "The response to a POST of the archive `ba` to the serialization endpoint `endpoint`, expecting the HTTP `status`."
  [endpoint status ba & params]
  (apply mt/user-http-request :crowberto :post status (str "ee/serialization/" endpoint)
         {:request-options {:headers {"content-type" "multipart/form-data"}}}
         {:file ba}
         params))

(defn- database-archive!
  "Byte array of an import archive holding a single hand-written Database YAML."
  [db-name engine extra]
  (archive-bytes {(str "databases/" db-name "/" db-name ".yaml")
                  (u.yaml/generate-string
                   (merge {"name"                        db-name
                           "engine"                      (name engine)
                           "created_at"                  "2025-01-01T00:00:00.000000Z"
                           "metadata_sync_schedule"      "0 0 0 1 1 ? 2099"
                           "cache_field_values_schedule" "0 0 0 1 1 ? 2099"
                           "serdes/meta"                 [{"id" db-name "model" "Database"}]}
                          extra))}))

(defn- import-archive!
  "Import `ba` with continue_on_error, returning the import log as a string."
  [ba]
  (-> (post-archive "import" 200 ba :continue_on_error true)
      io/input-stream
      slurp))

;; Connection details are never exported, but import takes whatever the archive holds. So both the engine
;; and the detail keys get checked on the way in.

(deftest import-refuses-h2-databases-test
  (testing "an archive naming an H2 database is refused and no database is created"
    (mt/with-premium-features #{:serialization}
      (let [db-name (str "h2-" (u.random/random-name))
            log     (import-archive! (database-archive! db-name :h2 {"details" {"db" "mem:imported"}}))]
        (is (re-find #"h2 is not supported for serialization import" log))
        (is (nil? (t2/select-one :model/Database :name db-name)))))))

(deftest import-refuses-database-settings-driver-cannot-enable-test
  (testing "an archive naming a database with a setting its driver cannot enable is refused and no database is created"
    (mt/with-premium-features #{:serialization}
      (let [db-name (str "sqlite-" (u.random/random-name))
            log     (import-archive! (database-archive! db-name :sqlite {"settings" {"database-enable-actions" true}}))]
        (is (re-find #"Setting database-enable-actions requires driver feature :actions" log))
        (is (nil? (t2/select-one :model/Database :name db-name)))))))

(deftest import-drops-low-level-connection-keys-test
  (testing "imported connection details keep the driver's own keys and drop the low-level JDBC ones"
    (mt/with-premium-features #{:serialization}
      (let [db-name   (str "pg-" (u.random/random-name))
            low-level {"subname"        "mem:imported"
                       "classname"      "com.example.Driver"
                       "connection-uri" "jdbc:example:mem:imported"
                       "INIT"           "SELECT 1"}]
        (try
          (import-archive! (database-archive! db-name :postgres
                                              {"details"            (merge {"host"   "localhost"
                                                                            "port"   5432
                                                                            "dbname" "mydb"}
                                                                           low-level)
                                               "write_data_details" low-level
                                               "admin_details"      low-level}))
          (let [db (t2/select-one :model/Database :name db-name)]
            (is (some? db))
            (is (=? {:host "localhost" :port 5432 :dbname "mydb"} (:details db)))
            (is (map? (:admin_details db)) "admin_details survives the import, with its low-level keys dropped")
            (doseq [k [:details :write_data_details :admin_details]]
              (is (= #{} (set (keys (select-keys (get db k) [:subname :classname :connection-uri :INIT]))))
                  (str k " should keep none of the low-level keys"))))
          (finally
            (t2/delete! :model/Database :name db-name)))))))

(defn- lint!
  "The lint report of the archive `ba`, expecting the HTTP `status`."
  [status ba]
  (post-archive "lint" status ba))

(deftest lint-export-test
  (testing "an export lints clean without importing anything or leaving files behind"
    (with-serialization-test-data! [coll dash _card]
      (let [ba          (do-export (:id coll))
            known-files (set (.list (io/file api.serialization/parent-dir)))]
        (t2/update! :model/Dashboard :id (:id dash) {:name "urquan"})
        (let [report (lint! 200 ba)]
          (is (= {:status "passed" :summary {:errors 0 :warnings 0} :rules {} :results []}
                 (update report :summary dissoc :files)))
          (is (pos-int? (get-in report [:summary :files]))))
        (is (= "urquan" (t2/select-one-fn :name :model/Dashboard :id (:id dash))))
        (is (= known-files (set (.list (io/file api.serialization/parent-dir)))))))))

(deftest lint-reports-errors-by-file-test
  (testing "each file an import cannot read, or whose entity does not match the schema of its model, has one error"
    (mt/with-premium-features #{:serialization}
      (let [card (slurp (io/resource "instance_analytics/collections/main/usage_analytics/metabase_metrics/most_viewed_cards.yaml"))]
        (is (=? {:status  "failed"
                 :summary {:errors 4 :warnings 0 :files 5}
                 :rules   {:unreadable-entity {:severity "error"}
                           :invalid-entity    {:severity "error"}}
                 :results [{:rule_id "unreadable-entity"
                            :file    "collections/broken.yaml"
                            :message #"(?s)while parsing a flow sequence.*"
                            :detail  nil}
                           {:rule_id "invalid-entity"
                            :file    "collections/card.yaml"
                            :message "Invalid Card \"T1vsVJUAfg30Fqiw4Dywa\": {:display \"should be a keyword\"}"
                            :detail  "{\"display\":\"should be a keyword\"}"}
                           {:rule_id "unreadable-entity"
                            :file    "collections/empty.yaml"
                            :message "The file holds no entity: it is empty or holds only comments"
                            :detail  nil}
                           {:rule_id "invalid-entity"
                            :file    "collections/unknown.yaml"
                            :message "serdes/meta names the model NoSuchModel, which serialization does not support"
                            :detail  nil}]}
                (lint! 200 (archive-bytes {"collections/valid.yaml"   card
                                           "collections/card.yaml"    (str/replace card #"(?m)^display: table$" "display: 42")
                                           "collections/broken.yaml"  "name: [unclosed\n"
                                           "collections/empty.yaml"   "# no entity\n"
                                           "collections/unknown.yaml" (u.yaml/generate-string
                                                                       {"name" "unknown" "serdes/meta" [{"model" "NoSuchModel"}]})}))))))))

(deftest lint-invalid-archive-test
  (testing "an upload that is not an archive fails with a 422, and an archive without serialization files with a 400"
    (mt/with-premium-features #{:serialization}
      (is (= "Cannot unpack archive: Input is not in the .gz format." (lint! 422 (.getBytes "not an archive" "UTF-8"))))
      (is (re-find #"No source dir detected" (lint! 400 (archive-bytes {"other/file.txt" "text"}))))))
  (testing "an archive that unpacks to more files or bytes than the limits fails with a 422 that names the limit, leaving no files behind"
    (mt/with-premium-features #{:serialization}
      (let [known-files (set (.list (io/file api.serialization/parent-dir)))
            ba          (archive-bytes {"collections/a.yaml" "a: 1\n" "collections/b.yaml" "b: 2\n"})]
        (with-redefs [api.serialization/lint-unpack-limits {:max-entries 1}]
          (is (= "Cannot unpack archive: Archive exceeds max entries (1)" (lint! 422 ba))))
        (with-redefs [api.serialization/lint-unpack-limits {:max-uncompressed-bytes 6}]
          (is (= "Cannot unpack archive: Archive expands beyond max uncompressed bytes (6)" (lint! 422 ba))))
        (is (= known-files (set (.list (io/file api.serialization/parent-dir)))))))))

(defn- duplicate-and-unidentified-entities-archive
  "An archive of two files of one Collection, a Collection with no entity_id, a Setting and a valid Collection."
  []
  (let [collection (fn [extra]
                     (u.yaml/generate-string (merge {"name" "Linted" "serdes/meta" [{"model" "Collection"}]} extra)))
        eid        (apply str (repeat 21 \l))]
    (archive-bytes {"collections/a.yaml"       (collection {"entity_id" eid})
                    "collections/b.yaml"       (collection {"entity_id" eid})
                    "collections/c.yaml"       (collection {"entity_id" (apply str (repeat 21 \m))})
                    "collections/no_id.yaml"   (collection {})
                    "collections/setting.yaml" (u.yaml/generate-string {"serdes/meta" [{"model" "Setting"}]
                                                                        "key"         "site-name"
                                                                        "value"       "Linted"})})))

(deftest lint-reports-duplicate-and-unidentified-entities-test
  (testing "each file whose entity another file also holds, that has no entity_id, or that holds a Setting has one error"
    (mt/with-premium-features #{:serialization}
      (is (=? {:status  "failed"
               :summary {:errors 4 :warnings 0 :files 5}
               :rules   {:duplicate-entity  {:severity "error" :description string?}
                         :missing-entity-id {:severity "error" :description string?}
                         :invalid-entity    {:severity "error" :description string?}}
               :results [{:rule_id "duplicate-entity"
                          :file    "collections/a.yaml"
                          :message #"The entity is also in collections/b\.yaml: .*"}
                         {:rule_id "duplicate-entity"
                          :file    "collections/b.yaml"
                          :message #"The entity is also in collections/a\.yaml: .*"}
                         {:rule_id "missing-entity-id"
                          :file    "collections/no_id.yaml"
                          :message #"The entity has no entity_id: .*"}
                         {:rule_id "invalid-entity"
                          :file    "collections/setting.yaml"
                          :message #"A Setting belongs in settings\.yaml: .*"}]}
              (lint! 200 (duplicate-and-unidentified-entities-archive)))))))

(defn- normalize!
  "The normalize report of the archive `ba`, expecting the HTTP `status`."
  [status ba]
  (post-archive "normalize" status ba))

(defn- archive-files
  "The `{path content}` of the files of the export archive `ba`, by their path under its top directory."
  [ba]
  (into {}
        (map (fn [[path ^bytes content]] [(str/replace-first path #"^[^/]+/" "") (String. content "UTF-8")]))
        (u.compress/untgz-files ba)))

(defn- collection-yaml
  "The YAML of a hand-written Collection, without what an import derives."
  [entity-id coll-name & [parent-id]]
  (u.yaml/generate-string (cond-> {"name"        coll-name
                                   "entity_id"   entity-id
                                   "serdes/meta" [{"model" "Collection" "id" entity-id}]}
                            parent-id (assoc "parent_id" parent-id))))

(deftest normalize-test
  (testing "the files /export writes for the entities of an archive once /import imports it, without importing it"
    (search.tu/with-temp-index-table
      (mt/with-premium-features #{:serialization}
        (let [parent    (apply str (repeat 21 "p"))
              child     (apply str (repeat 21 "q"))
              dashboard (apply str (repeat 21 "d"))
              ba        (archive-bytes {"collections/parent.yaml"    (collection-yaml parent "Normalized parent")
                                        "collections/child.yaml"     (collection-yaml child "Normalized child" parent)
                                        "collections/dashboard.yaml" (u.yaml/generate-string
                                                                      {"name"          "Normalized dashboard"
                                                                       "entity_id"     dashboard
                                                                       "collection_id" child
                                                                       "creator_id"    "crowberto@metabase.com"
                                                                       "serdes/meta"   [{"model" "Dashboard"
                                                                                         "id"    dashboard}]})})
              report    (normalize! 200 ba)]
          (is (=? {:status  "passed"
                   :summary {:errors 0 :warnings 0 :files 3}
                   :rules   {}
                   :results []}
                  report))
          (is (=? {"collections/parent.yaml"    {:path    "collections/main/normalized_parent.yaml"
                                                 :content #"(?ms).*^slug: normalized_parent$.*"}
                   "collections/child.yaml"     {:path    "collections/main/normalized_parent/normalized_child.yaml"
                                                 :content #"(?ms).*^slug: normalized_child$.*"}
                   "collections/dashboard.yaml" {:path    (str "collections/main/normalized_parent/normalized_child/"
                                                               "normalized_dashboard.yaml")
                                                 :content #"(?ms).*^width: fixed$.*"}}
                  (into {} (map (juxt :source identity)) (:files report))))
          (is (not (t2/exists? :model/Collection :entity_id [:in [parent child]])))
          (is (not (t2/exists? :model/Dashboard :entity_id dashboard)))
          (try
            (import-archive! ba)
            (let [normalized (into {} (map (juxt :path :content)) (:files report))]
              (is (= normalized
                     (select-keys (archive-files (do-export (t2/select-one-pk :model/Collection :entity_id parent)))
                                  (keys normalized)))))
            (finally
              (t2/delete! :model/Dashboard :entity_id dashboard)
              (t2/delete! :model/Collection :entity_id [:in [child parent]]))))))))

(deftest normalize-errors-test
  (mt/with-premium-features #{:serialization}
    (let [orphan  (apply str (repeat 21 "o"))
          missing (apply str (repeat 21 "x"))
          valid   (apply str (repeat 21 "v"))]
      (testing "an archive with lint errors returns them and no files"
        (is (=? {:status  "failed"
                 :summary {:errors 1 :warnings 0 :files 2}
                 :results [{:rule_id "unreadable-entity" :file "collections/empty.yaml"}]
                 :files   []}
                (normalize! 200 (archive-bytes {"collections/empty.yaml" ""
                                                "collections/valid.yaml" (collection-yaml valid "valid")})))))
      (testing (str "entity files of one entity, with no entity_id, or of a Setting get the errors of /lint, and no file "
                    "is left without a result")
        (let [ba (duplicate-and-unidentified-entities-archive)]
          (is (= (assoc (lint! 200 ba) :files []) (normalize! 200 ba)))))
      (testing "an entity that fails to load has its error, and the entities that load have their files"
        (is (=? {:status  "failed"
                 :summary {:errors 1 :warnings 0 :files 2}
                 :rules   {:unloadable-entity {:severity "error"}}
                 :results [{:rule_id "unloadable-entity"
                            :file    "collections/orphan.yaml"
                            :message (str "Failed to load Collection \"" orphan "\": "
                                          "Collection \"" missing "\" was not found")}]
                 :files   [{:source "collections/valid.yaml" :path "collections/main/valid.yaml"}]}
                (normalize! 200 (archive-bytes {"collections/orphan.yaml" (collection-yaml orphan "orphan" missing)
                                                "collections/valid.yaml"  (collection-yaml valid "valid")}))))
        (is (not (t2/exists? :model/Collection :entity_id valid))))
      (testing "only admins can normalize"
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "ee/serialization/normalize"
                                     {:request-options {:headers {"content-type" "multipart/form-data"}}}
                                     {:file (byte-array 0)})))))))

(defn- paths-by-entity-id
  "The path of each YAML file of `files`, `{path content}`, by the `entity_id` of its entity."
  [files]
  (into {}
        (keep (fn [[path content]]
                (when-let [entity-id (and (str/ends-with? path ".yaml") (:entity_id (u.yaml/parse-string content)))]
                  [entity-id path])))
        files))

(deftest normalize-names-same-named-entities-as-remote-sync-test
  (testing (str "entities of different models that share a name in one collection get the paths remote sync gives "
                "them, also in an archive of more than 8 models")
    (search.tu/with-temp-index-table
      (mt/with-premium-features #{:serialization}
        (let [{:keys [files remote-sync-paths]}
              (mt/with-temp [:model/Collection {coll :id :as parent} {:name "Shared names"}
                             :model/Collection child     {:name "Same" :location (format "/%d/" coll)}
                             :model/Card       card      {:name "Same" :collection_id coll}
                             :model/Dashboard  dashboard {:name "Same" :collection_id coll}
                             :model/Document   document  {:name "Same" :collection_id coll}
                             :model/Timeline   timeline  {:name "Same" :collection_id coll}]
                (let [docs (into {}
                                 (for [[model row] [[:model/Collection parent] [:model/Collection child]
                                                    [:model/Card card] [:model/Dashboard dashboard]
                                                    [:model/Document document] [:model/Timeline timeline]]
                                       :let        [[entity] (into [] (serialization/export model [row]))]]
                                   [(serialization/key-of entity) {:row [model (:id row)] :entity entity}]))]
                  {:files             (into {}
                                            (filter #(str/starts-with? (key %) "collections/"))
                                            (archive-files (do-export coll)))
                   :remote-sync-paths (update-vals (update-keys (remote-sync.content/assoc-paths docs) second) :path)}))
              other-models {"glossary/normalized_term.yaml"
                            (u.yaml/generate-string {"term"        "Normalized term"
                                                     "definition"  "A term"
                                                     "creator_id"  "crowberto@metabase.com"
                                                     "entity_id"   (apply str (repeat 21 "g"))
                                                     "serdes/meta" [{"model" "Glossary"}]})
                            "snippets/normalized_snippet.yaml"
                            (u.yaml/generate-string {"name"        "Normalized snippet"
                                                     "content"     "1 = 1"
                                                     "creator_id"  "crowberto@metabase.com"
                                                     "entity_id"   (apply str (repeat 21 "n"))
                                                     "serdes/meta" [{"model" "NativeQuerySnippet"}]})
                            "transforms/transform_tags/normalized_tag.yaml"
                            (u.yaml/generate-string {"name"        "Normalized tag"
                                                     "entity_id"   (apply str (repeat 21 "t"))
                                                     "serdes/meta" [{"model" "TransformTag"}]})
                            "embedding_themes/normalized_theme.yaml"
                            (u.yaml/generate-string {"name"        "Normalized theme"
                                                     "settings"    {}
                                                     "entity_id"   (apply str (repeat 21 "e"))
                                                     "serdes/meta" [{"model" "EmbeddingTheme"}]})}
              report       (normalize! 200 (archive-bytes (merge files other-models)))]
          (is (= "passed" (:status report)))
          (is (= remote-sync-paths
                 (select-keys (paths-by-entity-id (into {} (map (juxt :path :content)) (:files report)))
                              (keys remote-sync-paths)))))))))

(deftest normalize-returns-data-app-bundle-test
  (testing "a data app's bundle is among the files, at the path and with the content /export gives it"
    (search.tu/with-temp-index-table
      (mt/with-premium-features #{:serialization :data-apps}
        (let [coll      (apply str (repeat 21 "r"))
              app       (apply str (repeat 21 "a"))
              ba        (archive-bytes {"collections/data_apps/app.yaml"
                                        (u.yaml/generate-string {"name"        "Normalized app collection"
                                                                 "entity_id"   coll
                                                                 "namespace"   "data-apps"
                                                                 "serdes/meta" [{"model" "Collection" "id" coll}]})
                                        "data_apps/normalized-app/data_app.yaml"
                                        (u.yaml/generate-string {"name"        "Normalized app"
                                                                 "slug"        "normalized-app"
                                                                 "entity_id"   app
                                                                 "collection"  coll
                                                                 "path"        "dist/index.js"
                                                                 "serdes/meta" [{"model" "DataApp" "id" app}]})
                                        "data_apps/normalized-app/dist/index.js"
                                        "console.log('normalized');"})
              app-files #(into {} (filter (fn [[path]] (str/starts-with? path "data_apps/normalized-app/"))) %)
              report    (normalize! 200 ba)]
          (try
            (import-archive! ba)
            (is (= (app-files (archive-files (do-export (t2/select-one-pk :model/Collection :entity_id coll))))
                   (app-files (into {} (map (juxt :path :content)) (:files report)))))
            (finally
              (t2/delete! :model/DataApp :entity_id app)
              (t2/delete! :model/Collection :entity_id coll))))))))

(defn- card-yaml
  "The YAML of a hand-written Card outside any collection whose query uses the Card `source` as its source."
  [entity-id card-name source]
  (u.yaml/generate-string {"name"                   card-name
                           "entity_id"              entity-id
                           "type"                   "question"
                           "display"                "table"
                           "creator_id"             "crowberto@metabase.com"
                           "collection_id"          nil
                           "database_id"            "test-data (h2)"
                           "visualization_settings" {}
                           "dataset_query"          {"database" "test-data (h2)"
                                                     "type"     "query"
                                                     "query"    {"source-table" source}}
                           "serdes/meta"            [{"model" "Card" "id" entity-id}]}))

(deftest normalize-reports-load-order-failure-by-file-test
  (testing "cards that use each other as their source each have an error, and the other entities their files"
    (mt/with-premium-features #{:serialization}
      (let [x     (apply str (repeat 21 "x"))
            y     (apply str (repeat 21 "y"))
            valid (apply str (repeat 21 "v"))]
        (is (=? {:status  "failed"
                 :results [{:rule_id "unloadable-entity"
                            :file    "collections/x.yaml"
                            :message (str "An import fails on this entity: it is in a dependency cycle that an import "
                                          "cannot break, or depends on an entity that is")}
                           {:rule_id "unloadable-entity" :file "collections/y.yaml"}]
                 :files   [{:source "collections/valid.yaml" :path "collections/main/valid.yaml"}]}
                (normalize! 200 (archive-bytes {"collections/x.yaml"     (card-yaml x "Uses y" y)
                                                "collections/y.yaml"     (card-yaml y "Uses x" x)
                                                "collections/valid.yaml" (collection-yaml valid "valid")}))))))))

(deftest normalize-unpack-limits-test
  (testing "/normalize refuses an archive beyond its own limits, which are smaller than those of /lint"
    (mt/with-premium-features #{:serialization}
      (let [ba (archive-bytes {"collections/a.yaml" "a: 1\n" "collections/b.yaml" "b: 2\n"})]
        (with-redefs [api.serialization/normalize-unpack-limits {:max-entries 1}]
          (is (= "Cannot unpack archive: Archive exceeds max entries (1)" (normalize! 422 ba)))
          (is (= "failed" (:status (lint! 200 ba))))))
      (is (every? (fn [[k limit]] (< limit (get @#'api.serialization/lint-unpack-limits k)))
                  @#'api.serialization/normalize-unpack-limits)))))
