(ns metabase-enterprise.data-testing.measure-remote-sync-test
  "Remote sync of measure tests: a measure test syncs when its measure's table is synced and the measure is not
  archived."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.models.measure-test :as measure-test]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- synced-measure-test-ids
  "The ids of the measure tests whose documents a push would commit."
  []
  (into #{}
        (keep (fn [{[model id] :row}] (when (= :model/MeasureTest model) id)))
        (vals (content/local-documents))))

(defn- definition
  "A measure definition on the table `table-id` counting the rows whose field `field-id` is 1."
  [table-id field-id]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/aggregate (lib/count-where (lib/= (lib.metadata/field mp field-id) 1))))))

(defn- do-with-synced-and-unsynced-tables
  "Call `f` with a map of `:synced`, a table published in a synced collection, `:unsynced`, one that is not, and
  `:synced-field` and `:unsynced-field`, a field of each."
  [f]
  (mt/with-temp [:model/Collection        coll           {:name "Synced" :is_remote_synced true :location "/"}
                 :model/Table             synced         {:db_id         (mt/id)
                                                          :name          "synced_table"}
                 :model/Field             synced-field   {:table_id (:id synced) :name "id" :base_type :type/Integer}
                 :model/TableUserSettings _              {:table_id      (:id synced)
                                                          :is_published  true
                                                          :collection_id (:id coll)}
                 :model/Table             unsynced       {:db_id (mt/id) :name "unsynced_table"}
                 :model/Field             unsynced-field {:table_id (:id unsynced) :name "id" :base_type :type/Integer}]
    (f {:synced synced :synced-field synced-field :unsynced unsynced :unsynced-field unsynced-field})))

(deftest measure-tests-follow-their-measures-test
  (mt/with-premium-features #{:remote-sync}
    (do-with-synced-and-unsynced-tables
     (fn [{:keys [synced synced-field unsynced unsynced-field]}]
       (mt/with-temp [:model/Measure     on-synced   {:table_id   (:id synced)
                                                      :name       "On a synced table"
                                                      :definition (definition (:id synced) (:id synced-field))}
                      :model/Measure     archived    {:table_id   (:id synced)
                                                      :name       "Archived"
                                                      :archived   true
                                                      :definition (definition (:id synced) (:id synced-field))}
                      :model/Measure     on-unsynced {:table_id   (:id unsynced)
                                                      :name       "On an unsynced table"
                                                      :definition (definition (:id unsynced) (:id unsynced-field))}
                      :model/MeasureTest t-synced    {:measure_id (:id on-synced)}
                      :model/MeasureTest t-archived  {:measure_id (:id archived)}
                      :model/MeasureTest t-unsynced  {:measure_id (:id on-unsynced)}]
         (let [synced-ids (synced-measure-test-ids)]
           (testing "a test of a measure on a table published in a synced collection is synced"
             (is (contains? synced-ids (:id t-synced))))
           (testing "a test of an archived measure is not synced"
             (is (not (contains? synced-ids (:id t-archived)))))
           (testing "a test of a measure on a table that is not synced is not synced"
             (is (not (contains? synced-ids (:id t-unsynced)))))))))))

(deftest push-and-pull-measure-tests-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/MeasureTest]
        (do-with-synced-and-unsynced-tables
         (fn [{:keys [synced synced-field]}]
           (mt/with-temp [:model/Measure     measure {:table_id   (:id synced)
                                                      :name       "Ones"
                                                      :definition (definition (:id synced) (:id synced-field))}
                          :model/MeasureTest t       {:measure_id (:id measure)
                                                      :name       "Only ones"
                                                      :now        (t/offset-date-time "2026-10-13T09:00:00+09:00")}]
             (let [{v1 :version} (remote-sync.tu/push! url nil)
                   measure-path  (remote-sync.tu/entity-path! url "main" measure)
                   t-path        (remote-sync.tu/entity-path! url "main" t)]
               (testing "a push writes the test in the measure's directory, under its own name"
                 (is (some? measure-path))
                 (is (= (str (str/replace measure-path #"\.yaml$" "") "/only_ones.yaml") t-path)))
               (when t-path
                 (let [t-yaml (remote-sync.tu/read-file! url "main" t-path)]
                   (testing "the pushed file holds `now` in UTC"
                     (is (str/includes? (str t-yaml) "2026-10-13T00:00:00Z")))
                   (testing "a pull that removes the test's file deletes the test and keeps its measure"
                     (remote-sync.tu/commit! url "main" {t-path nil})
                     (let [{v2 :version :as result} (remote-sync.tu/pull! url v1)]
                       (is (=? {:status :success} result))
                       (is (not (t2/exists? :model/MeasureTest :entity_id (:entity_id t))))
                       (is (t2/exists? :model/Measure :id (:id measure)))
                       (testing "a pull that adds the test's file inserts the test"
                         (remote-sync.tu/commit! url "main" {t-path t-yaml})
                         (is (=? {:status :success} (remote-sync.tu/pull! url v2)))
                         (is (=? {:name "Only ones" :measure_id (:id measure)}
                                 (t2/select-one :model/MeasureTest :entity_id (:entity_id t))))
                         (testing "with the same moment"
                           (is (= (t/instant "2026-10-13T00:00:00Z")
                                  (some-> (t2/select-one-fn :now :model/MeasureTest :entity_id (:entity_id t))
                                          t/instant)))))))))))))))))

(deftest dirty-list-shows-measure-tests-under-their-measures-tables-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (do-with-synced-and-unsynced-tables
         (fn [{:keys [synced synced-field]}]
           (mt/with-temp [:model/Measure     measure {:table_id   (:id synced)
                                                      :name       "Ones"
                                                      :definition (definition (:id synced) (:id synced-field))}
                          :model/MeasureTest t       {:measure_id (:id measure) :name "Only ones"}]
             (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export"
                                                           {:branch "main" :message "Push"})]
               (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
             (measure-test/update-measure-tests! [{:id (:id t) :description "changed"}])
             (testing "a changed measure test is listed with its measure, the measure's table, and the table's collection"
               (is (=? [{:id          (:id t)
                         :model       "measuretest"
                         :sync_status "update"
                         :data        {:measure {:id    (:id measure)
                                                 :table {:id         (:id synced)
                                                         :collection {:name "Synced"}}}}}]
                       (filter (comp #{"measuretest"} :model)
                               (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))))))))))))

(deftest read-only-measure-test-writes-test
  (mt/with-premium-features #{:transforms-testing}
    (do-with-synced-and-unsynced-tables
     (fn [{:keys [synced synced-field unsynced unsynced-field]}]
       (mt/with-temp [:model/Measure     on-synced   {:table_id   (:id synced)
                                                      :name       "On a synced table"
                                                      :definition (definition (:id synced) (:id synced-field))}
                      :model/Measure     on-unsynced {:table_id   (:id unsynced)
                                                      :name       "On an unsynced table"
                                                      :definition (definition (:id unsynced) (:id unsynced-field))}
                      :model/MeasureTest t           {:measure_id (:id on-synced) :name "Synced test"}
                      :model/MeasureTest t-other     {:measure_id (:id on-unsynced) :name "Unsynced test"}]
         (remote-sync.tu/with-remote-sync ["file:///nonexistent/remote-sync-measure-test" :read-only]
           (testing (str "on a read-only instance, the write check of a synced measure refuses a superuser's update and"
                         " delete of its test")
             (mt/user-http-request :crowberto :put 403 (str "ee/measure-test/" (:id t)) {:name "Renamed"})
             (mt/user-http-request :crowberto :put 403 (str "ee/measure-test/" (:id t))
                                   {:now "2026-10-13T00:00:00Z"})
             (mt/user-http-request :crowberto :delete 403 (str "ee/measure-test/" (:id t)))
             (is (=? {:name "Synced test" :now nil} (t2/select-one :model/MeasureTest :id (:id t)))))
           (testing "on a read-only instance, a superuser can update the test of a measure on an unsynced table"
             (is (=? {:name "Renamed"}
                     (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" (:id t-other))
                                           {:name "Renamed"})))))
         (remote-sync.tu/with-remote-sync ["file:///nonexistent/remote-sync-measure-test" :read-write]
           (testing "on a read-write instance, a superuser can update the test of a measure on a synced table"
             (is (=? {:name "Renamed"}
                     (mt/user-http-request :crowberto :put 200 (str "ee/measure-test/" (:id t))
                                           {:name "Renamed"}))))))))))
