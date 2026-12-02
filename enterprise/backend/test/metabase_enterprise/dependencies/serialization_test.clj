(ns ^:synchronized metabase-enterprise.dependencies.serialization-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [environ.core :as env]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.serialization :as deps.serialization]
   [metabase-enterprise.dependencies.serialized-entities :as serialized-entities]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.queries.models.card :as card]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.timeline.models.timeline-event :as timeline-event]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- stored-yaml!
  "The YAML the SerializedEntity of the row of `model` with `id` holds after the jobs drain."
  [model id]
  (serialized-entities/drain!)
  (t2/select-one-fn :yaml :model/SerializedEntity :entity_type (name model) :entity_id id))

(deftest writes-reach-stored-yaml-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/User       creator  {:email "creator@example.com"}
                   :model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced) :creator_id (:id creator)}
                   :model/Timeline   timeline {:name "Releases" :collection_id (:id synced)}]
      (is (str/includes? (stored-yaml! :model/Card (:id question)) "name: Question"))
      (testing "own row"
        (card/update-cards! [{:id (:id question) :name "Renamed question"}])
        (is (str/includes? (stored-yaml! :model/Card (:id question)) "name: Renamed question")))
      (testing "child row marks its parent"
        (timeline-event/create-timeline-events! [{:timeline_id  (:id timeline)
                                                  :name         "Launch"
                                                  :timestamp    #t "2026-12-01T00:00Z"
                                                  :timezone     "UTC"
                                                  :time_matters false
                                                  :creator_id   (:id creator)}])
        (is (str/includes? (stored-yaml! :model/Timeline (:id timeline)) "name: Launch")))
      (testing "email of user that exports refer to marks every row"
        (user/update-users! [{:id (:id creator) :email "renamed@example.com"}])
        (is (str/includes? (stored-yaml! :model/Card (:id question)) "renamed@example.com")))
      (testing "row that is no longer synced loses its SerializedEntity"
        (mt/with-temp [:model/Collection unsynced {:name "Unsynced" :location "/"}]
          (card/update-cards! [{:id (:id question) :collection_id (:id unsynced)}])
          (is (nil? (stored-yaml! :model/Card (:id question)))))))))

(deftest deleted-card-marks-dashboards-showing-it-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       series    {:name "Series" :collection_id (:id synced)}
                   :model/Card       shown     {:name "Shown" :collection_id (:id synced)}
                   :model/Dashboard  dashboard {:name "Dashboard" :collection_id (:id synced)}]
      (dashboard/add-dashcards! [{:dashboard_id (:id dashboard) :card_id (:id shown) :series [(:id series)]
                                  :row 0 :col 0 :size_x 4 :size_y 4}])
      (is (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) (:entity_id series)))
      (testing "card that is series of dashcard"
        (card/delete-cards! [(:id series)])
        (is (not (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) (:entity_id series)))))
      (testing "card of dashcard"
        (card/delete-cards! [(:id shown)])
        (is (not (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) (:entity_id shown))))))))

(deftest deleted-collection-marks-data-app-using-it-test
  (mt/with-premium-features #{:remote-sync :data-apps}
    (mt/with-temp [:model/Collection resources {:name "Resources" :location "/"}
                   :model/DataApp    app       {:name "App" :slug "deleted-collection-app" :resource_collection_id (:id resources)}]
      (is (str/includes? (stored-yaml! :model/DataApp (:id app)) (:entity_id resources)))
      (collection/delete-collections! [(:id resources)])
      (is (not (str/includes? (stored-yaml! :model/DataApp (:id app)) (:entity_id resources)))))))

(deftest store-batches-bound-size-test
  (let [store-batches (var-get #'dependencies.db/store-batches)
        max-chars     (var-get #'dependencies.db/store-partition-chars)
        max-ids       (var-get #'dependencies.db/store-partition-size)
        id->update    {1 {:yaml "a"} 2 {:yaml "b" :resources (apply str (repeat max-chars "x"))} 3 {:yaml "c"}}]
    (testing "entity whose resources fill batch gets one of its own"
      (is (= [[1] [2] [3]] (store-batches [1 2 3] id->update))))
    (testing "small entities share batches of at most store-partition-size"
      (is (= [(range 1 (inc max-ids)) [(inc max-ids)]]
             (store-batches (range 1 (+ 2 max-ids)) (constantly {:yaml "a"})))))))

(deftest email-change-marks-rows-of-every-worktree-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/User               user           {:email "before@example.com"}
                   :model/RemoteSyncWorktree {worktree :id} {:branch "other" :is_default false :creator_id (mt/user->id :rasta)}]
      (let [stale (fn [worktree-id]
                    (mdb/with-worktree-scope worktree-id
                      (t2/select-one-fn :stale :model/SerializedEntity :entity_type "Card" :entity_id 999999)))]
        (try
          (doseq [worktree-id [1 worktree]]
            (mdb/with-worktree-scope worktree-id
              (t2/insert! :model/SerializedEntity {:entity_type "Card" :entity_id 999999 :stale 0 :yaml "name: x"
                                                   :blob_id "0" :version "x"})))
          (user/update-users! [{:id (:id user) :email "after@example.com"}])
          (is (= [1 1] (mapv stale [1 worktree])))
          (finally
            (mdb/with-all-worktrees-scope
              (t2/delete! :model/SerializedEntity :entity_type "Card" :entity_id 999999))))))))

(deftest write-during-export-keeps-row-stale-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (serialized-entities/drain!)
      (card/update-cards! [{:id (:id question) :name "First"}])
      (let [serialized-rows (mt/original-fn #'dependencies.db/serialized-rows)]
        (mt/with-dynamic-fn-redefs [dependencies.db/serialized-rows
                                    (fn [model ids]
                                      (let [rows (serialized-rows model ids)]
                                        (card/update-cards! [{:id (:id question) :name "Second"}])
                                        rows))]
          (deps.serialization/export-serialized-entities! 100)))
      (testing "export that a write overtakes keeps the row stale, so the next export stores the write"
        (is (pos? (t2/select-one-fn :stale :model/SerializedEntity :entity_type "Card" :entity_id (:id question))))
        (is (str/includes? (stored-yaml! :model/Card (:id question)) "name: Second"))))))

(deftest failing-export-gives-up-until-write-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (serialized-entities/drain!)
      (card/update-cards! [{:id (:id question) :name "Renamed"}])
      (let [status #(t2/select-one [:model/SerializedEntity :fail_count :terminal]
                                   :entity_type "Card" :entity_id (:id question))]
        (mt/with-dynamic-fn-redefs [serialization/export-batch (fn [_model rows] (mapv (fn [_] (ex-info "boom" {})) rows))]
          (dotimes [_ 5] (deps.serialization/export-serialized-entities! 100))
          (testing "export that keeps failing is given up"
            (is (=? {:terminal true} (status)))))
        (testing "write tries it again"
          (card/update-cards! [{:id (:id question) :name "Renamed again"}])
          (is (=? {:fail_count 0 :terminal false} (status)))
          (is (str/includes? (stored-yaml! :model/Card (:id question)) "name: Renamed again")))))))

(deftest serialized-entities-exports-rows-job-left-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (with-redefs [env/env (assoc env/env :mb-dependency-serialization-batch-size "0")]
        (serialized-entities/drain!)
        (testing "row the disabled job did not export is exported in place"
          (is (nil? (t2/select-one :model/SerializedEntity :entity_type "Card" :entity_id (:id question))))
          (is (str/includes? (some #(when (= (:id question) (:id (:row %))) (:yaml %))
                                   (serialized-entities/serialized-entities :model/Card []))
                             "name: Question")))))))
