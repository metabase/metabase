(ns metabase-enterprise.data-apps.serialization-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.group-access :as group-access]
   [metabase-enterprise.data-apps.models.data-app :as data-app]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu
    :refer [app-yaml export! exported-app import! resource-collection-entity-id write-app-files!]]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private app-bundle
  "The bundle of the apps these tests export and import."
  (.getBytes "console.log(1)" "UTF-8"))

(defn- bundle-text [app]
  (String. ^bytes (t2/select-one-fn :bundle [:model/DataApp :bundle] :id (:id app)) "UTF-8"))

(deftest export-writes-the-manifest-and-the-bundle-file-test
  (ts/with-random-dump-dir [dump-dir "data-app-export-"]
    (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                   :model/DataApp app {:slug "sales-ops" :name "Sales Ops" :description "Pipeline health" :bundle app-bundle
                                       :allowed_hosts ["https://api.example.com"] :resource_collection_id coll-id}]
      (export! dump-dir)
      (testing "the manifest is a serdes YAML in the app's directory, keyed like a hand-written data_app.yaml"
        (is (= {:serdes/meta   [{:model "DataApp"}]
                :entity_id     (:entity_id app)
                :slug          "sales-ops"
                :name          "Sales Ops"
                :description   "Pipeline health"
                :version       1
                :path          "dist/index.js"
                :allowed_hosts ["https://api.example.com"]
                :collection    (t2/select-one-fn :entity_id :model/Collection :id (:resource_collection_id app))}
               (dissoc (exported-app dump-dir "sales-ops") :created_at))))
      (testing "the bundle is a plain file at its path next to the manifest"
        (is (= "console.log(1)"
               (slurp (io/file dump-dir "data_apps" "sales-ops" "dist" "index.js"))))))))

(deftest round-trip-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/DataApp :model/Collection]
      (ts/with-random-dump-dir [dump-dir "data-app-round-trip-"]
        (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                       :model/DataApp app {:slug "sales-ops" :name "Sales Ops" :enabled false :bundle app-bundle
                                           :allowed_hosts ["https://api.example.com"] :resource_collection_id coll-id}]
          (let [collection-entity-id (t2/select-one-fn :entity_id :model/Collection :id (:resource_collection_id app))]
            (export! dump-dir :with-collections? true)
            (testing "the app's collection is exported with it, like any collection"
              (is (= [collection-entity-id]
                     (->> (file-seq (io/file dump-dir "collections"))
                          (filter #(.isFile ^java.io.File %))
                          (map (comp :entity_id yaml/from-file))))))
            (data-app/delete-data-apps! [(:id app)])
            (import! dump-dir)
            (let [imported (t2/select-one :model/DataApp :entity_id (:entity_id app))]
              (is (=? {:slug          "sales-ops"
                       :name          "Sales Ops"
                       :bundle_path   "dist/index.js"
                       :bundle_hash   (:bundle_hash app)
                       :allowed_hosts ["https://api.example.com"]}
                      imported))
              (is (= "console.log(1)" (bundle-text imported)))
              (testing "new app starts enabled, like one created through the API"
                (is (true? (:enabled imported))))
              (testing "the import links the collection the manifest names without importing group access"
                (is (=? {:entity_id collection-entity-id :namespace :data-apps}
                        (t2/select-one :model/Collection :id (:resource_collection_id imported))))
                (is (empty? (group-access/assigned-groups imported)))))))))))

(deftest import-refuses-a-manifest-that-names-another-collection-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "data-app-switch-"]
      (mt/with-temp [:model/Collection {other-entity-id :entity_id} {:namespace :data-apps}
                     :model/Collection {coll-id :id}                {:namespace :data-apps}
                     :model/DataApp    app                          {:slug "sales-ops" :resource_collection_id coll-id}]
        (write-app-files! dump-dir "sales-ops" (app-yaml (:entity_id app) "sales-ops" :collection other-entity-id)
                          {"dist/index.js" "B"})
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to load" (import! dump-dir)))
        (is (= (:resource_collection_id app)
               (t2/select-one-fn :resource_collection_id :model/DataApp :id (:id app))))))))

(deftest import-refuses-a-manifest-naming-a-collection-the-repository-lacks-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/DataApp :model/Collection]
      (ts/with-random-dump-dir [dump-dir "data-app-no-collection-"]
        (write-app-files! dump-dir "x" (app-yaml "pZrj7PDuz3vSWYYi0QFhd" "x" :collection "nosuchcollection00001")
                          {"dist/index.js" "B"})
        (is (=? {:model :model/Collection :id "nosuchcollection00001"}
                (try
                  (import! dump-dir)
                  nil
                  (catch clojure.lang.ExceptionInfo e
                    (some #(when (serialization/target-not-found? %) (ex-data %))
                          (take-while some? (iterate ex-cause e)))))))
        (is (not (t2/exists? :model/DataApp :entity_id "pZrj7PDuz3vSWYYi0QFhd")))))))

(deftest import-updates-in-place-and-keeps-local-state-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "data-app-update-"]
      (mt/with-temp [:model/Collection       {coll-id :id} {:namespace :data-apps}
                     :model/DataApp          app           {:name "sales-ops" :enabled false :resource_collection_id coll-id}
                     :model/PermissionsGroup group         {}]
        (group-access/add-groups! app [(:id group)])
        (write-app-files! dump-dir "sales-ops" (app-yaml (:entity_id app) "sales-ops" :name "Renamed"
                                                         :path "dist/index.js"
                                                         :collection (resource-collection-entity-id app))
                          {"dist/index.js" "console.log(2)"})
        (import! dump-dir)
        (let [updated (t2/select-one :model/DataApp :id (:id app))]
          (is (=? {:name                   "Renamed"
                   :enabled                false
                   :resource_collection_id (:resource_collection_id app)}
                  updated))
          (is (= [(:id group)] (mapv :id (group-access/assigned-groups updated))))
          (is (= "console.log(2)" (bundle-text updated)))
          (is (not= (:bundle_hash app) (:bundle_hash updated))))))))

(defn- updated-app-ids!
  "The ids of the DataApps whose update `thunk` publishes, once for each change."
  [thunk]
  (into []
        (comp (filter (comp #{:event/data-app-update} first))
              (mapcat (comp :changes second))
              (map (comp :id :object)))
        (events.tu/published-events! thunk)))

(deftest import-of-unchanged-app-publishes-no-update-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "data-app-unchanged-"]
      (mt/with-temp [:model/Collection {coll-id :id}        {:namespace :data-apps}
                     :model/DataApp    {app-id :id :as app} {:slug "sales-ops" :resource_collection_id coll-id}
                     :model/Action     {http :entity_id}    {:type :http_action :name "requestDiscount"}]
        (let [write! (fn [& extra]
                       (write-app-files! dump-dir "sales-ops"
                                         (apply app-yaml (:entity_id app) "sales-ops"
                                                :collection (resource-collection-entity-id app) extra)
                                         {"dist/index.js" "console.log(1)"}))]
          (write!)
          (import! dump-dir)
          (testing "an import of the same files again doesn't write the app's row"
            (is (= [] (filterv #(re-find #"(?i)^UPDATE\s+[\"`]?data_app[\"`]?\s" %)
                               (deps.test/app-db-statements #(import! dump-dir))))))
          (testing "an import of the same files again publishes no update of the app"
            (is (= [] (updated-app-ids! #(import! dump-dir)))))
          (testing "an import that changes the allowed actions publishes one"
            (write! :allowed_actions [http])
            (is (= [app-id] (updated-app-ids! #(import! dump-dir))))))))))

(deftest import-rejects-invalid-apps-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/DataApp :model/Collection]
      (testing "a missing bundle file"
        (ts/with-random-dump-dir [dump-dir "data-app-missing-"]
          (write-app-files! dump-dir "x" (app-yaml "pZrj7PDuz3vSWYYi0QFhd" "x") {})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to load"
                                (import! dump-dir)))))
      (testing "a manifest field that fails validation"
        (ts/with-random-dump-dir [dump-dir "data-app-invalid-"]
          (write-app-files! dump-dir "x" (app-yaml "pZrj7PDuz3vSWYYi0QFhd" "Not A Slug")
                            {"dist/index.js" "BUNDLE"})
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to load"
                                (import! dump-dir)))))
      (testing "a bundle path leaving the app's directory is never read"
        (ts/with-random-dump-dir [dump-dir "data-app-traversal-"]
          (write-app-files! dump-dir "x" (app-yaml "pZrj7PDuz3vSWYYi0QFhd" "x" :path "../../secret.js") {})
          (is (= "Invalid resource file path: ../../secret.js"
                 (try
                   (ee.serialization/ingest-many (ee.serialization/ingest-yaml dump-dir)
                                                 [[:model/DataApp "pZrj7PDuz3vSWYYi0QFhd"]])
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-message (ex-cause e))))))))
      (is (not (t2/exists? :model/DataApp))))))

(deftest import-clears-an-omitted-description-test
  (mt/with-premium-features #{:data-apps}
    (ts/with-random-dump-dir [dump-dir "data-app-description-"]
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace :data-apps}
                     :model/DataApp    app           {:slug "sales-ops" :description "Pipeline health" :resource_collection_id coll-id}]
        (write-app-files! dump-dir "sales-ops"
                          (app-yaml (:entity_id app) "sales-ops" :collection (resource-collection-entity-id app))
                          {"dist/index.js" "B"})
        (import! dump-dir)
        (is (nil? (t2/select-one-fn :description :model/DataApp :id (:id app))))))))

(deftest import-normalizes-manifest-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/DataApp :model/Collection]
      (ts/with-random-dump-dir [dump-dir "data-app-normalize-"]
        (write-app-files! dump-dir "hosts"
                          (app-yaml "qZrj7PDuz3vSWYYi0QFhe" "hosts"
                                    :name          "  Sales  "
                                    :description   "Pipeline\n  health\n"
                                    :path          "./dist/index.js"
                                    :allowed_hosts ["https://API.example.com/" "https://api.example.com"])
                          {"dist/index.js" "B"})
        (write-app-files! dump-dir "no-hosts"
                          (app-yaml "qZrj7PDuz3vSWYYi0QFhf" "no-hosts" :allowed_hosts nil)
                          {"dist/index.js" "C"})
        (import! dump-dir)
        (is (=? {:name          "Sales"
                 :description   "Pipeline health"
                 :bundle_path   "dist/index.js"
                 :allowed_hosts ["https://api.example.com"]}
                (t2/select-one :model/DataApp :entity_id "qZrj7PDuz3vSWYYi0QFhe")))
        (is (= "B" (bundle-text (t2/select-one :model/DataApp :entity_id "qZrj7PDuz3vSWYYi0QFhe"))))
        (is (= [] (t2/select-one-fn :allowed_hosts :model/DataApp :entity_id "qZrj7PDuz3vSWYYi0QFhf")))))))

(deftest export-includes-data-apps-test
  (mt/with-temp [:model/DataApp {app-entity-id :entity_id} {}]
    (is (some #(= [:model/DataApp app-entity-id] (serialization/key-of %))
              (into [] (ee.serialization/extract {:no-collections true :no-data-model true :no-settings true}))))))

(deftest round-trip-with-resources-test
  (testing "an app travels with its collection and what that holds, written under collections/data_apps/"
    (mt/with-premium-features #{:data-apps}
      (data-apps.tu/with-published-tables! [(mt/id :venues)]
        (mt/with-model-cleanup [:model/DataApp :model/Collection :model/Card :model/Action]
          (ts/with-random-dump-dir [dump-dir "data-app-resources-"]
            (mt/with-temp [:model/Collection  {coll-id :id}
                           {:name "Data App: sales-ops" :namespace :data-apps}
                           :model/DataApp     {app-id :id app-entity-id :entity_id collection-id :resource_collection_id}
                           {:slug "sales-ops" :resource_collection_id coll-id}
                           :model/Card        {question-eid :entity_id}
                           {:name          "Venues list"
                            :collection_id collection-id
                            :dataset_query (lib/query (mt/metadata-provider)
                                                      (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}
                           :model/Action      {action-id :id action-eid :entity_id}
                           {:name "Rename venue" :type :implicit :collection_id collection-id}
                           :model/ImplicitAction _
                           {:action_id action-id :kind "row/update" :table_id (mt/id :venues)}]
              (export! dump-dir :with-collections? true)
              (testing "the files sit under the collection's directory of the data-apps namespace"
                (doseq [path ["data_app__sales_ops.yaml" "data_app__sales_ops/venues_list.yaml"
                              "data_app__sales_ops/rename_venue.yaml"]]
                  (is (.exists (io/file dump-dir "collections" "data_apps" path)) path)))
              (data-app/delete-data-apps! [app-id])
              (is (not (t2/exists? :model/Card :entity_id question-eid)) "deleting the app deletes its collection's cards")
              (import! dump-dir)
              (let [imported      (t2/select-one :model/DataApp :entity_id app-entity-id)
                    collection-id (:resource_collection_id imported)]
                (is (pos-int? collection-id))
                (is (= collection-id (t2/select-one-fn :collection_id :model/Card :entity_id question-eid)))
                (is (= collection-id (t2/select-one-fn :collection_id :model/Action :entity_id action-eid)))))))))))
