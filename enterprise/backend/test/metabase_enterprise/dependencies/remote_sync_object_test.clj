(ns ^:synchronized metabase-enterprise.dependencies.remote-sync-object-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [environ.core :as env]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.models.remote-sync-object :as models.remote-sync-object]
   [metabase-enterprise.dependencies.remote-sync-object :as deps.remote-sync-object]
   [metabase-enterprise.dependencies.task.dependency :as task.dependency]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.dependencies.task.status-sweep :as task.status-sweep]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.timeline.models.timeline-event :as timeline-event]
   [metabase.users.models.user :as user]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- stored-yaml!
  "The YAML the RemoteSyncObject of the row of `model` with `id` holds after the jobs drain, once the hourly task gave
  the rows created without an event their RemoteSyncObjects."
  [model id]
  (task.status-sweep/insert-missing-statuses!)
  (task.remote-sync-object/drain!)
  (t2/select-one-fn :yaml :model/RemoteSyncObject :entity_type model :entity_id id))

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
      (testing "email of user that exports refer to reaches YAML with daily refresh"
        (user/update-users! [{:id (:id creator) :email "renamed@example.com"}])
        (is (not (str/includes? (stored-yaml! :model/Card (:id question)) "renamed@example.com")))
        (#'task.remote-sync-object/refresh!)
        (is (str/includes? (stored-yaml! :model/Card (:id question)) "renamed@example.com")))
      (testing "row that is no longer synced loses its RemoteSyncObject"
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

(deftest write-before-first-export-inserts-stale-row-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Collection unsynced {:name "Unsynced" :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}
                   :model/Card       other    {:name "Other" :collection_id (:id unsynced)}]
      (t2/delete! :model/RemoteSyncObject :entity_type :model/Card :entity_id [:in [(:id question) (:id other)]])
      (card/update-cards! [{:id (:id question) :name "Renamed question"}
                           {:id (:id other) :name "Renamed other"}])
      (is (=? {:stale pos-int? :yaml nil}
              (t2/select-one :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id question))))
      (is (not (t2/exists? :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id other)))))))

(deftest pinning-card-marks-dashboards-it-shifts-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question  {:name "Question" :collection_id (:id synced)}
                   :model/Dashboard  dashboard {:name "Dashboard" :collection_id (:id synced) :collection_position 1}]
      (is (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) "collection_position: 1"))
      (mt/user-http-request :crowberto :put 200 (str "card/" (:id question)) {:collection_position 1})
      (is (= 2 (t2/select-one-fn :collection_position :model/Dashboard :id (:id dashboard))))
      (is (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) "collection_position: 2")))))

(deftest deleted-card-marks-dashboards-using-it-as-values-source-test
  (mt/with-premium-features #{:remote-sync :dependencies}
    (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       source    {:name "Source" :collection_id (:id synced)}
                   :model/Dashboard  dashboard {:name       "Dashboard"
                                                :collection_id (:id synced)
                                                :parameters [{:id                   "p"
                                                              :name                 "P"
                                                              :slug                 "p"
                                                              :type                 :category
                                                              :values_source_type   :card
                                                              :values_source_config {:card_id (:id source)}}]}]
      (task.status-sweep/insert-missing-statuses!)
      (task.util/drain! [#(task.dependency/run-batch-in-place! {})])
      (is (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) (:entity_id source)))
      (card/delete-cards! [(:id source)])
      (is (not (str/includes? (stored-yaml! :model/Dashboard (:id dashboard)) (:entity_id source)))))))

(deftest renamed-table-marks-cards-querying-it-test
  (mt/with-premium-features #{:remote-sync :dependencies}
    (mt/with-temp [:model/Database   database {:name "Warehouse"}
                   :model/Table      table    {:db_id (:id database) :name "orders" :schema "public"}
                   :model/Field      _        {:table_id (:id table) :name "id" :base_type :type/Integer}
                   :model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}]
      (let [mp       (lib-be/application-database-metadata-provider (:id database))
            question (first (card/create-cards! [{:name          "Question"
                                                  :collection_id (:id synced)
                                                  :display       :table
                                                  :creator_id    (mt/user->id :crowberto)
                                                  :dataset_query (lib/query mp (lib.metadata/table mp (:id table)))
                                                  :visualization_settings {}}]))]
        (try
          (task.util/drain! [#(task.dependency/run-batch-in-place! {})])
          (is (str/includes? (stored-yaml! :model/Card (:id question)) "orders"))
          (table/update-tables! [{:id (:id table) :name "archived_orders"}])
          (is (str/includes? (stored-yaml! :model/Card (:id question)) "archived_orders"))
          (finally
            (card/delete-cards! [(:id question)])))))))

(deftest export-batch-deletes-objects-of-rows-it-does-not-export-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-model-cleanup [:model/RemoteSyncObject]
      (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       question {:name "Question" :collection_id (:id synced)}
                     :model/Card       unsynced {:name "Unsynced"}]
        (let [ids [(:id question) (:id unsynced) 999999]]
          (models.remote-sync-object/insert-remote-sync-objects! :model/Card (set ids))
          (models.remote-sync-object/insert-remote-sync-objects! :model/NotExported #{1})
          (deps.remote-sync-object/export-remote-sync-objects! 100)
          (testing "a batch keeps the object of the synced row and deletes those of the unsynced and deleted rows"
            (is (= #{(:id question)}
                   (t2/select-fn-set :entity_id :model/RemoteSyncObject :entity_type :model/Card :entity_id [:in ids]))))
          (testing "a batch deletes the objects of a model that remote sync does not export"
            (is (not (t2/exists? :model/RemoteSyncObject :entity_type :model/NotExported)))))))))

(deftest drain-stops-at-time-limit-test
  (with-redefs-fn {#'task.util/drain-millis 50}
    (fn []
      (is (= :limited (task.util/drain! [(constantly :worked)]))))))

(deftest refused-store-counts-failure-of-its-row-only-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced  {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       refused {:name "Refused" :collection_id (:id synced)}
                   :model/Card       stored  {:name "Stored" :collection_id (:id synced)}]
      (task.remote-sync-object/drain!)
      (card/update-cards! [{:id (:id refused) :name "Refused again"} {:id (:id stored) :name "Stored again"}])
      (let [store! (mt/original-fn #'models.remote-sync-object/store-remote-sync-objects!)]
        (mt/with-dynamic-fn-redefs [models.remote-sync-object/store-remote-sync-objects!
                                    (fn [model id->columns id->stale]
                                      (when (contains? id->columns (:id refused))
                                        (throw (ex-info "Packet too large" {})))
                                      (store! model id->columns id->stale))]
          (task.remote-sync-object/drain!)))
      (is (=? {:terminal true :stale pos-int?}
              (t2/select-one :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id refused))))
      (is (str/includes? (stored-yaml! :model/Card (:id stored)) "Stored again")))))

(deftest remote-sync-object-store-batches-bound-size-test
  (let [remote-sync-object-store-batches (var-get #'dependencies.db/remote-sync-object-store-batches)
        max-chars     (var-get #'dependencies.db/remote-sync-object-store-partition-chars)
        max-ids       (var-get #'dependencies.db/remote-sync-object-store-partition-size)
        id->update    {1 {:yaml "a"} 2 {:yaml "b" :resources (apply str (repeat max-chars "x"))} 3 {:yaml "c"}}]
    (testing "entity whose resources fill batch gets one of its own"
      (is (= [[1] [2] [3]] (remote-sync-object-store-batches [1 2 3] id->update))))
    (testing "small entities share batches of at most remote-sync-object-store-partition-size"
      (is (= [(range 1 (inc max-ids)) [(inc max-ids)]]
             (remote-sync-object-store-batches (range 1 (+ 2 max-ids)) (constantly {:yaml "a"})))))))

(deftest database-rename-marks-rows-of-every-worktree-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Database           database       {:name "Before"}
                   :model/RemoteSyncWorktree {worktree :id} {:branch "other" :is_default false :creator_id (mt/user->id :rasta)}]
      (let [stale (fn [worktree-id]
                    (mdb/with-worktree-scope worktree-id
                      (t2/select-one-fn :stale :model/RemoteSyncObject :entity_type :model/Card :entity_id 999999)))]
        (try
          (doseq [worktree-id [1 worktree]]
            (mdb/with-worktree-scope worktree-id
              (t2/insert! :model/RemoteSyncObject {:entity_type :model/Card :entity_id 999999 :stale 0 :yaml "name: x"
                                                   :blob_id "0" :version "x"})))
          (database/update-databases! [{:id (:id database) :name "After"}])
          (is (= [1 1] (mapv stale [1 worktree])))
          (finally
            (mdb/with-all-worktrees-scope
              (t2/delete! :model/RemoteSyncObject :entity_type :model/Card :entity_id 999999))))))))

(deftest write-during-export-keeps-row-stale-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (task.remote-sync-object/drain!)
      (card/update-cards! [{:id (:id question) :name "First"}])
      (let [remote-sync-object-export-rows (mt/original-fn #'dependencies.db/remote-sync-object-export-rows)]
        (mt/with-dynamic-fn-redefs [dependencies.db/remote-sync-object-export-rows
                                    (fn [model ids]
                                      (let [rows (remote-sync-object-export-rows model ids)]
                                        (card/update-cards! [{:id (:id question) :name "Second"}])
                                        rows))]
          (deps.remote-sync-object/export-remote-sync-objects! 100)))
      (testing "export that a write overtakes keeps the row stale, so the next export stores the write"
        (is (pos? (t2/select-one-fn :stale :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id question))))
        (is (str/includes? (stored-yaml! :model/Card (:id question)) "name: Second"))))))

(deftest failing-export-gives-up-until-write-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (task.remote-sync-object/drain!)
      (card/update-cards! [{:id (:id question) :name "Renamed"}])
      (let [status #(t2/select-one [:model/RemoteSyncObject :fail_count :terminal]
                                   :entity_type :model/Card :entity_id (:id question))]
        (mt/with-dynamic-fn-redefs [serialization/export-batch (fn [_model rows] (mapv (fn [_] (ex-info "boom" {})) rows))]
          (dotimes [_ 5] (deps.remote-sync-object/export-remote-sync-objects! 100))
          (testing "export that keeps failing is given up"
            (is (=? {:terminal true} (status)))))
        (testing "write tries it again"
          (card/update-cards! [{:id (:id question) :name "Renamed again"}])
          (is (=? {:fail_count 0 :terminal false} (status)))
          (is (str/includes? (stored-yaml! :model/Card (:id question)) "name: Renamed again")))))))

(deftest remote-sync-objects-exports-rows-job-left-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Card       question {:name "Question" :collection_id (:id synced)}]
      (with-redefs [env/env (assoc env/env :mb-dependency-remote-sync-object-batch-size "0")]
        (task.remote-sync-object/drain!)
        (testing "row the disabled job did not export is exported in place"
          (is (nil? (t2/select-one :model/RemoteSyncObject :entity_type :model/Card :entity_id (:id question))))
          (is (str/includes? (some #(when (= (:id question) (:id (:row %))) (:yaml %))
                                   (deps.remote-sync-object/remote-sync-objects :model/Card []))
                             "name: Question")))))))
