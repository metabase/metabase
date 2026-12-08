(ns metabase-enterprise.data-testing.action-remote-sync-test
  "Remote sync of action tests: an action test syncs exactly when its action does."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.models.action-test :as data-testing.models.action-test]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.app-db.query :as mdb.query]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- synced-action-test-ids
  "The ids of the action tests whose documents a push would commit."
  []
  (into #{}
        (keep (fn [{[model id] :row}] (when (= :model/ActionTest model) id)))
        (vals (content/local-documents))))

(deftest action-tests-follow-their-actions-test
  (mt/with-premium-features #{:remote-sync}
    (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                   :model/Collection unsynced {:name "Unsynced" :location "/"}]
      (mt/with-actions [_                       {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                                 :collection_id (:id synced)}
                        {synced-action :action-id}   {}
                        {archived-action :action-id} {:archived true}]
        (mt/with-actions [_                         {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                                     :collection_id (:id unsynced)}
                          {unsynced-action :action-id} {}]
          (mt/with-temp [:model/ActionTest t-synced   {:action_id synced-action}
                         :model/ActionTest t-unsynced {:action_id unsynced-action}
                         :model/ActionTest t-archived {:action_id archived-action}]
            (let [synced-ids (synced-action-test-ids)]
              (testing "a test of an action in a synced collection is synced"
                (is (contains? synced-ids (:id t-synced))))
              (testing "a test of an action in an unsynced collection is not synced"
                (is (not (contains? synced-ids (:id t-unsynced)))))
              (testing "a test of an archived action is not synced"
                (is (not (contains? synced-ids (:id t-archived))))))))))))

(deftest synced-action-test-items-binds-one-partition-of-ids-per-statement-test
  (testing "the listing of action tests binds at most one partition of ids per statement, as the card-test listing does"
    (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {:keys [action-id]} {}]
      (mt/with-temp [:model/ActionTest test-a {:action_id action-id}
                     :model/ActionTest test-b {:action_id action-id}
                     :model/ActionTest test-c {:action_id action-id}]
        (let [ids    (mapv :id [test-a test-b test-c])
              bound  (atom [])
              select t2/select]
          (with-redefs [mdb.query/select-partition-size 2
                        t2/select (fn [model & args]
                                    (when (and (vector? model) (= :model/ActionTest (first model)))
                                      (let [[_in in-ids] (second args)]
                                        (swap! bound conj (count in-ids))))
                                    (apply select model args))]
            (let [items (data-testing.db/synced-action-test-items ids)]
              (testing "every test is listed, with its action"
                (is (= (set ids) (set (map :id items))))
                (is (every? #(= action-id (get-in % [:action :id])) items)))
              (testing "each statement binds at most two ids"
                (is (= [2 1] @bound))))))))))

(deftest push-writes-action-tests-next-to-their-actions-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}]
        (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                               :collection_id (:id synced)}
                          {:keys [action-id]} {:name "Refund"}]
          (mt/with-temp [:model/ActionTest t {:action_id action-id :name "Refunds one order" :parameters {"id" 1}}]
            (is (=? {:status :success} (remote-sync.tu/push! url nil)))
            (testing "a test of a synced action is in the action's directory, under its own name"
              (is (= (str (str/replace (remote-sync.tu/entity-path! url "main" (t2/select-one :model/Action :id action-id))
                                       #"\.yaml$" "")
                          "/refunds_one_order.yaml")
                     (remote-sync.tu/entity-path! url "main" t))))))))))

(deftest dirty-list-shows-action-tests-under-their-actions-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}]
          (mt/with-actions [{model-id :id}      {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                                 :name "Synced model" :collection_id (:id synced)}
                            {:keys [action-id]} {:name "Refund"}]
            (mt/with-temp [:model/ActionTest t {:action_id action-id :name "Edited test"}]
              (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export"
                                                            {:branch "main" :message "Push"})]
                (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
              (data-testing.models.action-test/update-action-tests! [{:id (:id t) :description "changed"}])
              (testing "a changed action test is listed with its action, the action's model, and the model's collection"
                (is (=? {:id          (:id t)
                         :model       "actiontest"
                         :sync_status "update"
                         :data        {:action {:id    action-id
                                                :name  "Refund"
                                                :model {:id         model-id
                                                        :name       "Synced model"
                                                        :collection {:id (:id synced) :name "Synced"}}}}}
                        (some #(when (= "actiontest" (:model %)) %)
                              (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))))))))))))

(deftest pull-action-tests-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/ActionTest]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}]
          (mt/with-actions [_                   {:type          :model
                                                 :dataset_query (data-testing.test-util/table-query :categories)
                                                 :collection_id (:id synced)}
                            {:keys [action-id]} {:name "Refund"}]
            (mt/with-temp [:model/ActionTest t {:action_id action-id :name "Refunds one order" :parameters {"id" 1}}]
              (let [{v1 :version} (remote-sync.tu/push! url nil)
                    t-path        (remote-sync.tu/entity-path! url "main" t)
                    _             (is (some? t-path) "the push wrote the test's file")
                    t-yaml        (some->> t-path (remote-sync.tu/read-file! url "main"))
                    changed-yaml  (-> (str t-yaml)
                                      (str/replace "name: Refunds one order" "name: Remote name")
                                      (str/replace #"(?m)^(\s+)id: 1$" "$1id: 2"))
                    pulled-test   #(t2/select-one :model/ActionTest :entity_id (:entity_id t))
                    revisions     #(t2/count :model/Revision :model "ActionTest")
                    before        (revisions)
                    published     (atom [])
                    publish       events/publish-event!]
                (testing "premise: the changed file differs from the pushed one in the name and in a parameter value"
                  (is (str/includes? changed-yaml "name: Remote name"))
                  (is (str/includes? changed-yaml "id: 2")))
                (with-redefs [events/publish-event! (fn [topic event]
                                                      (swap! published conj [topic (:user-id event)])
                                                      (publish topic event))]
                  (testing "a pull that changes a test's file updates the test, its parameter values too"
                    (remote-sync.tu/commit! url "main" {t-path changed-yaml})
                    (let [{v2 :version :as result} (remote-sync.tu/pull! url v1)]
                      (is (=? {:status :success :outcome {:kind "pulled" :count 1}} result))
                      (is (=? {:id (:id t) :name "Remote name" :parameters {"id" 2} :action_id action-id}
                              (pulled-test)))
                      (testing "a pull that removes a test's file deletes the test and keeps its action"
                        (remote-sync.tu/commit! url "main" {t-path nil})
                        (let [{v3 :version :as result} (remote-sync.tu/pull! url v2)]
                          (is (=? {:status :success :outcome {:kind "pulled" :count 1}} result))
                          (is (nil? (pulled-test)))
                          (is (t2/exists? :model/Action :id action-id))
                          (testing "a pull that adds a test's file inserts the test"
                            (remote-sync.tu/commit! url "main" {t-path t-yaml})
                            (is (=? {:status :success :outcome {:kind "pulled" :count 1}}
                                    (remote-sync.tu/pull! url v3)))
                            (is (=? {:name "Refunds one order" :parameters {"id" 1} :action_id action-id}
                                    (pulled-test)))))))))
                (testing "no pull records an action test revision, and its action test events name no user"
                  (is (= #{[:event/action-test-update nil]
                           [:event/action-test-delete nil]
                           [:event/action-test-create nil]}
                         (into #{}
                               (filter (comp #{:event/action-test-create
                                               :event/action-test-update
                                               :event/action-test-delete}
                                             first))
                               @published)))
                  (is (= before (revisions))))))))))))

(deftest read-only-action-test-writes-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-model-cleanup [:model/ActionTest]
      (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Collection unsynced {:name "Unsynced" :location "/"}]
        (mt/with-actions [_                          {:type          :model
                                                      :dataset_query (data-testing.test-util/table-query :categories)
                                                      :collection_id (:id synced)}
                          {synced-action :action-id} {}]
          (mt/with-actions [_                         {:type          :model
                                                       :dataset_query (data-testing.test-util/table-query :categories)
                                                       :collection_id (:id unsynced)}
                            {other-action :action-id} {}]
            (mt/with-temp [:model/ActionTest t       {:action_id synced-action :name "Synced test"}
                           :model/ActionTest t-other {:action_id other-action :name "Unsynced test"}]
              (let [can-write?  #(mt/with-test-user :crowberto
                                   (mi/can-write? (t2/hydrate (t2/select-one :model/ActionTest :id (:id t))
                                                              :can_write)))
                    can-create? #(mt/with-test-user :crowberto
                                   (mi/can-create? :model/ActionTest {:action_id synced-action :name "New test"}))]
                (remote-sync.tu/with-remote-sync ["file:///nonexistent/remote-sync-action-test" :read-only]
                  (testing (str "on a read-only instance, the write check of a synced action refuses a superuser's"
                                " create, update and delete of its test")
                    (is (false? (can-write?)))
                    (is (false? (can-create?)))
                    (mt/user-http-request :crowberto :post 403 "ee/action-test"
                                          {:action_id    synced-action
                                           :name         "New test"
                                           :parameters   {"id" 1}
                                           :inputs       [(data-testing.test-util/categories-input)]
                                           :expectations [(data-testing.test-util/categories-named "Toy" "Food")]})
                    (mt/user-http-request :crowberto :put 403 (str "ee/action-test/" (:id t)) {:name "Renamed"})
                    (mt/user-http-request :crowberto :delete 403 (str "ee/action-test/" (:id t)))
                    (is (= ["Synced test"] (t2/select-fn-vec :name :model/ActionTest :action_id synced-action))))
                  (testing (str "on a read-only instance, the write check of an unsynced action lets a superuser update"
                                " its test")
                    (is (=? {:name "Renamed"}
                            (mt/user-http-request :crowberto :put 200 (str "ee/action-test/" (:id t-other))
                                                  {:name "Renamed"})))))
                (remote-sync.tu/with-remote-sync ["file:///nonexistent/remote-sync-action-test" :read-write]
                  (testing (str "on a read-write instance, the write check of a synced action lets a superuser update"
                                " its test")
                    (is (true? (can-write?)))
                    (is (true? (can-create?)))
                    (is (=? {:name "Renamed"}
                            (mt/user-http-request :crowberto :put 200 (str "ee/action-test/" (:id t))
                                                  {:name "Renamed"})))))))))))))
