(ns metabase.revisions.api-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.revisions.api-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.revisions.models.revision :as revision]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(def ^:private rasta-revision-info
  (delay
    {:id (mt/user->id :rasta), :common_name "Rasta Toucan", :first_name "Rasta", :last_name "Toucan"}))

(defn- venues-segment-definition
  "A full query on venues filtered by price greater than 25."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/filter (lib/> (lib.metadata/field mp (mt/id :venues :price)) 25)))))

(defn- table-segment-definition
  "A full query on `table-id` in `database-id` with an always-true filter."
  [database-id table-id]
  (let [mp (lib-be/application-database-metadata-provider database-id)]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/filter (lib/= 1 1)))))

(defn- get-revisions [entity object-id]
  (for [revision (mt/user-http-request :rasta :get "revision" :entity entity, :id object-id)]
    (dissoc revision :timestamp :id)))

(defn- create-card-revision! [card-id is-creation? user]
  (revisions.tu/push-revision!
   {:object       (t2/select-one :model/Card :id card-id)
    :entity       :model/Card
    :id           card-id
    :user-id      (mt/user->id user)
    :is-creation? is-creation?}))

(defn- create-dashboard-revision!
  "Fetch the latest version of a Dashboard and save a revision entry for it. Returns the fetched Dashboard."
  [dash-id is-creation? user]
  (revisions.tu/push-revision!
   {:object       (t2/select-one :model/Dashboard :id dash-id)
    :entity       :model/Dashboard
    :id           dash-id
    :user-id      (mt/user->id user)
    :is-creation? is-creation?}))

(defn- create-transform-revision! [transform-id is-creation? user]
  (revisions.tu/push-revision!
   {:object       (t2/select-one :model/Transform :id transform-id)
    :entity       :model/Transform
    :id           transform-id
    :user-id      (mt/user->id user)
    :is-creation? is-creation?}))

;;; # GET /revision

; Things we are testing for:
;  1. ordered by timestamp DESC
;  2. :user is hydrated
;  3. :description is calculated

;; case with no revisions (maintains backwards compatibility with old installs before revisions)
(deftest ^:parallel no-revisions-test
  (testing "Loading revisions, where there are no revisions, should work"
    (mt/with-temp [:model/Card {:keys [id]}]
      (is (= []
             (get-revisions :card id))))))

;; case with single creation revision
(deftest single-revision-test
  (testing "Loading a single revision works"
    (mt/with-temp [:model/Card {:keys [id] :as card}]
      (create-card-revision! (:id card) true :rasta)
      (is (=? [{:is_reversion         false
                :is_creation          true
                :message              nil
                :user                 @rasta-revision-info
                :metabase_version     config/mb-version-string
                :diff                 nil
                :has_multiple_changes false
                :description          "created this."}]
              (get-revisions :card id))))))

(deftest get-revision-for-entity-with-revision-exceeds-max-revision-test
  (mt/with-temp [:model/Card {:keys [id] :as card} {:name "A card"}]
    (create-card-revision! (:id card) true :rasta)
    (doseq [i (range (inc revision/max-revisions))]
      (t2/update! :model/Card :id (:id card) {:name (format "New name %d" i)})
      (create-card-revision! (:id card) false :rasta))
    (revision/settle-revisions! [["Card" id]])
    (is (= ["renamed this Card from \"New name 14\" to \"New name 15\"."
            "renamed this Card from \"New name 13\" to \"New name 14\"."
            "renamed this Card from \"New name 12\" to \"New name 13\"."
            "renamed this Card from \"New name 11\" to \"New name 12\"."
            "renamed this Card from \"New name 10\" to \"New name 11\"."
            "renamed this Card from \"New name 9\" to \"New name 10\"."
            "renamed this Card from \"New name 8\" to \"New name 9\"."
            "renamed this Card from \"New name 7\" to \"New name 8\"."
            "renamed this Card from \"New name 6\" to \"New name 7\"."
            "renamed this Card from \"New name 5\" to \"New name 6\"."
            "renamed this Card from \"New name 4\" to \"New name 5\"."
            "renamed this Card from \"New name 3\" to \"New name 4\"."
            "renamed this Card from \"New name 2\" to \"New name 3\"."
            "renamed this Card from \"New name 1\" to \"New name 2\"."
            "modified this."]
           (map :description (get-revisions :card id))))))

;; case with multiple revisions, including reversion
(deftest multiple-revisions-with-reversion-test
  (testing "Creating multiple revisions, with a reversion, works"
    (mt/with-temp [:model/Card {:keys [id name], :as card}]
      (create-card-revision! (:id card) true :rasta)
      (t2/update! :model/Card {:name "something else"})
      (create-card-revision! (:id card) false :rasta)
      (t2/insert! :model/Revision
                  :model        "Card"
                  :model_id     id
                  :user_id      (mt/user->id :rasta)
                  :object       (revision/snapshot :model/Card card)
                  :message      "because i wanted to"
                  :is_creation  false
                  :is_reversion true)
      (is (=? [{:is_reversion         true
                :is_creation          false
                :message              "because i wanted to"
                :user                 @rasta-revision-info
                :metabase_version     config/mb-version-string
                :diff                 {:before {:name "something else"}
                                       :after  {:name name}}
                :description          "reverted to an earlier version."
                :has_multiple_changes false}
               {:is_reversion         false
                :is_creation          false
                :message              nil
                :user                 @rasta-revision-info
                :metabase_version     config/mb-version-string
                :diff                 {:before {:name name}
                                       :after  {:name "something else"}}
                :description          (format "renamed this Card from \"%s\" to \"something else\"." name)
                :has_multiple_changes false}
               {:is_reversion         false
                :is_creation          true
                :message              nil
                :metabase_version     config/mb-version-string
                :user                 @rasta-revision-info
                :diff                 nil
                :description          "created this."
                :has_multiple_changes false}]
              (get-revisions :card id))))))

(deftest transform-revert-publishes-update-event-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform {transform-id :id} {:name "Before"}]
        (create-transform-revision! transform-id true :crowberto)
        (t2/update! :model/Transform :id transform-id {:name "After"})
        (create-transform-revision! transform-id false :crowberto)
        (let [revision-id (t2/select-one-pk :model/Revision :model "Transform" :model_id transform-id
                                            {:order-by [[:id :asc]]})
              topics      (atom [])]
          (with-redefs [events/publish-event! (fn [topic event] (swap! topics into (for [change (:changes event [event])] [topic (get-in change [:object :id])])))]
            (mt/user-http-request :crowberto :post 200 "revision/revert"
                                  {:entity "transform" :id transform-id :revision_id revision-id}))
          (is (= "Before" (t2/select-one-fn :name :model/Transform :id transform-id)))
          (is (some #{[:event/transform-update transform-id]} @topics)))))))

(deftest transform-revisions-with-hydrated-owner-in-object-test
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Transform {transform-id :id} {:name "Snapshot"}]
        (revisions.tu/push-revision!
         {:object       (t2/hydrate (t2/select-one :model/Transform :id transform-id) :owner)
          :entity       :model/Transform
          :id           transform-id
          :user-id      (mt/user->id :crowberto)
          :is-creation? true})
        (is (seq (mt/user-http-request :crowberto :get 200 "revision" :entity "transform" :id transform-id)))))))

(deftest transform-revisions-guard-prior-source-per-entitlement-test
  (testing "a Transform's revision history is authorized per snapshot: a prior :source is served only to callers
            entitled to the database it read from"
    (mt/with-premium-features #{:advanced-permissions :transforms-basic :hosting}
      (mt/with-temp [:model/Database {x-db-id :id} {}
                     :model/Database {y-db-id :id} {}
                     :model/Transform {transform-id :id}
                     {:name   "Repointed Transform"
                      :source {:type  :query
                               :query (lib/native-query (lib-be/application-database-metadata-provider x-db-id)
                                                        "SELECT 2 --comment")}}]
        (create-transform-revision! transform-id true :crowberto)
        (t2/update! :model/Transform :id transform-id
                    {:source {:type  :query
                              :query (lib/native-query (lib-be/application-database-metadata-provider y-db-id)
                                                       "SELECT 1")}})
        (create-transform-revision! transform-id false :crowberto)
        (letfn [(contains-x? [revisions]
                  (letfn [(x-source? [m]
                            (or (= x-db-id (:source_database_id m))
                                (= x-db-id (get-in m [:source :query :database]))))]
                    (or (str/includes? (json/encode revisions) "--comment")
                        (some (fn [{:keys [diff]}] (some x-source? [(:before diff) (:after diff)]))
                              revisions))))]
          (doseq [[label list-fn]
                  [["GET /api/revision"
                    #(mt/user-http-request %1 :get %2 "revision" :entity "transform" :id transform-id)]
                   ["GET /api/revision/transform/:id"
                    #(mt/user-http-request %1 :get %2 (format "revision/transform/%d" transform-id))]]]
            (testing label
              (testing "an admin, entitled to every source, sees the full history including the prior source"
                (let [revisions (list-fn :crowberto 200)]
                  (is (contains-x? revisions))
                  (is (some #(= "changed the source." (:description %)) revisions))))
              (mt/when-ee-evailable
               (mt/with-data-analyst-role! (mt/user->id :rasta)
                 (mt/with-restored-data-perms!
                   ;; rasta holds the transforms entitlement on the current source database but none on the prior one
                   (data-perms/set-database-permission! (perms-group/all-users) y-db-id :perms/view-data :unrestricted)
                   (data-perms/set-database-permission! (perms-group/all-users) y-db-id :perms/create-queries :query-builder-and-native)
                   (data-perms/set-database-permission! (perms-group/all-users) y-db-id :perms/transforms :yes)
                   (data-perms/set-database-permission! (perms-group/all-users) x-db-id :perms/create-queries :no)
                   (testing "an analyst entitled only to the current source can still read the transform"
                     (let [revisions (list-fn :rasta 200)]
                       (is (seq revisions))
                       (testing "but the prior source read from a database they cannot query is withheld"
                         (is (not (contains-x? revisions))))))
                   (testing "GET /api/revision/transform/:id/:revision-id withholds the prior source, as the history does"
                     (let [[current prior] (t2/select-pks-vec :model/Revision :model "Transform" :model_id transform-id
                                                              {:order-by [[:id :desc]]})]
                       (mt/user-http-request :rasta :get 403 (format "revision/transform/%d/%d" transform-id prior))
                       (is (=? {:revision {:id current}}
                               (mt/user-http-request :rasta :get 200
                                                     (format "revision/transform/%d/%d" transform-id current))))))
                   (testing "an analyst entitled to neither source cannot read the revision history at all"
                     (data-perms/set-database-permission! (perms-group/all-users) y-db-id :perms/create-queries :no)
                     (list-fn :rasta 403))))))))))))

;;; # GET /revision/:entity/:id/:revision-id

(defn- latest-revision-id
  "The id of the newest Revision of the `model-name` row `id`."
  [model-name id]
  (t2/select-one-pk :model/Revision :model model-name :model_id id {:order-by [[:id :desc]]}))

(defn- revision-vs-current
  "`GET /api/revision/:entity/:id/:revision-id` as `user`, expecting `status`."
  [user status entity id revision-id]
  (mt/user-http-request user :get status (format "revision/%s/%d/%d" (name entity) id revision-id)))

(deftest revision-vs-current-card-test
  (testing "a Revision of a Card comes back with the snapshot it recorded, the Card now, and the diff between them"
    (mt/with-temp [:model/Card {card-id :id} {:name "Before"}]
      (create-card-revision! card-id true :rasta)
      (let [tested (latest-revision-id "Card" card-id)]
        (t2/update! :model/Card :id card-id {:name "After"})
        (create-card-revision! card-id false :crowberto)
        (is (=? {:revision {:id tested :timestamp some? :user @rasta-revision-info :object {:name "Before"}}
                 :current  {:name "After"}
                 :diff     {:before {:name "Before"} :after {:name "After"}}}
                (revision-vs-current :rasta 200 :card card-id tested)))
        (testing "the newest Revision is the Card now"
          (is (=? {:current {:name "After"} :diff {:before nil :after nil}}
                  (revision-vs-current :rasta 200 :card card-id (latest-revision-id "Card" card-id)))))))))

(deftest revision-vs-current-leaves-out-what-the-snapshot-schema-does-not-list-test
  (testing "a Revision stored with columns that its snapshot schema does not list comes back without them"
    (mt/with-temp [:model/Card {card-id :id} {:name "Before"}]
      (let [legacy-columns {:public_uuid       "f4d2f1ac-0000-4000-8000-000000000000"
                            :made_public_by_id (mt/user->id :crowberto)
                            :enable_embedding  true
                            :embedding_params  {:id "enabled"}}
            rev-id         (:id (t2/insert-returning-instance! :model/Revision
                                                               {:model       "Card"
                                                                :model_id    card-id
                                                                :user_id     (mt/user->id :crowberto)
                                                                :object      (merge (revision/snapshot :model/Card (t2/select-one :model/Card :id card-id))
                                                                                    legacy-columns)
                                                                :is_creation true}))
            {:keys [revision]} (revision-vs-current :rasta 200 :card card-id rev-id)]
        (is (= "Before" (get-in revision [:object :name])))
        (is (not-any? (set (keys (:object revision))) (keys legacy-columns)))))))

(deftest revision-vs-current-snapshot-that-no-longer-decodes-test
  (testing "a Revision whose snapshot no longer decodes comes back as stored, with only the keys of its schema"
    (mt/with-temp [:model/Card {card-id :id} {:name "Current"}]
      (let [rev-id (:id (t2/insert-returning-instance! :model/Revision
                                                       {:model       "Card"
                                                        :model_id    card-id
                                                        :user_id     (mt/user->id :crowberto)
                                                        :object      (assoc (revision/snapshot :model/Card (t2/select-one :model/Card :id card-id))
                                                                            :name        {:not "a name"}
                                                                            :public_uuid "f4d2f1ac-0000-4000-8000-000000000000")
                                                        :is_creation true}))
            {:keys [revision diff]} (revision-vs-current :rasta 200 :card card-id rev-id)]
        (is (= {:not "a name"} (get-in revision [:object :name])))
        (is (not (contains? (:object revision) :public_uuid)))
        (is (=? {:before {:name {:not "a name"}} :after {:name "Current"}} diff))))))

(deftest revision-vs-current-dashboard-test
  (testing "the newest Revision of a Dashboard with a mapped dashcard diffs as nothing against the Dashboard"
    (mt/with-temp [:model/Card          {card-id :id} {:dataset_query (lib/query (mt/metadata-provider)
                                                                                 (lib.metadata/table (mt/metadata-provider)
                                                                                                     (mt/id :venues)))}
                   :model/Dashboard     {dash-id :id} {:parameters [{:id "p1" :name "Price" :slug "price" :type :category}]}
                   :model/DashboardCard _             {:dashboard_id           dash-id
                                                       :card_id                card-id
                                                       :parameter_mappings     [{:parameter_id "p1"
                                                                                 :card_id      card-id
                                                                                 :target       [:dimension [:field (mt/id :venues :price) nil]]}]
                                                       :visualization_settings {:column_settings {"[\"name\",\"PRICE\"]" {:column_title "Cost"}}}}]
      (create-dashboard-revision! dash-id true :rasta)
      (is (=? {:revision {:object {:cards [{:parameter_mappings [{:parameter_id "p1"}]}]}}
               :diff     {:before nil :after nil}}
              (revision-vs-current :rasta 200 :dashboard dash-id (latest-revision-id "Dashboard" dash-id)))))))

(deftest revision-vs-current-segment-test
  (testing "a Segment's diff lists each changed column with its value before and after"
    (mt/with-temp [:model/Segment {segment-id :id} {:name       "Before"
                                                    :table_id   (mt/id :venues)
                                                    :definition (venues-segment-definition)}]
      (let [push! #(revisions.tu/push-revision! {:object       (t2/select-one :model/Segment :id segment-id)
                                                 :entity       :model/Segment
                                                 :id           segment-id
                                                 :user-id      (mt/user->id :crowberto)
                                                 :is-creation? %})]
        (push! true)
        (let [tested (latest-revision-id "Segment" segment-id)]
          (t2/update! :model/Segment :id segment-id {:name "After"})
          (push! false)
          (is (=? {:revision {:id tested :object {:name "Before"}}
                   :current  {:name "After"}
                   :diff     {:name {:before "Before" :after "After"}}}
                  (revision-vs-current :crowberto 200 :segment segment-id tested)))
          (testing "and no column that did not change"
            (is (= #{:name} (set (keys (:diff (revision-vs-current :crowberto 200 :segment segment-id tested))))))))
        (testing "the newest Revision diffs as nothing"
          (is (= {} (:diff (revision-vs-current :crowberto 200 :segment segment-id
                                                (latest-revision-id "Segment" segment-id))))))))))

(deftest revision-vs-current-transform-test
  (testing "a Revision of a Transform comes back with the source it recorded, the source now, and the diff"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-premium-features #{:transforms-basic}
        (let [source (fn [sql] {:type :query :query (lib/native-query (mt/metadata-provider) sql)})]
          (mt/with-temp [:model/Transform {transform-id :id} {:name "Sourced" :source (source "SELECT 1")}]
            (create-transform-revision! transform-id true :crowberto)
            (let [tested (latest-revision-id "Transform" transform-id)]
              (t2/update! :model/Transform :id transform-id {:source (source "SELECT 2")})
              (create-transform-revision! transform-id false :crowberto)
              (is (=? {:revision {:id tested :object {:source {:query {:stages [{:native "SELECT 1"}]}}}}
                       :current  {:source {:query {:stages [{:native "SELECT 2"}]}}}
                       :diff     {:before {:source {:query {:stages [{:native "SELECT 1"}]}}}
                                  :after  {:source {:query {:stages [{:native "SELECT 2"}]}}}}}
                      (revision-vs-current :crowberto 200 :transform transform-id tested))))))))))

(deftest revision-vs-current-pruned-revision-test
  (testing "a Revision that was pruned is not found"
    (mt/with-temp [:model/Card {card-id :id} {:name "A card"}]
      (create-card-revision! card-id true :rasta)
      (let [oldest (latest-revision-id "Card" card-id)]
        (doseq [i (range revision/max-revisions)]
          (t2/update! :model/Card :id card-id {:name (format "New name %d" i)})
          (create-card-revision! card-id false :rasta))
        (revision/settle-revisions! [["Card" card-id]])
        (testing "premise: the oldest Revision was pruned"
          (is (not (t2/exists? :model/Revision :id oldest))))
        (is (= "Not found." (revision-vs-current :rasta 404 :card card-id oldest)))
        (testing "while a kept Revision is found"
          (is (=? {:current {:name "New name 14"}}
                  (revision-vs-current :rasta 200 :card card-id (latest-revision-id "Card" card-id)))))))))

(deftest revision-vs-current-revision-of-another-entity-test
  (testing "a Revision of another entity is not found"
    (mt/with-temp [:model/Card      {card-id :id}  {}
                   :model/Card      {other-id :id} {}
                   :model/Dashboard {dash-id :id}  {}]
      (create-card-revision! card-id true :rasta)
      (create-card-revision! other-id true :rasta)
      (create-dashboard-revision! dash-id true :rasta)
      (let [own (latest-revision-id "Card" card-id)]
        (testing "of another Card"
          (is (= "Not found." (revision-vs-current :rasta 404 :card card-id (latest-revision-id "Card" other-id)))))
        (testing "of a Dashboard"
          (is (= "Not found." (revision-vs-current :rasta 404 :card card-id (latest-revision-id "Dashboard" dash-id)))))
        (testing "of the Card, asked for as a Revision of the Dashboard"
          (is (= "Not found." (revision-vs-current :rasta 404 :dashboard dash-id own))))
        (testing "while the Card's own is found"
          (is (=? {:revision {:id own}} (revision-vs-current :rasta 200 :card card-id own))))))))

(deftest revision-vs-current-refuses-an-invalid-request-test
  (testing "a revision id that is not a positive integer, or an entity that has no Revisions, matches no endpoint"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (create-card-revision! card-id true :rasta)
      (let [revision-id (latest-revision-id "Card" card-id)]
        (is (= "API endpoint does not exist."
               (mt/user-http-request :rasta :get 404 (format "revision/card/%d/abc" card-id))))
        (is (= "API endpoint does not exist."
               (mt/user-http-request :rasta :get 404 (format "revision/card/%d/0" card-id))))
        (is (= "API endpoint does not exist."
               (mt/user-http-request :rasta :get 404 (format "revision/table/%d/%d" card-id revision-id))))
        (testing "while a valid request is served"
          (is (=? {:revision {:id revision-id}} (revision-vs-current :rasta 200 :card card-id revision-id))))))))

(deftest revision-vs-current-needs-read-permission-test
  (testing "a caller who may not read the Card may not read its Revisions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id} {}
                     :model/Card       {card-id :id} {:collection_id coll-id}]
        (create-card-revision! card-id true :crowberto)
        (let [revision-id (latest-revision-id "Card" card-id)]
          (is (= "You don't have permissions to do that." (revision-vs-current :rasta 403 :card card-id revision-id)))
          (testing "while an admin may"
            (is (=? {:revision {:id revision-id}} (revision-vs-current :crowberto 200 :card card-id revision-id)))))))))

;;; # POST /revision/revert

(defn- strip-ids
  [objects]
  (mapv #(dissoc % :id) objects))

(def ^:private default-revision-card
  {:size_x                 4
   :size_y                 4
   :row                    0
   :col                    0
   :card_id                nil
   :series                 []
   :dashboard_tab_id       nil
   :action_id              nil
   :parameter_mappings     []
   :visualization_settings {}})

(deftest revert-test
  (testing "Reverting through API works"
    (mt/with-temp [:model/Dashboard {:keys [id] :as dash}   {}
                   :model/Card      {card-id :id, :as card} {}]
      (is (=? {:id id}
              (create-dashboard-revision! (:id dash) true :rasta)))
      (let [dashcard (first (t2/insert-returning-instances! :model/DashboardCard
                                                            :dashboard_id id
                                                            :card_id (:id card)
                                                            :size_x 4
                                                            :size_y 4
                                                            :row    0
                                                            :col    0))]
        (is (=? {:id id}
                (create-dashboard-revision! (:id dash) false :rasta)))
        (is (pos? (t2/delete! (t2/table-name :model/DashboardCard) :id (:id dashcard)))))
      (is (=? {:id id}
              (create-dashboard-revision! (:id dash) false :rasta)))
      (testing "Revert to the previous revision, allowed because rasta has permissions on parent collection"
        (let [[_ {previous-revision-id :id}] (revision/revisions :model/Dashboard id)]
          (is (=? {:id          int?
                   :description "reverted to an earlier version."}
                  (mt/user-http-request :rasta :post 200 "revision/revert" {:entity      :dashboard
                                                                            :id          id
                                                                            :revision_id previous-revision-id})))))
      (is (=? [{:is_reversion         true
                :is_creation          false
                :message              nil
                :user                 @rasta-revision-info
                :metabase_version     config/mb-version-string
                :diff                 {:before {:cards nil}
                                       :after  {:cards [(merge default-revision-card {:card_id card-id :dashboard_id id})]}}
                :has_multiple_changes false
                :description          "reverted to an earlier version."}
               {:is_reversion         false
                :is_creation          false
                :message              nil
                :user                 @rasta-revision-info
                :metabase_version     config/mb-version-string
                :diff                 {:before {:cards [(merge default-revision-card {:card_id card-id :dashboard_id id})]}
                                       :after  {:cards nil}}
                :has_multiple_changes false
                :description          "removed a card."}
               {:is_reversion         false
                :is_creation          false
                :message              nil
                :user                 @rasta-revision-info
                :diff                 {:before {:cards nil}
                                       :after  {:cards [(merge default-revision-card {:card_id card-id :dashboard_id id})]}}
                :has_multiple_changes false
                :description          "added a card."}
               {:is_reversion         false
                :is_creation          true
                :message              nil
                :user                 @rasta-revision-info
                :metabase_version     config/mb-version-string
                :diff                 nil
                :has_multiple_changes false
                :description          "created this."}]
              (->> (get-revisions :dashboard id)
                   (mapv (fn [rev]
                           (if-not (:diff rev)
                             rev
                             (if (get-in rev [:diff :before :cards])
                               (update-in rev [:diff :before :cards] strip-ids)
                               (update-in rev [:diff :after :cards] strip-ids)))))))))))

(deftest permission-check-on-revert-test
  (testing "Are permissions enforced by the revert action in the revision api?"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {:name "Personal collection"}
                     :model/Dashboard  dashboard {:collection_id (u/the-id collection) :name "Personal dashboard"}]
        (create-dashboard-revision! (:id dashboard) true :crowberto)
        ;; update so that the revision is accepted
        (t2/update! :model/Dashboard :id (:id dashboard) {:name "Personal dashboard edited"})
        (create-dashboard-revision! (:id dashboard) false :crowberto)
        (let [dashboard-id          (u/the-id dashboard)
              [_ {prev-rev-id :id}] (revision/revisions :model/Dashboard dashboard-id)
              update-req            {:entity :dashboard, :id dashboard-id, :revision_id prev-rev-id}]
          ;; rasta should not have permissions to update the dashboard (i.e. revert), because they are not admin and do
          ;; not have any particular permission on the collection where it lives (because of the
          ;; with-non-admin-groups-no-root-collection-perms wrapper)
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post "revision/revert" update-req))))))))

(deftest revert-card-to-revision-with-sensitive-field-test
  (testing "a non-admin can revert a card to a revision that references a :sensitive column (SEC-829)"
    (mt/with-temp [:model/Card {card-id :id} {:creator_id    (mt/user->id :crowberto)
                                              :dataset_query (mt/mbql-query users {:fields [$id $password]})}]
      (create-card-revision! card-id true :crowberto)
      (t2/update! :model/Card :id card-id {:dataset_query (mt/mbql-query users {:fields [$id]})})
      (create-card-revision! card-id false :crowberto)
      (let [[_ {earlier-revision-id :id}] (revision/revisions :model/Card card-id)]
        (mt/user-http-request :rasta :post 200 "revision/revert"
                              {:entity :card, :id card-id, :revision_id earlier-revision-id})
        (is (= 2 (-> (t2/select-one :model/Card :id card-id) :dataset_query lib/fields count)))))))

(deftest revert-native-model-restores-edited-metadata-test
  (testing "editing the column metadata of a native model records a revision that a revert restores"
    (let [column   (fn [display-name]
                     {:name "TOTAL" :display_name display-name :base_type "type/Float" :effective_type "type/Float"
                      :field_ref ["field" "TOTAL" {:base-type "type/Float"}]})
          query    (lib/native-query (mt/metadata-provider) "SELECT TOTAL FROM ORDERS LIMIT 5")
          {card-id :id} (mt/user-http-request :crowberto :post 200 "card"
                                              {:name                   "Native Model"
                                               :type                   "model"
                                               :dataset_query          query
                                               :display                "table"
                                               :visualization_settings {}
                                               :result_metadata        [(column "TOTAL")]})
          display  #(-> (t2/select-one :model/Card :id card-id) :result_metadata first :display_name)]
      (try
        (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:result_metadata [(column "Pre-tax")]})
        (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:result_metadata [(column "Tax")]})
        (is (= "Tax" (display)))
        (let [revisions (mt/user-http-request :crowberto :get 200 "revision" :entity "card" :id card-id)
              pre-tax   (some #(when (= "Pre-tax" (-> % :diff :after :result_metadata first :display_name)) %) revisions)]
          (is (= 3 (count revisions)))
          (is (some? pre-tax))
          (mt/user-http-request :crowberto :post 200 "revision/revert"
                                {:entity :card, :id card-id, :revision_id (:id pre-tax)})
          (is (= "Pre-tax" (display))))
        (finally
          (t2/delete! :model/Card :id card-id))))))

(deftest revert-native-model-after-query-runs-test
  (testing "the metadata that a query run stores in a native model is no revision, so a revert targets the edit"
    (let [query         (lib/native-query (mt/metadata-provider) "SELECT * FROM ORDERS LIMIT 5")
          {card-id :id} (mt/user-http-request :crowberto :post 200 "card"
                                              {:name                   "Native Model"
                                               :dataset_query          query
                                               :display                "table"
                                               :visualization_settings {}})
          get-card      #(mt/user-http-request :crowberto :get 200 (str "card/" card-id))
          run!          #(mt/user-http-request :crowberto :post 202 (str "card/" card-id "/query"))
          edit!         (fn [column-name f]
                          (let [card (get-card)]
                            (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                                  (assoc card :result_metadata
                                                         (mapv #(cond-> % (= column-name (:name %)) f)
                                                               (:result_metadata card))))
                            (run!)))
          revisions     #(mt/user-http-request :crowberto :get 200 "revision" :entity "card" :id card-id)
          display-names #(into {} (map (juxt :name :display_name)) (:result_metadata (get-card)))]
      (try
        (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:type "model"})
        (run!)
        (edit! "SUBTOTAL" #(assoc % :id (mt/id :orders :subtotal) :display_name "Pre-tax" :semantic_type "type/Currency"
                                  :table_id (mt/id :orders)
                                  :field_ref [:field (mt/id :orders :subtotal) nil]))
        (edit! "TAX" #(assoc % :id (mt/id :orders :tax) :display_name "Tax" :semantic_type "type/Currency"
                             :table_id (mt/id :orders)
                             :field_ref [:field (mt/id :orders :tax) nil]))
        (let [before (count (revisions))
              target (second (revisions))]
          (run!)
          (is (= before (count (revisions))))
          (mt/user-http-request :crowberto :post 200 "revision/revert"
                                {:entity :card, :id card-id, :revision_id (:id target)})
          (is (= "model" (:type (get-card))))
          (is (= ["Pre-tax" "TAX"] (map (display-names) ["SUBTOTAL" "TAX"])))
          (is (=? {:status "completed"}
                  (mt/user-http-request :crowberto :post 202 (str "card/" card-id "/query")))))
        (finally
          (t2/delete! :model/Card :id card-id))))))

(deftest revert-card-to-revision-stored-with-public-link-and-embedding-columns-test
  (testing "a non-admin who writes a card reverts it to a revision whose object carries unchanged public-link and embedding columns"
    (mt/with-temp [:model/Card {card-id :id} {:name "Before", :dataset_query (mt/mbql-query venues)}]
      (let [object (-> (t2/select-one :model/Card :id card-id)
                       (select-keys [:name :description :display :dataset_query :visualization_settings
                                     :collection_id :archived :type :parameters :parameter_mappings])
                       (assoc :public_uuid nil :made_public_by_id nil
                              :enable_embedding false :embedding_params nil))
            rev-id (:id (t2/insert-returning-instance! :model/Revision
                                                       {:model       "Card"
                                                        :model_id    card-id
                                                        :user_id     (mt/user->id :crowberto)
                                                        :object      object
                                                        :is_creation true}))]
        (t2/update! :model/Card :id card-id {:name "After"})
        (create-card-revision! card-id false :crowberto)
        (mt/user-http-request :rasta :post 200 "revision/revert"
                              {:entity :card, :id card-id, :revision_id rev-id})
        (is (= "Before" (t2/select-one-fn :name :model/Card :id card-id)))))))

(deftest revert-card-to-revision-with-empty-query-test
  (testing "reverting a Card to a Revision whose snapshot has an empty query saves the Card with it"
    (mt/with-temp [:model/Card {card-id :id} {:name "Before", :dataset_query (mt/mbql-query venues)}]
      (let [object (-> (t2/select-one :model/Card :id card-id)
                       (select-keys [:name :description :display :dataset_query :visualization_settings
                                     :collection_id :archived :type :parameters :parameter_mappings])
                       (assoc :dataset_query {}))
            rev-id (:id (t2/insert-returning-instance! :model/Revision
                                                       {:model       "Card"
                                                        :model_id    card-id
                                                        :user_id     (mt/user->id :crowberto)
                                                        :object      object
                                                        :is_creation true}))]
        (t2/update! :model/Card :id card-id {:name "After"})
        (create-card-revision! card-id false :crowberto)
        (mt/user-http-request :crowberto :post 200 "revision/revert"
                              {:entity :card, :id card-id, :revision_id rev-id})
        (is (= {} (t2/select-one-fn :dataset_query :model/Card :id card-id)))))))

(deftest dashboard-revision-description-test
  (testing "revision description for dashboard are generated correctly"
    (mt/with-temp
      [:model/Collection {coll-id :id}      {:name "New Collection"}
       :model/Card       {card-id-1 :id}    {:name "Card 1"}
       :model/Card       {card-id-2 :id}    {:name "Card 2"}
       :model/Dashboard  {dashboard-id :id} {:name "A dashboard"}]
      ;; 0. create the dashboard
      (create-dashboard-revision! dashboard-id true :crowberto)
      ;; 1. rename
      (t2/update! :model/Dashboard :id dashboard-id {:name "New name"})
      (create-dashboard-revision! dashboard-id false :crowberto)
      ;; 2. add description
      (t2/update! :model/Dashboard :id dashboard-id {:description "A beautiful dashboard"})
      (create-dashboard-revision! dashboard-id false :crowberto)
      ;; 3. add 2 cards
      (let [dashcard-ids (t2/insert-returning-pks! :model/DashboardCard [{:dashboard_id dashboard-id
                                                                          :card_id      card-id-1
                                                                          :size_x       4
                                                                          :size_y       4
                                                                          :col          1
                                                                          :row          1}
                                                                         {:dashboard_id dashboard-id
                                                                          :card_id      card-id-2
                                                                          :size_x       4
                                                                          :size_y       4
                                                                          :col          1
                                                                          :row          1}])]
        (create-dashboard-revision! dashboard-id false :crowberto)
        ;; 4. remove 1 card
        (t2/delete! :model/DashboardCard :id (first dashcard-ids))
        (create-dashboard-revision! dashboard-id false :crowberto)
        ;; 5. arrange cards
        (t2/update! :model/DashboardCard :id (second dashcard-ids) {:col 2
                                                                    :row 2})
        (create-dashboard-revision! dashboard-id false :crowberto))
      ;; 6. Move to a new collection
      (t2/update! :model/Dashboard :id dashboard-id {:collection_id coll-id})
      (create-dashboard-revision! dashboard-id false :crowberto)
      ;; 7. revert to an earlier revision
      (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Dashboard" :model_id dashboard-id {:order-by [[:id :asc]]})]
        (revision/revert! {:entity :model/Dashboard :id dashboard-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
      (is (= [{:description          "reverted to an earlier version."
               :has_multiple_changes false}
              {:description          "moved this Dashboard to New Collection.",
               :has_multiple_changes false}
              {:description          "rearranged the cards."
               :has_multiple_changes false}
              {:description          "removed a card."
               :has_multiple_changes false}
              {:description          "added 2 cards."
               :has_multiple_changes false}
              {:description          "added a description."
               :has_multiple_changes false}
              {:description          "renamed this Dashboard from \"A dashboard\" to \"New name\"."
               :has_multiple_changes false}
              {:description          "created this."
               :has_multiple_changes false}]
             (map #(select-keys % [:description :has_multiple_changes])
                  (mt/user-http-request :crowberto :get 200 "revision" :entity "dashboard" :id dashboard-id)))))))

(deftest dashboard-width-revision-diff-test
  (testing "The Dashboard's revision history correctly reports dashboard width changes (#38910)"
    (mt/with-temp
      [:model/Dashboard  {dashboard-id :id :as dash} {:name "A dashboard"}
       :model/Revision   _ {:model    "Dashboard"
                            :model_id dashboard-id
                            :user_id  (mt/user->id :crowberto)
                            :object   (assoc dash :width nil)}
       :model/Revision   _ {:model    "Dashboard"
                            :model_id dashboard-id
                            :user_id  (mt/user->id :crowberto)
                            :object   (assoc dash :width "full")}
       :model/Revision   _ {:model    "Dashboard"
                            :model_id dashboard-id
                            :user_id  (mt/user->id :crowberto)
                            :object   (assoc dash :width "fixed")}]
      (is (= ["changed the width setting from full to fixed."
              "changed the width setting."
              "modified this."]
             (map :description
                  (mt/user-http-request :crowberto :get 200 "revision" :entity "dashboard" :id dashboard-id)))))))

(deftest card-revision-description-test
  (testing "revision description for card are generated correctly"
    (mt/with-temp
      [:model/Collection {coll-id :id} {:name "New Collection"}
       :model/Card       {card-id :id} (mt/card-with-metadata
                                        {:name                   "A card"
                                         :display                "table"
                                         :dataset_query          (mt/mbql-query venues)
                                         :visualization_settings {}})]
      ;; 0. create the card
      (create-card-revision! card-id true :crowberto)
      ;; 1. rename
      (t2/update! :model/Card :id card-id {:name "New name"})
      (create-card-revision! card-id false :crowberto)
      ;; 2. turn to a model
      (t2/update! :model/Card :id card-id {:type :model})
      (create-card-revision! card-id false :crowberto)
      ;; 3. edit query and metadata
      (t2/update! :model/Card :id card-id
                  (-> {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                      mt/card-with-metadata
                      (select-keys [:dataset_query :result_metadata])
                      (assoc :display "scalar")))
      (create-card-revision! card-id false :crowberto)
      ;; 4. add description
      (t2/update! :model/Card :id card-id {:description "meaningful number"})
      (create-card-revision! card-id false :crowberto)
      ;; 5. change collection
      (t2/update! :model/Card :id card-id {:collection_id coll-id})
      (create-card-revision! card-id false :crowberto)
      ;; 6. revert to an earlier revision
      (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
        (revision/revert! {:entity :model/Card :id card-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
      (is (= [{:description          "reverted to an earlier version.",
               :has_multiple_changes false}
              {:description          "moved this Card to New Collection.",
               :has_multiple_changes false}
              {:description          "added a description."
               :has_multiple_changes false}
              {:description          "changed the display from table to scalar, modified the query and edited the metadata."
               :has_multiple_changes true}
              {:description          "turned this to a model and edited the metadata."
               :has_multiple_changes true}
              {:description          "renamed this Card from \"A card\" to \"New name\"."
               :has_multiple_changes false}
              {:description          "created this."
               :has_multiple_changes false}]
             (map #(select-keys % [:description :has_multiple_changes])
                  (mt/user-http-request :crowberto :get 200 "revision" :entity "card" :id card-id)))))))

(deftest card-metric-revision-description-test
  (testing "revision description for card are generated correctly"
    (mt/with-temp
      [:model/Collection {coll-id :id} {:name "New Collection"}
       :model/Card       {card-id :id} {:name                   "A metric"
                                        :display                "table"
                                        :dataset_query          (mt/mbql-query venues)
                                        :type :metric
                                        :visualization_settings {}}]
      ;; 0. create the card
      (create-card-revision! card-id true :crowberto)
      ;; 1. rename
      (t2/update! :model/Card :id card-id {:name "New name"})
      (create-card-revision! card-id false :crowberto)
      ;; 2. edit query and metadata
      (t2/update! :model/Card :id card-id {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})
                                           :display       "scalar"})
      (create-card-revision! card-id false :crowberto)
      ;; 3. add description
      (t2/update! :model/Card :id card-id {:description "meaningful number"})
      (create-card-revision! card-id false :crowberto)
      ;; 4. change collection
      (t2/update! :model/Card :id card-id {:collection_id coll-id})
      (create-card-revision! card-id false :crowberto)
      ;; 5. revert to an earlier revision
      (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
        (revision/revert! {:entity :model/Card :id card-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
      (is (= [{:description          "reverted to an earlier version.",
               :has_multiple_changes false}
              {:description          "moved this Card to New Collection.",
               :has_multiple_changes false}
              {:description          "added a description."
               :has_multiple_changes false}
              {:description          "changed the display from table to scalar and modified the query."
               :has_multiple_changes true}
              {:description          "renamed this Card from \"A metric\" to \"New name\"."
               :has_multiple_changes false}
              {:description          "created this."
               :has_multiple_changes false}]
             (map #(select-keys % [:description :has_multiple_changes])
                  (mt/user-http-request :crowberto :get 200 "revision" :entity "card" :id card-id)))))))

(deftest revision-descriptions-are-i18ned-test
  (mt/with-mock-i18n-bundles! {"fr" {:messages {"created this" "créé ceci"
                                                "added a description" "ajouté une description"
                                                "renamed {0} from \"{1}\" to \"{2}\"" "renommé {0} de {1} à {2}"
                                                "this {0}" "ce {0}"
                                                "edited this." "édité ceci."
                                                "and" "et"
                                                "Card" "Carte"
                                                "reverted to an earlier version" "est revenu à une version antérieure"}}}
    (mt/with-temporary-setting-values [site-locale "fr"]
      (testing "revisions description are translated"
        (mt/with-temp
          [:model/Card       {card-id :id} {:name                   "A card"
                                            :display                "table"
                                            :dataset_query          (mt/mbql-query venues)
                                            :visualization_settings {}}]
          ;; 0. create the card
          (create-card-revision! card-id true :crowberto)
          ;; 1. rename
          (t2/update! :model/Card :id card-id {:description "meaningful number"
                                               :name        "New name"})
          (create-card-revision! card-id false :crowberto)
          ;; 2. revert to an earlier revision
          (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
            (revision/revert! {:entity :model/Card :id card-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
          (is (= [{:description          "est revenu à une version antérieure."
                   :has_multiple_changes false}
                  {:description          "renommé ce Carte de A card à New name et ajouté une description."
                   :has_multiple_changes true}
                  {:description          "créé ceci."
                   :has_multiple_changes false}]
                 (map #(select-keys % [:description :has_multiple_changes])
                      (mt/user-http-request :crowberto :get 200 "revision" :entity "card" :id card-id))))
          (t2/delete! :model/Card :id card-id))))))

(deftest revert-does-not-create-new-revision
  (testing "revert a dashboard that previously added cards should not recreate duplicate revisions(#30869)"
    (mt/with-temp
      [:model/Dashboard  {dashboard-id :id} {:name "A dashboard"}]
      ;; 0. create the dashboard
      (create-dashboard-revision! dashboard-id true :crowberto)
      ;; 1. add 2 cards
      (t2/insert-returning-pks! :model/DashboardCard [{:dashboard_id dashboard-id
                                                       :size_x       4
                                                       :size_y       4
                                                       :col          1
                                                       :row          1}
                                                      {:dashboard_id dashboard-id
                                                       :size_x       4
                                                       :size_y       4
                                                       :col          1
                                                       :row          1}])
      (create-dashboard-revision! dashboard-id false :crowberto)
      (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Dashboard" :model_id dashboard-id {:order-by [[:id :asc]]})]
        (revision/revert! {:entity :model/Dashboard :id dashboard-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
      (is (= [{:description          "reverted to an earlier version."
               :has_multiple_changes false}
              {:description          "added 2 cards."
               :has_multiple_changes false}
              {:description          "created this."
               :has_multiple_changes false}]
             (map #(select-keys % [:description :has_multiple_changes])
                  (mt/user-http-request :crowberto :get 200 "revision" :entity "dashboard" :id dashboard-id)))))))

(deftest revert-ignores-extra-fields
  (testing "Reverting should not error if nonexistent fields are present in the revert: "
    (mt/with-temp [:model/Card {card-id :id} {:name "A card"}
                   :model/Dashboard {dashboard-id :id} {:name "A dashboard"}]
      (testing "Reverting a card..."
        ;; Create the revision with an extra, unknown field on the card
        (t2/insert! :model/Revision
                    {:model        "Card"
                     :model_id     card-id
                     :user_id      (mt/user->id :crowberto)
                     :object       (assoc (revision/snapshot :model/Card (t2/select-one :model/Card :id card-id))
                                          :unknown_field true)
                     :is_creation  false
                     :is_reversion false})
        ;; Update the card to a new version
        (t2/update! :model/Card {:name "A card with a new name"})
        ;; Revert to the saved revision and check that the revert succeeded despite the extra field
        (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
          (revision/revert! {:entity :model/Card :id card-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
        (is (= "A card" (t2/select-one-fn :name :model/Card :id card-id))))
      (testing "Reverting a dashboard..."
        ;; Create the revision with an extra, unknown field on the dashboard
        (t2/insert! :model/Revision
                    {:model        "Dashboard"
                     :model_id     dashboard-id
                     :user_id      (mt/user->id :crowberto)
                     :object       (assoc (revision/snapshot :model/Dashboard (t2/select-one :model/Dashboard :id dashboard-id))
                                          :unknown_field true)
                     :is_creation  false
                     :is_reversion false})
        ;; Update the dashboard to a new version
        (t2/update! :model/Dashboard {:name "A dashboard with a new name"})
        ;; Revert to the saved revision and check that the revert succeeded despite the extra field
        (let [earlier-revision-id (t2/select-one-pk :model/Revision :model "Dashboard" :model_id dashboard-id {:order-by [[:id :asc]]})]
          (revision/revert! {:entity :model/Dashboard :id dashboard-id :user-id (mt/user->id :crowberto) :revision-id earlier-revision-id}))
        (is (= "A dashboard" (t2/select-one-fn :name :model/Dashboard :id dashboard-id)))))))

(deftest fetch-dashboard-revisions-test
  (testing "GET /api/revision/dashboard/:id"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Revision  _ {:model        "Dashboard"
                                       :model_id     dashboard-id
                                       :object       {:name         "b"
                                                      :description  nil
                                                      :cards        [{:size_x  4
                                                                      :size_y  4
                                                                      :row     0
                                                                      :col     0
                                                                      :card_id 123
                                                                      :series  []}]}
                                       :is_creation  true}
                   :model/Revision  _ {:model    "Dashboard"
                                       :model_id dashboard-id
                                       :user_id  (mt/user->id :crowberto)
                                       :object   {:name         "c"
                                                  :description  "something"
                                                  :cards        [{:size_x  5
                                                                  :size_y  3
                                                                  :row     0
                                                                  :col     0
                                                                  :card_id 123
                                                                  :series  [8 9]}]}
                                       :message  "updated"}]
      (is (=? [{:is_reversion          false
                :is_creation           false
                :message               "updated"
                :user                  {:first_name "Crowberto"}
                :metabase_version      config/mb-version-string
                :diff                  {:before {:name        "b"
                                                 :description nil
                                                 :cards       [{:series nil, :size_y 4, :size_x 4}]}
                                        :after  {:name        "c"
                                                 :description "something"
                                                 :cards       [{:series [8 9], :size_y 3, :size_x 5}]}}
                :has_multiple_changes true
                :description          "added a description and renamed it from \"b\" to \"c\", modified the cards and added some series to card 123."}
               {:is_reversion         false
                :is_creation          true
                :message              nil
                :user                 {:first_name "Rasta"}
                :metabase_version      config/mb-version-string
                :diff                 nil
                :has_multiple_changes false
                :description          "created this."}]
              (mt/user-http-request :crowberto :get 200 (format "revision/dashboard/%d" dashboard-id)))))))

(deftest revert-dashboard-test
  (testing "POST /api/revision/revert <Dashboard>"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Revision  {revision-id :id} {:model       "Dashboard"
                                                       :model_id    dashboard-id
                                                       :object      {:name        "a"
                                                                     :description nil
                                                                     :cards       []}
                                                       :is_creation true}
                   :model/Revision  _                 {:model    "Dashboard"
                                                       :model_id dashboard-id
                                                       :user_id  (mt/user->id :crowberto)
                                                       :object   {:name        "b"
                                                                  :description nil
                                                                  :cards       []}
                                                       :message  "updated"}]
      (is (=? {:is_reversion         true
               :message              nil
               :user                 {:first_name "Crowberto"}
               :metabase_version     config/mb-version-string
               :diff                 {:before {:name "b"}
                                      :after  {:name "a"}}
               :has_multiple_changes false
               :description          "reverted to an earlier version."}
              (dissoc (mt/user-http-request :crowberto :post 200 "revision/revert"
                                            {:id dashboard-id, :entity "dashboard", :revision_id revision-id})
                      :id :timestamp)))
      (is (=? [{:is_reversion         true
                :is_creation          false
                :message              nil
                :user                 {:first_name "Crowberto"}
                :metabase_version     config/mb-version-string
                :diff                 {:before {:name "b"}
                                       :after  {:name "a"}}
                :has_multiple_changes false
                :description          "reverted to an earlier version."}
               {:is_reversion         false
                :is_creation          false
                :message              "updated"
                :user                 {:first_name "Crowberto"}
                :metabase_version     config/mb-version-string
                :diff                 {:before {:name "a"}
                                       :after  {:name "b"}}
                :has_multiple_changes false
                :description          "renamed this Dashboard from \"a\" to \"b\"."}
               {:is_reversion         false
                :is_creation          true
                :message              nil
                :user                 {:first_name "Rasta"}
                :diff                 nil
                :has_multiple_changes false
                :description          "created this."}]
              (mt/user-http-request :crowberto :get 200 (format "revision/dashboard/%d" dashboard-id)))))))

(defn- dashboard-revisions-api [dash-id]
  (mt/user-http-request :rasta :get 200 (str "revision/dashboard/" dash-id)))

(defn- revert-dashboard-api! [dash-id rev-id]
  (mt/user-http-request :rasta :post 200 "revision/revert"
                        {:id dash-id, :entity :dashboard, :revision_id rev-id}))

(defn- update-dashcards! [dash-id card-ids]
  (mt/user-http-request :rasta :put 200 (str "dashboard/" dash-id)
                        {:dashcards (map-indexed (fn [idx card-id]
                                                   {:id (- (inc idx))
                                                    :card_id card-id
                                                    :col 0
                                                    :row idx
                                                    :size_x 10
                                                    :size_y 10})
                                                 card-ids)}))

(deftest revert-dashboard-behaves-for-dashboard-questions
  (testing "POST /api/revision/revert <Dashboard>"
    (testing "My DQ is moved to another Dashboard"
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Dashboard {other-dash-id :id} {}
                     :model/Card {dq-id :id} {:dashboard_id dash-id}
                     :model/Card {card-id :id} {}]
        (update-dashcards! dash-id [card-id dq-id])
        (update-dashcards! dash-id [])
        (t2/update! :model/Card :id dq-id {:dashboard_id other-dash-id})
        (revert-dashboard-api! dash-id (:id (second (dashboard-revisions-api dash-id))))
        (is (= #{card-id} (t2/select-fn-set :card_id :model/DashboardCard :dashboard_id dash-id)))
        (is (= 1 (t2/count :model/DashboardCard :dashboard_id dash-id)))))))

(deftest revert-dashboard-behaves-for-dashboard-questions-2
  (testing "POST /api/revision/revert <Dashboard>"
    (testing "My DQ is turned into a regular Question in a collection"
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card {dq-id :id} {:dashboard_id dash-id}
                     :model/Card {card-id :id} {}]
        (update-dashcards! dash-id [card-id dq-id])
        ;; make it a non-DQ before removing it, otherwise it will be auto-archived
        (t2/update! :model/Card :id dq-id {:dashboard_id nil})
        (update-dashcards! dash-id [])
        (revert-dashboard-api! dash-id (:id (second (dashboard-revisions-api dash-id))))
        (is (= #{dq-id card-id} (t2/select-fn-set :card_id :model/DashboardCard :dashboard_id dash-id)))
        (is (= 2 (t2/count :model/DashboardCard :dashboard_id dash-id)))))))

(deftest revert-dashboard-behaves-for-dashboard-questions-3
  (testing "POST /api/revision/revert <Dashboard>"
    (testing "A regular card is moved to another Dashboard"
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Dashboard {other-dash-id :id} {}
                     :model/Card {dq-id :id} {:dashboard_id dash-id}
                     :model/Card {card-id :id} {}]
        (update-dashcards! dash-id [card-id dq-id])
        (update-dashcards! dash-id [])
        (t2/update! :model/Card :id card-id {:dashboard_id other-dash-id})
        (revert-dashboard-api! dash-id (:id (second (dashboard-revisions-api dash-id))))
        (is (= 1 (t2/count :model/DashboardCard :dashboard_id dash-id)))
        (is (= #{dq-id} (t2/select-fn-set :card_id :model/DashboardCard :dashboard_id dash-id)))))))

(deftest revert-dashboard-behaves-for-dashboard-questions-4
  (testing "POST /api/revision/revert <Dashboard>"
    (testing "A card becomes a model"
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card {dq-id :id} {:dashboard_id dash-id
                                              :name "Total orders per month"
                                              :display :line
                                              :visualization_settings
                                              {:graph.dimensions ["CREATED_AT"]
                                               :graph.metrics ["sum"]}
                                              :dataset_query
                                              (mt/$ids
                                                {:database (mt/id)
                                                 :type     :query
                                                 :query    {:source-table $$orders
                                                            :aggregation  [[:sum $orders.total]]
                                                            :breakout     [!month.orders.created_at]}})}]
        (update-dashcards! dash-id [dq-id])
        ;; turn it into a model outside the DQ
        (t2/update! :model/Card :id dq-id {:dashboard_id nil :type :model})
        ;; remove it from the dashboard
        (update-dashcards! dash-id [])
        (revert-dashboard-api! dash-id (:id (second (dashboard-revisions-api dash-id))))
        (is (= 1 (t2/count :model/DashboardCard :dashboard_id dash-id)))
        (is (= #{dq-id} (t2/select-fn-set :card_id :model/DashboardCard :dashboard_id dash-id)))))))

(deftest segment-revisions-permissions-test
  (testing "GET /api/revision/segment/:id"
    (testing "test security. Requires read perms for the Table it references"
      (mt/with-temp [:model/Database db {}
                     :model/Table    table   {:db_id (u/the-id db)}
                     :model/Segment  segment {:definition (table-segment-definition (u/the-id db) (u/the-id table))}]
        (mt/with-no-data-perms-for-all-users!
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (format "revision/segment/%d" (u/the-id segment))))))))))

(deftest segment-revisions-test
  (testing "GET /api/revision/segment/:id"
    (mt/test-helpers-set-global-values!
      (mt/with-temp
        [:model/Database {database-id :id} {}
         :model/Table    {table-id :id}    {:db_id database-id}
         :model/Segment  {:keys [id]}      {:creator_id (mt/user->id :crowberto)}
         :model/Revision _                 {:model       "Segment"
                                            :model_id    id
                                            :object      {:name       "b"
                                                          :table_id   table-id
                                                          :definition (table-segment-definition database-id table-id)}
                                            :is_creation true}
         :model/Revision _                 {:model    "Segment"
                                            :model_id id
                                            :user_id  (mt/user->id :crowberto)
                                            :object   {:name       "c"
                                                       :table_id   table-id
                                                       :definition (table-segment-definition database-id table-id)}
                                            :message  "updated"}]
        (mt/with-full-data-perms-for-all-users!
          (is (=? [{:is_reversion false
                    :is_creation  false
                    :message      "updated"
                    :user         {:first_name "Crowberto"}
                    :diff         {:name {:before "b" :after "c"}}
                    :description  "renamed this Segment from \"b\" to \"c\"."}
                   {:is_reversion false
                    :is_creation  true
                    :message      nil
                    :user         {:first_name "Rasta"}
                    :diff         {:name       {:after "b"}
                                   :definition {:after {:lib/type "mbql/query"
                                                        :stages
                                                        [{:lib/type "mbql.stage/mbql"
                                                          :source-table table-id
                                                          :filters
                                                          [["=" {} 1 1]]}]
                                                        :database database-id}}}
                    :description  "created this."}]
                  (mt/user-http-request :rasta :get 200 (format "revision/segment/%d" id)))))))))

(deftest ^:parallel segment-revert-permissions-test
  (testing "POST /api/revision/revert <Segment>"
    (testing "test security.  requires superuser perms"
      (mt/with-temp [:model/Segment {:keys [id]}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "revision/revert" {:id id, :entity "segment", :revision_id 56})))))))

(deftest ^:parallel segment-revert-input-validation-test
  (testing "POST /api/revision/revert <Segment>"
    (is (=? {:errors {:revision_id "value must be an integer greater than zero."}}
            (mt/user-http-request :crowberto :post 400 "revision/revert" {:id 1, :entity "segment"})))
    (is (=? {:errors {:revision_id "value must be an integer greater than zero."}}
            (mt/user-http-request :crowberto :post 400 "revision/revert" {:id 1, :entity "segment", :revision_id "foobar"})))))

(deftest segment-revert-test
  (testing "POST /api/revision/revert <Segment>"
    (mt/test-helpers-set-global-values!
      (mt/with-temp
        [:model/Segment  {:keys [id]}      {:creator_id              (mt/user->id :crowberto)
                                            :name                    "One Segment to rule them all, one segment to define them"
                                            :description             "One segment to bring them all, and in the DataModel bind them"
                                            :show_in_getting_started false
                                            :caveats                 nil
                                            :points_of_interest      nil}
         :model/Revision {revision-id :id} {:model       "Segment"
                                            :model_id    id
                                            :object      {:creator_id              (mt/user->id :crowberto)
                                                          :name                    "One Segment to rule them all, one segment to define them"
                                                          :description             "One segment to bring them all, and in the DataModel bind them"
                                                          :show_in_getting_started false
                                                          :caveats                 nil
                                                          :points_of_interest      nil
                                                          :definition              (venues-segment-definition)}
                                            :is_creation true}
         :model/Revision _                 {:model    "Segment"
                                            :model_id id
                                            :user_id  (mt/user->id :crowberto)
                                            :object   {:creator_id              (mt/user->id :crowberto)
                                                       :name                    "Changed Segment Name"
                                                       :description             "One segment to bring them all, and in the DataModel bind them"
                                                       :show_in_getting_started false
                                                       :caveats                 nil
                                                       :points_of_interest      nil
                                                       :definition              (venues-segment-definition)}
                                            :message  "updated"}]
        (testing "the api response"
          (is (=? {:is_reversion true
                   :is_creation  false
                   :message      nil
                   :user         {:first_name "Crowberto"}
                   :diff         {:name {:before "Changed Segment Name"
                                         :after  "One Segment to rule them all, one segment to define them"}}
                   :description  "reverted to an earlier version."}
                  (mt/user-http-request :crowberto :post 200 "revision/revert" {:id id, :entity "segment", :revision_id revision-id}))))
        (testing "full list of final revisions, first one should be same as the revision returned by the endpoint"
          (is (=? [{:is_reversion true
                    :is_creation  false
                    :message      nil
                    :user         {:first_name "Crowberto"}
                    :diff         {:name {:before "Changed Segment Name"
                                          :after  "One Segment to rule them all, one segment to define them"}}
                    :description  "reverted to an earlier version."}
                   {:is_reversion false
                    :is_creation  false
                    :message      "updated"
                    :user         {:first_name "Crowberto"}
                    :diff         {:name {:after  "Changed Segment Name"
                                          :before "One Segment to rule them all, one segment to define them"}}
                    :description  "renamed this Segment from \"One Segment to rule them all, one segment to define them\" to \"Changed Segment Name\"."}
                   {:is_reversion false
                    :is_creation  true
                    :message      nil
                    :user         {:first_name "Rasta"}
                    :diff         {:name        {:after "One Segment to rule them all, one segment to define them"}
                                   :description {:after "One segment to bring them all, and in the DataModel bind them"}
                                   :definition  {:after {:lib/type "mbql/query",
                                                         :stages
                                                         [{:lib/type "mbql.stage/mbql",
                                                           :source-table (mt/id :venues)
                                                           :filters [[">" {} ["field" {} (mt/id :venues :price)] 25]]}]
                                                         :database (mt/id)}}}
                    :description  "created this."}]
                  (mt/user-http-request :crowberto :get 200 (format "revision/segment/%d" id)))))))))

(defn- segment-definition
  "Build an MBQL 5 segment definition (a single-stage filtered query on `table-id`) via lib."
  [table-id filter-field-id]
  (let [mp (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/filter (lib/> (lib.metadata/field mp filter-field-id) 0)))))

(defn- measure-definition
  "Build an MBQL 5 measure definition (a count aggregation on `table-id`) via lib."
  [table-id]
  (let [mp (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/aggregate (lib/count)))))

(deftest segment-revert-definition-table-permissions-test
  (testing "POST /api/revision/revert <Segment>"
    (mt/with-temp
      [:model/Segment  {:keys [id]}             {:table_id   (mt/id :venues)
                                                 :definition (segment-definition (mt/id :venues) (mt/id :venues :price))}
       :model/Revision {users-revision-id :id}  {:model    "Segment"
                                                 :model_id id
                                                 :object   {:name       "Users segment"
                                                            :table_id   (mt/id :venues)
                                                            :definition (segment-definition (mt/id :users) (mt/id :users :id))}}
       :model/Revision {no-def-revision-id :id} {:model    "Segment"
                                                 :model_id id
                                                 :object   {:name     "No definition"
                                                            :table_id (mt/id :users)}}]
      (mt/with-data-analyst-role! (mt/user->id :rasta)
        (mt/with-no-data-perms-for-all-users!
          (mt/with-perm-for-group-and-table! (u/the-id (perms-group/all-users)) (mt/id :venues) :perms/view-data :unrestricted
            (testing "write perms are checked against the table of the restored revision's definition, not its stored :table_id"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "revision/revert"
                                           {:id id, :entity "segment", :revision_id users-revision-id}))))
            (testing "when the restored revision has no definition, perms fall back to its stored :table_id"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "revision/revert"
                                           {:id id, :entity "segment", :revision_id no-def-revision-id}))))))))))

(deftest measure-revert-definition-table-permissions-test
  (testing "POST /api/revision/revert <Measure>"
    (mt/with-temp
      [:model/Measure  {:keys [id]}             {:name       "Venue count"
                                                 :definition (measure-definition (mt/id :venues))}
       :model/Revision {users-revision-id :id}  {:model    "Measure"
                                                 :model_id id
                                                 :object   {:name       "Users count"
                                                            :table_id   (mt/id :venues)
                                                            :definition (measure-definition (mt/id :users))}}
       :model/Revision {no-def-revision-id :id} {:model    "Measure"
                                                 :model_id id
                                                 :object   {:name     "No definition"
                                                            :table_id (mt/id :users)}}]
      (mt/with-data-analyst-role! (mt/user->id :rasta)
        (mt/with-no-data-perms-for-all-users!
          (mt/with-perm-for-group-and-table! (u/the-id (perms-group/all-users)) (mt/id :venues) :perms/view-data :unrestricted
            (testing "write perms are checked against the table of the restored revision's definition, not its stored :table_id"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "revision/revert"
                                           {:id id, :entity "measure", :revision_id users-revision-id}))))
            (testing "when the restored revision has no definition, perms fall back to its stored :table_id"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "revision/revert"
                                           {:id id, :entity "measure", :revision_id no-def-revision-id}))))))))))

(deftest dashboard-double-revert-test
  (testing "Reverting past an add/delete-card boundary then reverting forward again both succeed (#15237)"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                   :model/Card      {card-id :id}      {}]
      (create-dashboard-revision! dashboard-id true :rasta)
      (let [dashcard (first (t2/insert-returning-instances! :model/DashboardCard
                                                            :dashboard_id dashboard-id
                                                            :card_id card-id
                                                            :size_x 4 :size_y 4 :row 0 :col 0))]
        (create-dashboard-revision! dashboard-id false :rasta)
        (t2/delete! (t2/table-name :model/DashboardCard) :id (:id dashcard)))
      (create-dashboard-revision! dashboard-id false :rasta)
      (let [revisions         (revision/revisions+details :model/Dashboard dashboard-id)
            created-rev-id    (:id (some #(when (= "created this." (:description %)) %) revisions))
            added-card-rev-id (:id (some #(when (= "added a card." (:description %)) %) revisions))
            revert-back       (mt/user-http-request :rasta :post 200 "revision/revert"
                                                    {:entity :dashboard :id dashboard-id :revision_id created-rev-id})]
        (is (not (contains? revert-back :cause)))
        (is (zero? (t2/count :model/DashboardCard :dashboard_id dashboard-id)))
        (testing "revert forward again past that boundary"
          (let [revert-forward (mt/user-http-request :rasta :post 200 "revision/revert"
                                                     {:entity :dashboard :id dashboard-id :revision_id added-card-rev-id})]
            (is (not (contains? revert-forward :cause)))
            (is (= 1 (t2/count :model/DashboardCard :dashboard_id dashboard-id)))))))))

(deftest revert-card-test
  (testing "Reverting a Card through the API works"
    (mt/with-temp [:model/Card {card-id :id} {:name "revert test"}]
      (create-card-revision! card-id true :crowberto)
      (t2/update! :model/Card :id card-id {:description "hi"})
      (create-card-revision! card-id false :crowberto)
      (let [[_ {prev-id :id}] (revision/revisions :model/Card card-id)]
        (is (=? {:description "reverted to an earlier version."}
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity :card :id card-id :revision_id prev-id})))
        (is (nil? (t2/select-one-fn :description :model/Card :id card-id)))))))

(deftest permission-check-on-card-revert-test
  (testing "Are permissions enforced by the revert action in the revision api for Cards? (#13229)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card {:collection_id (u/the-id collection) :name "Q1"}]
        (create-card-revision! (:id card) true :crowberto)
        (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:name "Q1 renamed"})
        (let [[_ {prev-rev-id :id}] (revision/revisions :model/Card (:id card))]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post "revision/revert"
                                       {:entity :card :id (:id card) :revision_id prev-rev-id}))))))))

(deftest revert-card-with-restricted-timeline-test
  (testing "POST /api/revision/revert restoring a card's selected timeline needs read perms for that timeline"
    (mt/with-temp [:model/Collection restricted {}
                   :model/Timeline timeline {:collection_id (:id restricted)}
                   :model/Card {card-id :id} {:display :line
                                              :visualization_settings
                                              {:timeline.selected_timeline_ids [(:id timeline)]}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
      (create-card-revision! card-id true :crowberto)
      (mt/user-http-request :crowberto :put 200 (str "card/" card-id) {:visualization_settings {}})
      (let [selected-timeline-ids #(t2/select-one-fn (comp :timeline.selected_timeline_ids :visualization_settings)
                                                     :model/Card :id card-id)
            revision-id           (t2/select-one-pk :model/Revision :model "Card" :model_id card-id
                                                    {:order-by [[:id :asc]]})
            revert-req            {:entity :card :id card-id :revision_id revision-id}]
        (is (nil? (selected-timeline-ids)))
        (testing "is rejected for a user who can edit the card but cannot read the timeline"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 "revision/revert" revert-req)))
          (is (nil? (selected-timeline-ids))))
        (testing "is allowed for a user who can read the timeline"
          (mt/user-http-request :crowberto :post 200 "revision/revert" revert-req)
          (is (= [(:id timeline)] (selected-timeline-ids))))))))

(deftest revert-model-restores-metadata-and-viz-settings-test
  (testing "Reverting a model restores result_metadata and visualization_settings together (#45926)"
    (mt/with-temp [:model/Card {card-id :id} (assoc (mt/card-with-metadata
                                                     {:dataset_query (let [mp (mt/metadata-provider)]
                                                                       (lib/query mp (lib.metadata/table mp (mt/id :venues))))})
                                                    :type :model
                                                    :visualization_settings {})]
      (let [original-metadata (t2/select-one-fn :result_metadata :model/Card :id card-id)
            original-names    (map :display_name original-metadata)]
        (create-card-revision! card-id true :crowberto)
        (t2/update! :model/Card :id card-id
                    {:result_metadata        (mapv #(assoc % :display_name "EDITED") original-metadata)
                     :visualization_settings {:some_setting true}})
        (create-card-revision! card-id false :crowberto)
        ;; order by :id (monotonic), not :timestamp -- on Postgres `now()` is frozen for the whole test
        ;; transaction, so consecutive revisions here can tie on :timestamp and pick the wrong revision.
        (let [earlier-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
          (mt/user-http-request :crowberto :post 200 "revision/revert"
                                {:entity :card :id card-id :revision_id earlier-id})
          (is (=? {:result_metadata        (mapv (fn [name] {:display_name name}) original-names)
                   :visualization_settings {}}
                  (t2/select-one :model/Card :id card-id))))))))

(deftest revert-restores-card-type-test
  (testing "Reverting a Card revision restores a previous :type (e.g. model <-> question)"
    (mt/with-temp [:model/Card {card-id :id} {:type :question}]
      (create-card-revision! card-id true :crowberto)
      (t2/update! :model/Card :id card-id {:type :model})
      (create-card-revision! card-id false :crowberto)
      ;; order by :id (monotonic), not :timestamp -- see comment above in
      ;; revert-model-restores-metadata-and-viz-settings-test.
      (let [earlier-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
        (mt/user-http-request :crowberto :post 200 "revision/revert"
                              {:entity :card :id card-id :revision_id earlier-id})
        (is (= :question (t2/select-one-fn :type :model/Card :id card-id)))))))

(deftest revert-card-preserves-dashcard-parameter-mappings-test
  (testing "POST /revision/revert on a card keeps dashcard parameter_mappings referencing its template tags (#35954)"
    (let [mp             (mt/metadata-provider)
          reviews-rating (lib.metadata/field mp (mt/id :reviews :rating))]
      (mt/with-temp [:model/Card          {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :reviews)))}
                     :model/Dashboard     {dash-id :id} {:parameters [{:id "num" :name "Number" :slug "number" :type :number/=}]}
                     :model/DashboardCard {dc-id :id}   {:dashboard_id       dash-id
                                                         :card_id            card-id
                                                         :parameter_mappings [{:parameter_id "num"
                                                                               :card_id      card-id
                                                                               :target       [:dimension [:template-tag "RATING"]]}]}]
        (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                              {:dataset_query
                               (lib/with-template-tags
                                 (lib/native-query mp "SELECT * FROM REVIEWS WHERE {{RATING}}")
                                 {"RATING" {:name         "RATING"
                                            :display-name "R"
                                            :id           "x"
                                            :type         :dimension
                                            :widget-type  :number/=
                                            :field-id     (:id reviews-rating)}})})
        (let [first-rev-id (t2/select-one-pk :model/Revision :model "Card" :model_id card-id {:order-by [[:id :asc]]})]
          (mt/user-http-request :crowberto :post 200 "revision/revert"
                                {:entity :card :id card-id :revision_id first-rev-id})
          (is (=? [{:target [:dimension [:template-tag "RATING"]]}]
                  (t2/select-one-fn :parameter_mappings :model/DashboardCard :id dc-id))))))))

(deftest revert-dashboard-with-a-connected-filter-test
  (testing "POST /api/revision/revert restores dashcards and their filter connections from an earlier revision"
    ;; The stored snapshot holds each connection's target with string clause heads, so the revert must decode them
    ;; before it writes the dashcards.
    (let [mp           (mt/metadata-provider)
          venues-query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      (mt/with-model-cleanup [:model/Dashboard :model/Revision]
        (mt/with-temp [:model/Card {card-1 :id} {:dataset_query venues-query}
                       :model/Card {card-2 :id} {:dataset_query venues-query}]
          (let [{dash-id :id} (mt/user-http-request :crowberto :post 200 "dashboard"
                                                    {:name       "Connected filter"
                                                     :parameters [{:id   "cat"
                                                                   :name "Category"
                                                                   :slug "cat"
                                                                   :type "category"}]})
                mapping       (fn [card-id]
                                {:parameter_id "cat"
                                 :card_id      card-id
                                 :target       [:dimension [:field (mt/id :venues :category_id) nil]]})
                dashcard      (fn [id card-id col]
                                {:id                 id
                                 :card_id            card-id
                                 :row                0
                                 :col                col
                                 :size_x             4
                                 :size_y             4
                                 :parameter_mappings [(mapping card-id)]})
                saved         (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id)
                                                    {:dashcards [(dashcard -1 card-1 0) (dashcard -2 card-2 4)]})
                kept          (m/find-first #(= card-1 (:card_id %)) (:dashcards saved))]
            ;; Drop the second card, and resize and disconnect the first, so the revert updates one dashcard and
            ;; recreates the other.
            (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id)
                                  {:dashcards [(assoc (dashcard (:id kept) card-1 0)
                                                      :size_x             6
                                                      :parameter_mappings [])]})
            (is (= [] (t2/select-one-fn :parameter_mappings :model/DashboardCard :id (:id kept))))
            (let [[_ {earlier-id :id}] (revision/revisions :model/Dashboard dash-id)]
              (is (=? {:revert    {:id int?, :description "reverted to an earlier version."}
                       :dashcards [(dashcard (:id kept) card-1 0) (dissoc (dashcard nil card-2 4) :id)]}
                      {:revert    (mt/user-http-request :crowberto :post 200 "revision/revert"
                                                        {:entity :dashboard, :id dash-id, :revision_id earlier-id})
                       :dashcards (t2/select :model/DashboardCard :dashboard_id dash-id
                                             {:order-by [[:col :asc]]})})))))))))

(deftest revert-dashboard-to-a-dashcard-that-shows-events-test
  (testing "POST /api/revision/revert rejects restoring a plain dashcard over one that hid its card's events"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :line
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                     :model/DashboardCard {dashcard-id :id} {:dashboard_id public-id :card_id card-id}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (create-dashboard-revision! public-id true :crowberto)
        ;; the card stays on the dashboard, but as a visualizer dashcard its events are no longer shown
        (t2/update! :model/DashboardCard :id dashcard-id
                    {:visualization_settings {:visualization {:display "line" :columnValuesMapping {} :settings {}}}})
        (create-dashboard-revision! public-id false :crowberto)
        (let [[_ {revision-id :id}] (revision/revisions :model/Dashboard public-id)]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 "revision/revert"
                                       {:entity "dashboard" :id public-id :revision_id revision-id})))
          (is (= [{:visualization {:display "line" :columnValuesMapping {} :settings {}}}]
                 (map :visualization_settings (t2/select :model/DashboardCard :dashboard_id public-id))))
          (testing "a user who can read the timeline can restore it"
            (mt/user-http-request :crowberto :post 200 "revision/revert"
                                  {:entity "dashboard" :id public-id :revision_id revision-id})
            (is (= [{}] (map :visualization_settings (t2/select :model/DashboardCard :dashboard_id public-id))))))))))

(deftest revert-dashboard-with-restricted-timeline-card-test
  (testing "POST /api/revision/revert re-adding a card whose selected timeline the user cannot read"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Timeline timeline {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :line
                                                :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                     :model/Dashboard {private-id :id} {}
                     :model/DashboardCard {public-dashcard-id :id} {:dashboard_id public-id :card_id card-id}
                     :model/DashboardCard {private-dashcard-id :id} {:dashboard_id private-id :card_id card-id}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (doseq [[dashboard-id dashcard-id] [[public-id public-dashcard-id] [private-id private-dashcard-id]]]
          (create-dashboard-revision! dashboard-id true :crowberto)
          (t2/delete! :model/DashboardCard :id dashcard-id)
          (create-dashboard-revision! dashboard-id false :crowberto))
        (let [revert-req (fn [dashboard-id]
                           (let [[_ {revision-id :id}] (revision/revisions :model/Dashboard dashboard-id)]
                             {:entity "dashboard" :id dashboard-id :revision_id revision-id}))]
          (testing "is rejected on a public dashboard, leaving the card off it"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "revision/revert" (revert-req public-id))))
            (is (empty? (t2/select :model/DashboardCard :dashboard_id public-id))))
          (testing "is allowed on a dashboard that is not shared"
            (mt/user-http-request :rasta :post 200 "revision/revert" (revert-req private-id))
            (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id private-id)))))
          (testing "is allowed for a user who can read the timeline"
            (mt/user-http-request :crowberto :post 200 "revision/revert" (revert-req public-id))
            (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id public-id))))))))))

(deftest revert-dashboard-with-restricted-goal-card-test
  (testing "POST /api/revision/revert re-adding a card whose goal reads a card the user cannot read"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Collection restricted {}
                     :model/Card {goal-id :id} {:collection_id (:id restricted)}
                     :model/Card {card-id :id} {:display                :gauge
                                                :visualization_settings {:gauge.segments [{:min   {:type   "card"
                                                                                                   :id     goal-id
                                                                                                   :column "count"}
                                                                                           :max   100
                                                                                           :color "red"}]}}
                     :model/Dashboard {public-id :id} {:public_uuid (str (random-uuid))}
                     :model/Dashboard {embedded-id :id} {:enable_embedding true}
                     :model/Dashboard {private-id :id} {}
                     :model/DashboardCard {public-dashcard-id :id} {:dashboard_id public-id :card_id card-id}
                     :model/DashboardCard {embedded-dashcard-id :id} {:dashboard_id embedded-id :card_id card-id}
                     :model/DashboardCard {private-dashcard-id :id} {:dashboard_id private-id :card_id card-id}]
        (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
        (doseq [[dashboard-id dashcard-id] [[public-id public-dashcard-id]
                                            [embedded-id embedded-dashcard-id]
                                            [private-id private-dashcard-id]]]
          (create-dashboard-revision! dashboard-id true :crowberto)
          (t2/delete! :model/DashboardCard :id dashcard-id)
          (create-dashboard-revision! dashboard-id false :crowberto))
        (let [revert-req (fn [dashboard-id]
                           (let [[_ {revision-id :id}] (revision/revisions :model/Dashboard dashboard-id)]
                             {:entity "dashboard" :id dashboard-id :revision_id revision-id}))]
          (testing "is rejected on a public dashboard, leaving the card off it"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "revision/revert" (revert-req public-id))))
            (is (empty? (t2/select :model/DashboardCard :dashboard_id public-id))))
          (testing "is rejected on an embedded dashboard, leaving the card off it"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "revision/revert" (revert-req embedded-id))))
            (is (empty? (t2/select :model/DashboardCard :dashboard_id embedded-id))))
          (testing "is rejected on a dashboard that is not shared too"
            (is (= "You don't have permissions to do that."
                   (mt/user-http-request :rasta :post 403 "revision/revert" (revert-req private-id))))
            (is (empty? (t2/select :model/DashboardCard :dashboard_id private-id))))
          (testing "is allowed for a user who can read the goal source"
            (mt/user-http-request :crowberto :post 200 "revision/revert" (revert-req public-id))
            (is (= [card-id] (map :card_id (t2/select :model/DashboardCard :dashboard_id public-id))))))))))
