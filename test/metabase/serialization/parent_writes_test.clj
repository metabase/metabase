(ns metabase.serialization.parent-writes-test
  "A SerDes import writes a parent with its children through the parent's write functions, in one event of the
  parent."
  (:require
   [clojure.test :refer :all]
   [metabase.actions.models :as action]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.events.core :as events]
   [metabase.events.impl :as events.impl]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.lib.core :as lib]
   [metabase.metabot.models.metabot :as metabot]
   [metabase.queries.models.card :as card]
   [metabase.revisions.models.revision :as revision]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.transforms.models.transform :as transform]
   [metabase.transforms.models.transform-job :as transform-job]
   [metabase.transforms.models.transform-tag :as transform-tag]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- topics-of!
  "Call `thunk` as the admin, delivering every event it publishes, and return the frequencies of the topics of the
  events it publishes that carry something to deliver."
  [thunk]
  (let [topics   (atom [])
        original events.impl/publish-event!
        record   (fn [topic event]
                   (when-not (and (contains? event :changes) (empty? (:changes event)))
                     (swap! topics conj topic))
                   (original topic event))]
    (with-redefs-fn {#'events.impl/publish-event! record
                     #'events/publish-event!      record}
      #(mt/with-current-user (mt/user->id :crowberto)
         (thunk)))
    (frequencies @topics)))

(defn- import!
  "Import the `entities` of `model` as the admin, and return the frequencies of the topics of the events published."
  [model entities]
  (topics-of! #(serialization/load model entities)))

(defn- exported
  "The entity an export writes for the `model` row with `id`."
  [model id]
  (first (serialization/export-batch model [(t2/select-one model :id id)])))

(defn- max-id
  "The greatest id of `model`, 0 when it has no row."
  [model]
  (or (t2/select-one-fn :id model {:order-by [[:id :desc]]}) 0))

(defn- revisions-after
  "The Revisions of the `model-name` entity with `id` newer than the Revision with `revision-id`, oldest first."
  [model-name id revision-id]
  (t2/select :model/Revision :model model-name :model_id id :id [:> revision-id] {:order-by [[:id :asc]]}))

(defn- audit-topics-after
  "The frequencies of the topics of the audit rows of the Dashboard with `id` newer than the audit row with `audit-id`."
  [id audit-id]
  (frequencies (t2/select-fn-vec :topic :model/AuditLog :model "Dashboard" :model_id id :id [:> audit-id])))

(defn- dashcard
  "A dashcard of the Card `card-id` on the tab `tab-id` at row `row` and column `col`."
  [card-id tab-id row col]
  {:card_id card-id :dashboard_tab_id tab-id :row row :col col :size_x 4 :size_y 4})

(defn- dashboard-state
  "The name of the Dashboard with `id`, the names of its tabs, and the Card, column and series of each dashcard."
  [id]
  {:name      (t2/select-one-fn :name :model/Dashboard :id id)
   :tabs      (t2/select-fn-set :name :model/DashboardTab :dashboard_id id)
   :dashcards (set (for [{dashcard-id :id :keys [card_id col]} (t2/select :model/DashboardCard :dashboard_id id)]
                     [card_id col (vec (t2/select-fn-vec :card_id :model/DashboardCardSeries
                                                         :dashboardcard_id dashcard-id
                                                         {:order-by [[:position :asc]]}))]))})

(deftest dashboard-import-records-one-update-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-temp [:model/Collection {coll :id} {:name "Parent writes"}
                   :model/Card       {c1 :id}   {:collection_id coll}
                   :model/Card       {c2 :id}   {:collection_id coll}
                   :model/Card       {c3 :id}   {:collection_id coll}]
      (mt/with-model-cleanup [:model/Dashboard :model/Revision :model/AuditLog]
        (let [crowberto (mt/user->id :crowberto)
              dash      (mt/with-current-user crowberto
                          (:id (first (dashboard/create-dashboards!
                                       [{:name          "Imported"
                                         :creator_id    crowberto
                                         :collection_id coll
                                         :tabs          [{:id -1 :name "One" :position 0}]
                                         :dashcards     [(assoc (dashcard c1 -1 0 0) :series [c3])
                                                         (dashcard c2 -1 4 0)]}]))))
              entity    (exported :model/Dashboard dash)
              tab       (t2/select-one-pk :model/DashboardTab :dashboard_id dash)
              d1        (t2/select-one-pk :model/DashboardCard :dashboard_id dash :card_id c1)
              imported  {:name      "Imported"
                         :tabs      #{"One"}
                         :dashcards #{[c1 0 [c3]] [c2 0 []]}}
              audit-0   (max-id :model/AuditLog)
              _         (topics-of! #(dashboard/update-dashboard!
                                      dash
                                      {:name      "Changed"
                                       :tabs      [{:id tab :name "One" :position 0} {:id -2 :name "Two" :position 1}]
                                       :dashcards [(assoc (dashcard c1 tab 0 2) :id d1 :series [])
                                                   (assoc (dashcard c3 tab 4 1) :id -3)]}))
              changed   {:name      "Changed"
                         :tabs      #{"One" "Two"}
                         :dashcards #{[c1 2 []] [c3 1 []]}}
              api-audit (audit-topics-after dash audit-0)
              before    (max-id :model/Revision)
              audit-1   (max-id :model/AuditLog)]
          (testing "premise: the API change is in place"
            (is (= changed (dashboard-state dash))))
          (let [topics (import! :model/Dashboard [entity])]
            (testing "the import restores the columns, tabs, dashcards and series"
              (is (= imported (dashboard-state dash))))
            (testing "the import publishes one update event of the Dashboard and no create event"
              (is (= {:event/dashboard-update 1}
                     (select-keys topics [:event/dashboard-create :event/dashboard-update]))))
            (testing "the import records one Revision, holding the imported state"
              (is (=? [{:is_creation false
                        :object      {:name  "Imported"
                                      :tabs  [{:name "One"}]
                                      :cards [{:card_id c1 :col 0 :series [c3]} {:card_id c2 :col 0 :series []}]}}]
                      (revisions-after "Dashboard" dash before))))
            (testing "the import records the audit rows of the dashcards it adds and removes, as the API change did"
              (is (= {:dashboard-add-cards 1 :dashboard-remove-cards 1} api-audit))
              (is (= api-audit (audit-topics-after dash audit-1))))
            (testing "a revert to the Revision before the import restores the state before it"
              (revision/revert! {:id          dash
                                 :user-id     crowberto
                                 :revision-id before
                                 :entity      :model/Dashboard})
              (is (= changed (dashboard-state dash))))))))))

(deftest dashboard-import-records-one-creation-test
  (mt/with-temp [:model/Collection {coll :id} {:name "Parent writes"}
                 :model/Card       {c1 :id}   {:collection_id coll}
                 :model/Card       {c2 :id}   {:collection_id coll}]
    (mt/with-model-cleanup [:model/Dashboard :model/Revision]
      (let [crowberto (mt/user->id :crowberto)
            source    (mt/with-current-user crowberto
                        (:id (first (dashboard/create-dashboards!
                                     [{:name          "Source"
                                       :creator_id    crowberto
                                       :collection_id coll
                                       :tabs          [{:id -1 :name "One" :position 0}]
                                       :dashcards     [(assoc (dashcard c1 -1 0 0) :series [c2])]}]))))
            eid       (u/generate-nano-id)
            tab-eid   (u/generate-nano-id)
            entity    (-> (exported :model/Dashboard source)
                          (assoc :entity_id eid :name "Created")
                          (assoc-in [:tabs 0 :entity_id] tab-eid)
                          (update :dashcards (partial mapv #(assoc % :entity_id (u/generate-nano-id)
                                                                   :dashboard_tab_id tab-eid))))
            topics    (import! :model/Dashboard [entity])
            dash      (t2/select-one-pk :model/Dashboard :entity_id eid)
            tab       (t2/select-one-pk :model/DashboardTab :dashboard_id dash)]
        (testing "the import creates the Dashboard with its tab, dashcard and series"
          (is (= {:name "Created" :tabs #{"One"} :dashcards #{[c1 0 [c2]]}} (dashboard-state dash))))
        (testing "the import publishes one create event of the Dashboard and no update event"
          (is (= {:event/dashboard-create 1}
                 (select-keys topics [:event/dashboard-create :event/dashboard-update]))))
        (testing "the import records one creation Revision, holding the tab and the dashcard"
          (is (=? [{:is_creation true
                    :object      {:name  "Created"
                                  :tabs  [{:id tab :name "One"}]
                                  :cards [{:card_id c1 :dashboard_tab_id tab :series [c2]}]}}]
                  (revisions-after "Dashboard" dash 0))))))))

(deftest transform-import-records-one-update-test
  (mt/with-model-cleanup [:model/Transform :model/TransformTag :model/Revision]
    (let [crowberto     (mt/user->id :crowberto)
          [tag-a tag-b] (transform-tag/create-transform-tags! [{:name "Parent writes A"} {:name "Parent writes B"}])
          id            (mt/with-current-user crowberto
                          (:id (first (transform/create-transforms!
                                       [(assoc (mt/with-temp-defaults :model/Transform)
                                               :name "Imported" :tag_ids [(:id tag-a) (:id tag-b)])]))))
          _             (table-index/create-table-indexes!
                         [{:transform_id id :index_name "by_name"
                           :structured   {:kind :btree :name "by_name" :columns [{:name "name"}]}}])
          entity        (exported :model/Transform id)
          link-eids     (t2/select-fn-set :entity_id :model/TransformTransformTag :transform_id id)
          _             (topics-of! #(transform/update-transform! id {:name "Changed" :tag_ids [(:id tag-b)]}))
          _             (table-index/delete-table-indexes! (t2/select-pks-vec :model/TableIndex :transform_id id))
          before        (max-id :model/Revision)
          topics        (import! :model/Transform [entity])]
      (testing "the import restores the name, the tag links with their entity ids, and the index request"
        (is (= "Imported" (t2/select-one-fn :name :model/Transform :id id)))
        (is (= [(:id tag-a) (:id tag-b)]
               (t2/select-fn-vec :tag_id :model/TransformTransformTag :transform_id id {:order-by [[:position :asc]]})))
        (is (= link-eids (t2/select-fn-set :entity_id :model/TransformTransformTag :transform_id id)))
        (is (= ["by_name"] (t2/select-fn-vec :index_name :model/TableIndex :transform_id id))))
      (testing "the import publishes one update event of the Transform"
        (is (= {:event/transform-update 1} (select-keys topics [:event/transform-create :event/transform-update]))))
      (testing "the import records one Revision, holding the imported name"
        (is (=? [{:object {:name "Imported"}}] (revisions-after "Transform" id before))))
      (testing "a revert to the Revision before the import restores the name before it"
        (revision/revert! {:id id :user-id crowberto :revision-id before :entity :model/Transform})
        (is (= "Changed" (t2/select-one-fn :name :model/Transform :id id)))))))

(deftest transform-job-import-records-one-update-test
  (mt/with-temp-scheduler!
    (mt/with-model-cleanup [:model/TransformJob :model/TransformTag]
      (let [[tag-a tag-b] (transform-tag/create-transform-tags! [{:name "Job writes A"} {:name "Job writes B"}])
            id            (:id (first (transform-job/create-transform-jobs! [{:name     "Imported"
                                                                              :schedule "0 0 0 * * ? *"
                                                                              :tag_ids  [(:id tag-a)]}])))
            entity        (exported :model/TransformJob id)
            _             (transform-job/update-transform-job! id {:name "Changed" :tag_ids [(:id tag-b)]})
            topics        (import! :model/TransformJob [entity])]
        (testing "the import restores the name and the tag links"
          (is (= "Imported" (t2/select-one-fn :name :model/TransformJob :id id)))
          (is (= [(:id tag-a)] (t2/select-fn-vec :tag_id :model/TransformJobTransformTag :job_id id))))
        (testing "the import publishes one update event of the job"
          (is (= {:event/transform-job-update 1}
                 (select-keys topics [:event/transform-job-create :event/transform-job-update]))))))))

(deftest action-import-records-one-update-test
  (mt/with-model-cleanup [:model/Card :model/Action]
    (let [crowberto (mt/user->id :crowberto)
          query     #(lib/native-query (mt/metadata-provider) %)
          [model]   (card/create-cards! [{:name                   "Parent writes model"
                                          :type                   :model
                                          :creator_id             crowberto
                                          :database_id            (mt/id)
                                          :display                :table
                                          :visualization_settings {}
                                          :dataset_query          (query "SELECT 1")}])
          [{id :id}] (action/create-actions! [{:name          "Imported"
                                               :type          :query
                                               :model_id      (:id model)
                                               :database_id   (mt/id)
                                               :dataset_query (query "SELECT * FROM venues")}])
          entity    (exported :model/Action id)
          _         (action/update-action! id {:name "Changed" :dataset_query (query "SELECT * FROM users")} nil)
          topics    (import! :model/Action [entity])]
      (testing "the import restores the name and the query of its details"
        (is (= "Imported" (t2/select-one-fn :name :model/Action :id id)))
        (is (= "SELECT * FROM venues"
               (lib/raw-native-query (t2/select-one-fn :dataset_query :model/QueryAction :action_id id)))))
      (testing "the import publishes one update event of the Action"
        (is (= {:event/action-update 1} (select-keys topics [:event/action-create :event/action-update])))))))

(deftest metabot-import-writes-prompts-with-metabot-test
  (mt/with-temp [:model/Card {c1 :id} {:type :metric}
                 :model/Card {c2 :id} {:type :model}]
    (mt/with-model-cleanup [:model/Metabot]
      (let [[{id :id}] (metabot/create-metabots! [{:name    "Imported"
                                                   :prompts [{:card_id c1 :prompt "Kept"} {:card_id c2 :prompt "Gone"}]}])
            entity     (exported :model/Metabot id)
            kept       (t2/select-one-pk :model/MetabotPrompt :metabot_id id :prompt "Kept")]
        (metabot/update-metabots! [{:id      id
                                    :name    "Changed"
                                    :prompts [{:id kept :prompt "Kept changed"} {:card_id c2 :prompt "Added"}]}])
        (testing "premise: the update replaced the prompts"
          (is (= #{"Kept changed" "Added"} (t2/select-fn-set :prompt :model/MetabotPrompt :metabot_id id))))
        (import! :model/Metabot [entity])
        (testing "the import restores the name and the prompts, keeping the stored prompt it matches"
          (is (= "Imported" (t2/select-one-fn :name :model/Metabot :id id)))
          (is (= #{"Kept" "Gone"} (t2/select-fn-set :prompt :model/MetabotPrompt :metabot_id id)))
          (is (= "Kept" (t2/select-one-fn :prompt :model/MetabotPrompt :id kept))))))))
