(ns metabase.queries.models.card-goal-reference-test
  "Public and embedded pages resolve dynamic goals with full permissions, so whoever saves a goal reference, or
  places a card carrying one on a public page, must be able to read what it references."
  {:clj-kondo/config '{:linters {:deprecated-var
                                 {:exclude {metabase.test.data/mbql-query
                                            {:namespaces [metabase.queries.models.card-goal-reference-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.dashboards.models.dashboard-card :as dashboard-card]
   [metabase.dashboards.write :as dashboards.write]
   [metabase.documents.test-util :as documents.test-util]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.queries.db :as queries.db]
   [metabase.queries.models.card :as card]
   [metabase.revisions.core :as revisions]
   [metabase.revisions.models.revision :as revision]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(defn- card-goal
  ([card-id]
   (card-goal card-id "count"))
  ([card-id column]
   {:id card-id :type "card" :column column}))

(defn- gauge-viz
  "Viz settings whose gauge segment reads `goal`."
  [goal]
  {:gauge.segments [{:min goal :max 100 :color "red"}]})

(defn- count-query []
  (mt/mbql-query venues {:aggregation [[:count]]}))

(defn- venues-count-measure []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(defn- do-with-unreadable-card!
  "Call `f` with the id of a card in a collection the All Users group can't read."
  [f]
  (mt/with-temp [:model/Collection {secret-id :id} {}
                 :model/Card       {goal-id :id} {:collection_id secret-id
                                                  :dataset_query (count-query)}]
    (perms/revoke-collection-permissions! (perms/all-users-group) secret-id)
    (f goal-id)))

(defn- status-of
  "The `:status-code` of what `thunk` throws, or `:no-error`."
  [thunk]
  (try
    (thunk)
    :no-error
    (catch clojure.lang.ExceptionInfo e
      (:status-code (ex-data e)))))

(defn- save-card-status!
  "The status of the create checks of a new question with `card-props`, as the current user."
  [card-props]
  (status-of #(queries/check-allowed-to-create-card!
               (merge {:dataset_query (venues-count-measure) :display :table} card-props)
               :question)))

(defn- copy-card-status
  "The status of the create check that a copy of `source` with `card-props` runs, as the current user."
  [source card-props]
  (status-of #(card/with-copy-source-card source
                (api/create-check :model/Card card-props))))

(defn- update-card-status!
  "The status of the update checks of the Card with `card-id` for `changes`, as the current user."
  [card-id changes]
  (status-of #(queries/check-allowed-to-update-card! (t2/select-one :model/Card :id card-id) changes)))

(defn- dashcard-status
  "The status of the goal check of writing `new-dashcards` to a Dashboard holding `existing-dashcards`."
  [existing-dashcards new-dashcards]
  (status-of #(dashboard-card/check-new-goal-references existing-dashcards new-dashcards)))

(def ^:private layout {:row 0 :col 0 :size_x 4 :size_y 4})

(deftest new-card-goal-reference-permissions-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card {readable-id :id} {:dataset_query (count-query)}]
       (mt/with-test-user :rasta
         (testing "a goal reading a card the user can't read is refused"
           (is (= 403 (save-card-status! {:visualization_settings (gauge-viz (card-goal goal-id))}))))
         (testing "a hidden goal is checked too, since flipping the toggle later checks nothing"
           (is (= 403 (save-card-status! {:visualization_settings {:graph.show_goal  false
                                                                   :graph.goal_value (card-goal goal-id)}}))))
         (testing "a goal reading a missing card is refused rather than left to point at whatever gets that id"
           (is (= 404 (save-card-status! {:visualization_settings (gauge-viz (card-goal Integer/MAX_VALUE))}))))
         (testing "a goal id that isn't a positive integer is refused, not skipped"
           (is (= 400 (save-card-status! {:visualization_settings (gauge-viz (card-goal (str goal-id)))}))))
         (testing "a keyword type is checked like the string it is saved as"
           (is (= 403 (save-card-status! {:visualization_settings
                                          (gauge-viz (assoc (card-goal goal-id) :type :card))}))))
         (testing "a goal reading a readable card passes"
           (is (= :no-error (save-card-status! {:visualization_settings (gauge-viz (card-goal readable-id))}))))
         (testing "a goal of a type nothing resolves is left alone"
           (is (= :no-error (save-card-status! {:visualization_settings
                                                (gauge-viz {:id goal-id :type "table" :column "x"})})))))))))

(deftest updated-card-goal-reference-permissions-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (testing "adding a goal the user can't read is refused"
       (mt/with-temp [:model/Card {card-id :id} {:dataset_query (count-query)}]
         (mt/with-test-user :rasta
           (is (= 403 (update-card-status! card-id {:visualization_settings (gauge-viz (card-goal goal-id))}))))))
     (testing "a goal already saved doesn't block unrelated edits by a user who can't read it"
       (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (count-query)
                                                 :visualization_settings (gauge-viz (card-goal goal-id))}]
         (mt/with-test-user :rasta
           (is (= :no-error (update-card-status! card-id {:visualization_settings (assoc (gauge-viz (card-goal goal-id))
                                                                                         :card.title "renamed")}))))))
     (testing "switching a saved goal to another column of the same card is refused"
       (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (count-query)
                                                 :visualization_settings (gauge-viz (card-goal goal-id))}]
         (mt/with-test-user :rasta
           (is (= 403 (update-card-status! card-id
                                           {:visualization_settings (gauge-viz (card-goal goal-id "sum"))})))))))))

(deftest measure-goal-reference-permissions-test
  (mt/with-temp [:model/Measure {measure-id :id} {:name       "Venue count"
                                                  :table_id   (mt/id :venues)
                                                  :definition (venues-count-measure)}]
    (let [card-props {:visualization_settings (gauge-viz {:id measure-id :type "measure" :column "count"})}]
      (testing "a measure on a table the user can query passes"
        (mt/with-test-user :rasta
          (is (= :no-error (save-card-status! card-props)))))
      (testing "metadata access to the measure's table isn't enough: its value is the table's data"
        (mt/with-perm-for-group-and-table! (perms/all-users-group) (mt/id :venues) :perms/create-queries :no
          (mt/with-perm-for-group-and-table! (perms/all-users-group) (mt/id :venues)
            :perms/manage-table-metadata :yes
            (mt/with-test-user :rasta
              (is (= 403 (save-card-status! card-props))))))))))

(deftest copied-card-goal-reference-permissions-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card source {:dataset_query          (count-query)
                                        :visualization_settings (gauge-viz (card-goal goal-id))}]
       (let [copy-props (select-keys source [:dataset_query :display :visualization_settings])
             prose      documents.test-util/text->prose-mirror-ast]
         (testing "a copy keeps the goals of a source the user could read without a fresh check"
           (mt/with-test-user :rasta
             (is (= :no-error (copy-card-status source copy-props)))))
         (testing "a copy into a public document is checked, since the document shows its goals to anyone"
           (mt/with-temp [:model/Document {document-id :id} {:name              "Public"
                                                             :document          (prose "x")
                                                             :public_uuid       (str (random-uuid))
                                                             :made_public_by_id (mt/user->id :crowberto)}]
             (mt/with-test-user :rasta
               (is (= 403 (copy-card-status source (assoc copy-props :document_id document-id))))))))))))

(deftest goal-less-copy-skips-document-lookup-test
  (testing "a copy with no goals doesn't look up whether its document is public"
    (mt/with-temp [:model/Card     source            {:dataset_query (count-query)}
                   :model/Document {document-id :id} {:name     "Doc"
                                                      :document (documents.test-util/text->prose-mirror-ast "x")}]
      (let [lookups (atom 0)]
        (mt/with-dynamic-fn-redefs [queries.db/public-document-ids (fn [_] (swap! lookups inc) #{})]
          (mt/with-test-user :rasta
            (is (= :no-error (copy-card-status source (assoc (select-keys source [:dataset_query])
                                                             :document_id document-id))))))
        (is (zero? @lookups))))))

(deftest public-document-card-copy-goal-reference-test
  (testing "PUT /api/document/:id re-checks the goals of a card it copies into a public document"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (do-with-unreadable-card!
       (fn [goal-id]
         (mt/with-temp [:model/Card {source-id :id :as source} {:dataset_query          (count-query)
                                                                :display                :gauge
                                                                :visualization_settings (gauge-viz (card-goal goal-id))}]
           (letfn [(copied-card-count [document-props expected]
                     (mt/with-temp [:model/Document {document-id :id} (merge {:name     "Document with a dynamic goal"
                                                                              :document (documents.test-util/text->prose-mirror-ast "x")}
                                                                             document-props)]
                       (mt/with-model-cleanup [:model/Card]
                         (testing "embedding a card the document doesn't own clones it"
                           (mt/user-http-request :rasta :put expected (format "document/%d" document-id)
                                                 {:document (documents.test-util/cards->prose-mirror-ast [source-id])}))
                         (testing "a new card saved from source_card_id"
                           (mt/user-http-request :rasta :put expected (format "document/%d" document-id)
                                                 {:document (documents.test-util/cards->prose-mirror-ast [-1])
                                                  :cards    {-1 {:name                   "Gauge"
                                                                 :dataset_query          (count-query)
                                                                 :display                "gauge"
                                                                 :visualization_settings (:visualization_settings source)
                                                                 :source_card_id         source-id}}}))
                         (t2/count :model/Card :document_id document-id))))]
             (testing "a public document refuses both copies"
               (is (= 0 (copied-card-count {:public_uuid       (str (random-uuid))
                                            :made_public_by_id (mt/user->id :crowberto)}
                                           403))))
             (testing "a private document keeps both copies"
               (is (= 2 (copied-card-count {} 200)))))))))))

(deftest internal-write-goal-reference-test
  (testing "the check does nothing with no user bound"
    (do-with-unreadable-card!
     (fn [goal-id]
       (is (= :no-error (status-of #(card/check-new-card-goal-references
                                     {:visualization_settings (gauge-viz (card-goal goal-id))}))))))))

(deftest dashcard-goal-reference-permissions-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card      {card-id :id} {:dataset_query (count-query)}
                    :model/Dashboard {dash-id :id} {}]
       (let [dashcard       (fn [viz]
                              (merge layout {:dashboard_id dash-id :card_id card-id :visualization_settings viz}))
             goal-viz       (gauge-viz (card-goal goal-id))
             visualizer-viz {:visualization {:display "gauge" :settings goal-viz}}
             renamed-viz    (assoc goal-viz :card.title "renamed")
             sum-viz        (gauge-viz (card-goal goal-id "sum"))]
         (mt/with-test-user :rasta
           (testing "a dashcard goal the user can't read is refused"
             (is (= 403 (dashcard-status [] [(dashcard goal-viz)]))))
           (testing "so is one nested in a visualizer dashcard's settings"
             (is (= 403 (dashcard-status [] [(dashcard visualizer-viz)])))))
         (testing "a dashcard goal already saved doesn't block unrelated edits"
           (mt/with-temp [:model/DashboardCard {dashcard-id :id} (dashcard goal-viz)]
             (mt/with-test-user :rasta
               (let [stored [(t2/select-one :model/DashboardCard :id dashcard-id)]]
                 (is (= :no-error (dashcard-status stored [{:id dashcard-id :visualization_settings renamed-viz}])))
                 (testing "but switching it to another column of the same card is refused"
                   (is (= 403 (dashcard-status stored [{:id dashcard-id :visualization_settings sum-viz}])))))))))))))

(deftest copied-dashboard-goal-reference-test
  (testing "copying a dashboard keeps dashcard goals the user can't read: the copy isn't public"
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Card          {card-id :id} {:dataset_query (count-query)}
                      :model/Dashboard     {dash-id :id} {}
                      :model/DashboardCard _             (merge layout {:dashboard_id           dash-id
                                                                        :card_id                card-id
                                                                        :visualization_settings (gauge-viz
                                                                                                 (card-goal goal-id))})]
         (mt/with-model-cleanup [:model/Dashboard]
           (mt/user-http-request :rasta :post 200 (format "dashboard/%d/copy" dash-id))))))))

(deftest duplicated-dashcard-goal-reference-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (do-with-unreadable-card!
      (fn [other-goal-id]
        (let [goal-viz (gauge-viz (card-goal goal-id))]
          (mt/with-temp [:model/Card          {card-id :id}     {:dataset_query (count-query)}
                         :model/Dashboard     {dash-id :id}     {}
                         :model/DashboardCard {dashcard-id :id} (merge layout {:dashboard_id           dash-id
                                                                               :card_id                card-id
                                                                               :visualization_settings goal-viz})]
            (let [existing     (merge layout {:id dashcard-id :card_id card-id :visualization_settings goal-viz})
                  new-dashcard (fn [viz] (merge layout {:id -1 :card_id card-id :visualization_settings viz}))]
              (testing "a new dashcard carrying a goal already on the dashboard is refused, as an editor duplicate is"
                (mt/user-http-request :rasta :put 403 (format "dashboard/%d" dash-id)
                                      {:dashcards [existing (new-dashcard goal-viz)]
                                       :tabs      []}))
              (testing "a new dashcard reading another column of a card already on the dashboard is refused"
                (mt/user-http-request :rasta :put 403 (format "dashboard/%d" dash-id)
                                      {:dashcards [existing (new-dashcard (gauge-viz (card-goal goal-id "sum")))]
                                       :tabs      []}))
              (testing "a new dashcard carrying a goal not on the dashboard yet is refused"
                (mt/user-http-request :rasta :put 403 (format "dashboard/%d" dash-id)
                                      {:dashcards [existing (new-dashcard (gauge-viz (card-goal other-goal-id)))]
                                       :tabs      []}))))))))))

(defn- revert-status!
  "The status of `user` reverting the Dashboard with `dash-id` to `serialized`, in a transaction as the revert
  endpoint runs it."
  [user dash-id serialized]
  (mt/with-test-user user
    (status-of #(t2/with-transaction [_conn]
                  (revision/revert-to-revision! :model/Dashboard dash-id (mt/user->id user) serialized)))))

(defn- dashboard-snapshot [dash-id]
  (revisions/snapshot :model/Dashboard (t2/select-one :model/Dashboard :id dash-id)))

(defn- card-revert-status!
  "The status of `user` reverting the Card with `card-id` to `serialized`, after the update check of the card against
  it, in a transaction as the revert endpoint runs them."
  [user card-id serialized]
  (mt/with-test-user user
    (status-of #(t2/with-transaction [_conn]
                  (api/update-check (t2/select-one :model/Card :id card-id) serialized)
                  (revision/revert-to-revision! :model/Card card-id (mt/user->id user) serialized)))))

(defn- card-snapshot [card-id]
  (revisions/snapshot :model/Card (t2/select-one :model/Card :id card-id)))

(deftest reverted-dashcard-goal-reference-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card      {card-id :id} {:dataset_query (count-query)}
                    :model/Dashboard {dash-id :id} {}]
       (let [goal-dashcard #(merge layout {:dashboard_id           dash-id
                                           :card_id                card-id
                                           :visualization_settings (gauge-viz (card-goal goal-id))})]
         (testing "restoring a dashcard whose goal another dashcard still carries is refused"
           (let [restored-id (t2/insert-returning-pk! :model/DashboardCard (goal-dashcard))
                 _           (t2/insert! :model/DashboardCard (goal-dashcard))
                 serialized  (dashboard-snapshot dash-id)]
             (t2/delete! :model/DashboardCard :id restored-id)
             (is (= 403 (revert-status! :rasta dash-id serialized)))))
         (testing "restoring a goal no longer on the dashboard is refused"
           (t2/delete! :model/DashboardCard :dashboard_id dash-id)
           (t2/insert! :model/DashboardCard (goal-dashcard))
           (let [serialized (dashboard-snapshot dash-id)]
             (t2/delete! :model/DashboardCard :dashboard_id dash-id)
             (is (= 403 (revert-status! :rasta dash-id serialized))))))))))

(deftest reverted-card-goal-reference-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card {card-id :id} {:dataset_query (count-query)}]
       ;; a plain update runs no goal check, so these set up revisions the user couldn't save
       (t2/update! :model/Card :id card-id {:visualization_settings (gauge-viz (card-goal goal-id))})
       (let [serialized (card-snapshot card-id)]
         (testing "restoring a goal the card still carries succeeds, since it isn't new"
           (is (= :no-error (card-revert-status! :rasta card-id serialized))))
         (testing "restoring a goal the user can't read, which the card no longer carries, is refused"
           (t2/update! :model/Card :id card-id {:visualization_settings {}})
           (is (= 403 (card-revert-status! :rasta card-id serialized))))))))
  (testing "restoring a goal whose source has since become a model is refused"
    (mt/with-temp [:model/Card {source-id :id} {:dataset_query (count-query)}
                   :model/Card {card-id :id}   {:dataset_query          (count-query)
                                                :visualization_settings (gauge-viz (card-goal source-id))}]
      (let [serialized (revisions/snapshot :model/Card (t2/select-one :model/Card :id card-id))]
        (t2/update! :model/Card :id card-id {:visualization_settings {}})
        (t2/update! :model/Card :id source-id {:type :model})
        (is (= 400 (mt/with-test-user :rasta
                     (status-of #(revision/revert-to-revision! :model/Card card-id (mt/user->id :rasta)
                                                               serialized)))))
        (is (= {} (t2/select-one-fn :visualization_settings :model/Card :id card-id)))))))

(deftest document-card-goal-reference-permissions-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-model-cleanup [:model/Document :model/Card]
       (mt/with-temp [:model/Card {readable-id :id} {:dataset_query (count-query)}]
         (letfn [(save-document [status goal]
                   (mt/user-http-request :rasta :post status "document/"
                                         {:name     "Document with a dynamic goal"
                                          :document {:type    "doc"
                                                     :content [{:type "cardEmbed" :attrs {:id -1 :name nil}}]}
                                          :cards    {-1 {:name                   "Gauge"
                                                         :type                   :question
                                                         :dataset_query          (count-query)
                                                         :display                :gauge
                                                         :visualization_settings (gauge-viz goal)}}}))]
           (testing "saving a document card whose goal reads a card the user can't read is refused"
             (save-document 403 (card-goal goal-id))
             (is (not (t2/exists? :model/Document :name "Document with a dynamic goal"))))
           (testing "saving a document card whose goal reads a missing card is refused"
             (save-document 404 (card-goal Integer/MAX_VALUE))
             (is (not (t2/exists? :model/Document :name "Document with a dynamic goal"))))
           (testing "a goal reading a readable card saves"
             (save-document 200 (card-goal readable-id)))))))))

(deftest transient-dashboard-card-goal-reference-test
  (testing "saving a transient dashboard whose new card has a goal reading a missing card is refused"
    (mt/with-model-cleanup [:model/Dashboard :model/Card]
      (mt/user-http-request :rasta :post 404 "dashboard/save"
                            {:name      "Transient dashboard with a dynamic goal"
                             :dashcards [{:row 0 :col 0 :size_x 4 :size_y 4
                                          :card {:name                   "Transient gauge"
                                                 :display                "gauge"
                                                 :dataset_query          (count-query)
                                                 :visualization_settings (gauge-viz (card-goal Integer/MAX_VALUE))}}]})
      (is (not (t2/exists? :model/Card :name "Transient gauge")))
      (is (not (t2/exists? :model/Dashboard :name "Transient dashboard with a dynamic goal"))))))

(deftest created-dashboard-goal-reference-test
  (testing "creating a dashboard whose dashcard has a goal reading a missing card is refused"
    (mt/with-model-cleanup [:model/Dashboard]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (count-query)}]
        (is (= 404 (mt/with-test-user :rasta
                     (status-of #(dashboards.write/create-dashboard!
                                  {:name      "Dashboard with a dynamic goal"
                                   :dashcards [(merge layout {:card_id                card-id
                                                              :visualization_settings (gauge-viz
                                                                                       (card-goal Integer/MAX_VALUE))})]})))))
        (is (not (t2/exists? :model/Dashboard :name "Dashboard with a dynamic goal")))))))

(deftest public-card-goal-reference-save-test
  (testing "an editor can't make a public card return a card they can't read"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (do-with-unreadable-card!
       (fn [goal-id]
         (mt/with-temp [:model/Card {card-id :id uuid :public_uuid} {:dataset_query (count-query)
                                                                     :public_uuid   (str (random-uuid))}]
           (mt/user-http-request :rasta :put 403 (format "card/%d" card-id)
                                 {:visualization_settings (gauge-viz (card-goal goal-id))})
           (is (= {} (client/client :get 202 (str "public/card/" uuid "/goal-values"))))))))))

(deftest shared-dashboard-goal-reference-placement-test
  (do-with-unreadable-card!
   (fn [goal-id]
     ;; an admin pointed this card's goal at X; rasta can read the card but not X
     (mt/with-temp [:model/Card          {carrier-id :id}  {:dataset_query          (count-query)
                                                            :visualization_settings (gauge-viz (card-goal goal-id))}
                    :model/Card          {plain-id :id}    {:dataset_query (count-query)}
                    :model/Dashboard     {dash-id :id}     {}
                    :model/DashboardCard {dashcard-id :id} (merge layout {:dashboard_id dash-id :card_id plain-id})]
       (let [plain (merge layout {:id dashcard-id :card_id plain-id})]
         (testing "placing the card"
           (mt/user-http-request :rasta :put 403 (format "dashboard/%d" dash-id)
                                 {:dashcards [plain (merge layout {:id -1 :card_id carrier-id})]
                                  :tabs      []}))
         (testing "adding it as a series of a dashcard with a card, which draws no goal of its series"
           (mt/user-http-request :rasta :put 200 (format "dashboard/%d" dash-id)
                                 {:dashcards [(assoc plain :series [{:id carrier-id}])]
                                  :tabs      []})))))))

(deftest newly-exposed-series-as-ids-test
  (testing "series given as bare ids, as a revision revert passes them, are checked like series maps"
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Card {carrier-id :id} {:dataset_query          (count-query)
                                                    :visualization_settings (gauge-viz (card-goal goal-id))}]
         (mt/with-test-user :rasta
           (is (= 403 (status-of #(dashboard-card/check-goal-references
                                   [{:id 1 :card_id nil :series []}]
                                   [{:id 1 :card_id nil :series [carrier-id]}]))))
           (testing "and a dashcard that keeps a card as a series is grandfathered"
             (is (= :no-error (status-of #(dashboard-card/check-goal-references
                                           [{:id 1 :card_id nil :series [carrier-id]}]
                                           [{:id 1 :card_id nil :series [carrier-id]}])))))))))))

(defn- venues-by-tenant []
  (mt/native-query {:query         "SELECT COUNT(*) AS \"count\" FROM venues WHERE category_id = {{tenant}}"
                    :template-tags {"tenant" {:id "_TENANT_" :name "tenant" :display-name "Tenant"
                                              :type :number :default 2}}}))

(deftest card-with-parameters-goal-reference-test
  (mt/with-temp [:model/Card {variable-id :id} {:dataset_query (venues-by-tenant)}
                 :model/Card {built-on-id :id} {:dataset_query {:database (mt/id)
                                                                :type     :query
                                                                :query    {:source-table (str "card__" variable-id)
                                                                           :aggregation  [[:count]]}}}
                 :model/Card {plain-id :id} {:dataset_query (count-query)}
                 :model/Card {card-id :id} {:dataset_query (count-query)}
                 :model/Dashboard {dash-id :id} {}]
    (mt/with-test-user :crowberto
      (testing "a goal on a card with variables, or built on one, is refused even for an admin"
        (doseq [source-id [variable-id built-on-id]]
          (is (= 400 (save-card-status! {:visualization_settings (gauge-viz (card-goal source-id))})))
          (is (= 400 (update-card-status! card-id {:visualization_settings (gauge-viz (card-goal source-id))})))
          (is (= 400 (dashcard-status [] [(merge layout
                                                 {:dashboard_id           dash-id
                                                  :card_id                card-id
                                                  :visualization_settings (gauge-viz (card-goal source-id))})])))))
      (testing "a goal on a card without variables passes"
        (is (= :no-error (save-card-status! {:visualization_settings (gauge-viz (card-goal plain-id))})))))
    (testing "the API says why"
      (is (= (str "This question uses variables, directly or through a question it's built on, "
                  "so it can't be a goal.")
             (mt/user-http-request :crowberto :put 400 (format "card/%d" card-id)
                                   {:visualization_settings (gauge-viz (card-goal variable-id))}))))))

(deftest card-gaining-parameters-goal-reference-test
  (testing "a goal saved before its source gained a variable doesn't block unrelated edits; it fails at run time"
    (mt/with-temp [:model/Card {source-id :id} {:dataset_query (count-query)}
                   :model/Card {card-id :id} {:dataset_query          (count-query)
                                              :visualization_settings (gauge-viz (card-goal source-id))}]
      (t2/update! :model/Card :id source-id {:dataset_query (venues-by-tenant)})
      (mt/with-test-user :crowberto
        (is (= :no-error (update-card-status! card-id {:visualization_settings (assoc (gauge-viz (card-goal source-id))
                                                                                      :card.title "renamed")})))))))

(deftest model-goal-reference-test
  (mt/with-temp [:model/Card {model-id :id} {:type :model :dataset_query (count-query)}
                 :model/Card {card-id :id} {:dataset_query (count-query)}]
    (mt/with-test-user :crowberto
      (testing "a goal reading a model is refused even for an admin"
        (is (= 400 (save-card-status! {:visualization_settings (gauge-viz (card-goal model-id))})))
        (is (= 400 (update-card-status! card-id {:visualization_settings (gauge-viz (card-goal model-id))})))))
    (testing "the API says why"
      (is (= "A model can't be a goal."
             (mt/user-http-request :crowberto :put 400 (format "card/%d" card-id)
                                   {:visualization_settings (gauge-viz (card-goal model-id))}))))))

;;; --------------------------------------- Goals of a chart that a save touches ---------------------------------------

(defn- line-goal
  "Line chart settings with a goal line reading `goal`, drawn when `shown?`."
  [goal shown?]
  {:graph.goal_value goal :graph.show_goal shown?})

(defn- line-card
  "With-temp attributes of a line chart Card with `viz-settings`, and `more`."
  [viz-settings & {:as more}]
  (merge {:dataset_query (venues-count-measure) :display :line :visualization_settings viz-settings} more))

(defn- dashcard-row
  "With-temp attributes of a dashcard of the Card `card-id` on the Dashboard `dash-id`, with `more`."
  [dash-id card-id & {:as more}]
  (merge layout {:dashboard_id dash-id :card_id card-id} more))

(defn- series-row
  "With-temp attributes of the first series card `card-id` of the dashcard `dashcard-id`."
  [dashcard-id card-id]
  {:dashboardcard_id dashcard-id :card_id card-id :position 0})

(defn- sent
  "A dashcard as a dashboard save sends it: `more` on the layout and the id `id`."
  [id & {:as more}]
  (merge layout {:id id} more))

(defn- status!
  "The status of the `method` request of `user` to `url` with `body`."
  [user method url body]
  (:status (mt/user-http-request-full-response user method url body)))

(defn- save-status!
  "The status of `user` saving `dashcards`, and `tabs`, as the layout of the Dashboard with `dash-id`."
  ([user dash-id dashcards]
   (save-status! user dash-id dashcards []))
  ([user dash-id dashcards tabs]
   (status! user :put (format "dashboard/%d" dash-id) {:dashcards dashcards :tabs tabs})))

(deftest dashcard-goal-toggle-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [goal (card-goal goal-id)]
       (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                      :model/Dashboard     {dash-id :id}     {}
                      :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                           :visualization_settings
                                                                           (line-goal goal false))]
         (let [dashcard #(sent dashcard-id :card_id card-id :visualization_settings (line-goal goal %))]
           (testing "turning on a goal line that reads a card the user can't read"
             (is (= 403 (save-status! :rasta dash-id [(dashcard true)]))))
           (testing "moving the dashcard while its goal line stays off"
             (is (= 200 (save-status! :rasta dash-id [(assoc (dashcard false) :row 2)]))))
           (testing "renaming the dashcard while its goal line stays off"
             (is (= 200 (save-status! :rasta dash-id [(assoc-in (dashcard false)
                                                                [:visualization_settings :card.title]
                                                                "Renamed")]))))))))))

(deftest dashcard-draws-card-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [goal (card-goal goal-id)]
       (mt/with-temp [:model/Card          {hidden-card-id :id} (line-card (line-goal goal false))
                      :model/Card          {shown-card-id :id}  (line-card (line-goal goal true))
                      :model/Dashboard     {dash-id :id}        {}
                      :model/DashboardCard {hidden-id :id}      (dashcard-row dash-id hidden-card-id)
                      :model/DashboardCard {off-id :id}         (dashcard-row dash-id shown-card-id
                                                                              :row 4
                                                                              :visualization_settings
                                                                              {:graph.show_goal false})]
         (let [hidden (sent hidden-id :card_id hidden-card-id)
               off    (sent off-id :row 4 :card_id shown-card-id :visualization_settings {:graph.show_goal false})
               on     {:graph.show_goal true}]
           (testing "a dashcard setting that turns on its card's goal line"
             (is (= 403 (save-status! :rasta dash-id [(assoc hidden :visualization_settings on) off]))))
           (testing "the same dashcard sent without its card keeps the stored card"
             (is (= 403 (save-status! :rasta dash-id [(-> hidden (dissoc :card_id) (assoc :visualization_settings on))
                                                      off]))))
           (testing "clearing the settings of a dashcard that turns its card's goal line off"
             (is (= 403 (save-status! :rasta dash-id [hidden (assoc off :visualization_settings {})]))))
           (testing "a move that leaves the settings out keeps them"
             (is (= 200 (save-status! :rasta dash-id [hidden (-> off
                                                                 (dissoc :visualization_settings)
                                                                 (assoc :col 4))]))))))))))

(deftest card-display-draws-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [goal {:progress.goal (card-goal goal-id)}]
       (testing "a card on its own"
         (mt/with-temp [:model/Card {card-id :id} {:dataset_query          (count-query)
                                                   :display                :scalar
                                                   :visualization_settings goal}]
           (let [url (format "card/%d" card-id)]
             (testing "a display that draws a stored goal"
               (is (= 403 (status! :rasta :put url {:display "progress"})))
               (is (= 403 (status! :rasta :put url {:display "progress" :visualization_settings nil}))))
             (testing "an edit that leaves the goal undrawn"
               (is (= 200 (status! :rasta :put url {:name "Renamed"})))))))
       (testing "a display that draws a goal its dashcard stores, though another dashcard already shows it"
         (mt/with-temp [:model/Card          {card-id :id}  {:dataset_query (count-query) :display :scalar}
                        :model/Card          {shown-id :id} {:dataset_query          (count-query)
                                                             :display                :progress
                                                             :visualization_settings goal}
                        :model/Dashboard     {dash-id :id}  {}
                        :model/DashboardCard _              (dashcard-row dash-id card-id :visualization_settings goal)
                        :model/DashboardCard _              (dashcard-row dash-id shown-id :row 4)]
           (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:display "progress"})))))))))

(deftest card-draws-own-goals-first-time-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [gauge {:dataset_query          (count-query)
                  :display                :gauge
                  :visualization_settings (gauge-viz (card-goal goal-id))}]
       (testing "a card that was only a series card becomes a dashcard's card"
         (mt/with-temp [:model/Card                {plain-id :id}    (line-card {})
                        :model/Card                {carrier-id :id}  gauge
                        :model/Dashboard           {dash-id :id}     {}
                        :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id plain-id)
                        :model/DashboardCardSeries _                 (series-row dashcard-id carrier-id)]
           (let [save #(save-status! % dash-id [(sent dashcard-id :card_id plain-id :series [{:id carrier-id}])
                                                (sent -1 :row 4 :card_id carrier-id)])]
             (is (= 403 (save :rasta)))
             (is (not (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id carrier-id)))
             (is (= 200 (save :crowberto))))))
       (testing "the card of a visualizer dashcard becomes a plain dashcard's card"
         (let [visualizer {:visualization {:display "line" :settings {}}}]
           (mt/with-temp [:model/Card          {carrier-id :id}  gauge
                          :model/Dashboard     {dash-id :id}     {}
                          :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id carrier-id
                                                                               :visualization_settings visualizer)]
             (is (= 403 (save-status! :rasta dash-id [(sent dashcard-id
                                                            :card_id carrier-id
                                                            :visualization_settings visualizer)
                                                      (sent -1 :row 4 :card_id carrier-id)]))))))))))

(deftest archived-card-dashcard-goal-turned-on-test
  ;; the dashboard loads without the dashcards of an archived card, and a save replaces every dashcard
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal (card-goal goal-id) false)
                                                                      :archived true)
                    :model/Card          {plain-id :id}    (line-card {})
                    :model/Dashboard     {dash-id :id}     {}
                    :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id)
                    :model/DashboardCard {plain-dc :id}    (dashcard-row dash-id plain-id :row 4)]
       (let [plain (sent plain-dc :row 4 :card_id plain-id)]
         (testing "turning on the goal line of an archived card's dashcard, sent without its card"
           (is (= 403 (save-status! :rasta dash-id [plain (sent dashcard-id :row 2
                                                                :visualization_settings {:graph.show_goal true})])))
           (is (= {} (t2/select-one-fn :visualization_settings :model/DashboardCard :id dashcard-id))))
         (testing "moving that dashcard while its goal line stays off"
           (is (= 200 (save-status! :rasta dash-id [plain (sent dashcard-id :row 2)]))))
         (testing "a save that leaves it out, as the dashboard loads without it, deletes it"
           (is (= [plain-dc] (map :id (:dashcards (mt/user-http-request :rasta :get 200
                                                                        (format "dashboard/%d" dash-id))))))
           (is (= 200 (save-status! :rasta dash-id [plain])))
           (is (not (t2/exists? :model/DashboardCard :id dashcard-id)))))))))

(deftest dashboard-revert-draws-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [goal (card-goal goal-id)]
       (testing "a revert that turns a goal line back on"
         (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                        :model/Dashboard     {dash-id :id}     {}
                        :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                             :visualization_settings
                                                                             (line-goal goal true))]
           (let [shown (dashboard-snapshot dash-id)]
             (t2/update! :model/DashboardCard :id dashcard-id {:visualization_settings (line-goal goal false)})
             (let [hidden (dashboard-snapshot dash-id)]
               (t2/update! :model/DashboardCard :id dashcard-id {:row 3})
               (testing "a revert that only moves the dashcard back"
                 (is (= :no-error (revert-status! :rasta dash-id hidden))))
               (is (= 403 (revert-status! :rasta dash-id shown)))
               (is (= (line-goal goal false)
                      (t2/select-one-fn :visualization_settings :model/DashboardCard :id dashcard-id)))))))
       (testing "a revert that only moves a dashcard, on a dashboard that shows the goal"
         (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal goal true))
                        :model/Dashboard     {dash-id :id}     {}
                        :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id)]
           (let [serialized (dashboard-snapshot dash-id)]
             (t2/update! :model/DashboardCard :id dashcard-id {:row 3})
             (is (= :no-error (revert-status! :rasta dash-id serialized))))))))))

(deftest dashcard-id-of-another-dashboard-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card          {carrier-id :id}  (line-card (line-goal (card-goal goal-id) true))
                    :model/Card          {plain-id :id}    (line-card {})
                    :model/Dashboard     {other-id :id}    {}
                    :model/DashboardCard {foreign-id :id}  (dashcard-row other-id plain-id
                                                                         :visualization_settings
                                                                         {:graph.show_goal false})
                    :model/Dashboard     {dash-id :id}     {}
                    :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id plain-id)]
       (testing "a dashcard sent with the id of another dashboard's dashcard, which the save creates"
         (let [save #(save-status! % dash-id [(sent dashcard-id :card_id plain-id)
                                              (sent foreign-id :row 4 :card_id carrier-id)])]
           (is (= 403 (save :rasta)))
           (is (not (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id carrier-id)))
           (is (= 200 (save :crowberto)))))))))

(deftest revert-deleting-dashcard-tab-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal (card-goal goal-id) false))
                    :model/Dashboard     {dash-id :id}     {}
                    :model/DashboardTab  {old-tab :id}     {:dashboard_id dash-id :name "Old" :position 0}
                    :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id :dashboard_tab_id old-tab)]
       (let [serialized (dashboard-snapshot dash-id)
             new-tab    (t2/insert-returning-pk! :model/DashboardTab {:dashboard_id dash-id :name "New" :position 1})]
         (t2/update! :model/DashboardCard :id dashcard-id {:dashboard_tab_id new-tab})
         (testing "a revert that deletes the tab of a dashcard, so it creates the dashcard anew"
           (is (= 403 (revert-status! :rasta dash-id serialized)))
           (is (t2/exists? :model/DashboardTab :id new-tab))
           (is (= new-tab (t2/select-one-fn :dashboard_tab_id :model/DashboardCard :id dashcard-id)))
           (is (= :no-error (revert-status! :crowberto dash-id serialized)))))))))

(deftest dashcard-on-deleted-tab-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal (card-goal goal-id) true))
                    :model/Dashboard     {dash-id :id}     {}
                    :model/DashboardTab  {tab-id :id}      {:dashboard_id dash-id :name "Tab" :position 0}
                    :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                         :dashboard_tab_id tab-id
                                                                         :visualization_settings
                                                                         {:graph.show_goal false})]
       (let [replace-tab #(save-status! % dash-id
                                        [(sent dashcard-id :dashboard_tab_id -1 :card_id card-id)]
                                        [{:id -1 :name "New tab"}])]
         (testing "a dashcard whose tab the save deletes is created from the request"
           (is (= 403 (replace-tab :rasta)))
           (is (= 200 (replace-tab :crowberto)))))))))

(deftest measure-goal-turned-on-test
  (mt/with-temp [:model/Measure {measure-id :id} {:name       "Venue count"
                                                  :table_id   (mt/id :venues)
                                                  :definition (venues-count-measure)}]
    (let [goal {:id measure-id :type "measure" :column "count"}]
      (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                     :model/Dashboard     {dash-id :id}     {}
                     :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                          :visualization_settings
                                                                          (line-goal goal false))]
        (let [turn-on #(save-status! :rasta dash-id [(sent dashcard-id
                                                           :card_id card-id
                                                           :visualization_settings (line-goal goal true))])]
          (testing "a measure on a table the user can't query"
            (mt/with-perm-for-group-and-table! (perms/all-users-group) (mt/id :venues) :perms/create-queries :no
              (is (= 403 (turn-on)))))
          (testing "a measure on a table the user can query"
            (is (= 200 (turn-on)))))))))

(deftest goal-turned-on-source-rules-test
  ;; `with-temp` deletes the card when its body returns
  (let [deleted-id (mt/with-temp [:model/Card {id :id} {:dataset_query (count-query)}] id)]
    (mt/with-temp [:model/Card {variable-id :id} {:dataset_query (venues-by-tenant)}
                   :model/Card {model-id :id}    {:type :model :dataset_query (count-query)}
                   :model/Card {trashed-id :id}  {:dataset_query (count-query) :archived true}]
      (doseq [[kind source added] [["with variables" variable-id 400]
                                   ["a model"        model-id    400]
                                   ["deleted"        deleted-id  404]
                                   ["in the trash"   trashed-id  200]]]
        (testing (str "a source " kind)
          (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                         :model/Dashboard     {dash-id :id}     {}
                         :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                              :visualization_settings
                                                                              (line-goal (card-goal source) false))]
            (let [save #(save-status! :rasta dash-id [(sent dashcard-id :card_id card-id :visualization_settings %)])]
              (testing "turning on a stored goal"
                (is (= 200 (save (line-goal (card-goal source) true)))))
              (testing "adding a goal on another column of the source"
                (is (= added (save (line-goal (card-goal source "sum") true))))))))))))

(deftest card-revert-draws-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card {card-id :id} (line-card (line-goal (card-goal goal-id) true))]
       (let [serialized (card-snapshot card-id)]
         (t2/update! :model/Card :id card-id {:visualization_settings (line-goal (card-goal goal-id) false)})
         (is (= 403 (card-revert-status! :rasta card-id serialized)))
         (is (= :no-error (card-revert-status! :crowberto card-id serialized))))))))

(deftest card-update-check-draws-goal-test
  ;; the agent and MCP updates of a card run this check
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card card {:dataset_query          (count-query)
                                      :display                :scalar
                                      :visualization_settings {:progress.goal (card-goal goal-id)}}]
       (let [check-status #(mt/with-test-user %1
                             (status-of (fn [] (card/check-updated-goal-references [[card %2]]))))]
         (is (= 403 (check-status :rasta {:display :progress})))
         (is (= :no-error (check-status :rasta {:name "Renamed"}))))))))

(deftest card-moved-onto-dashboard-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [gauge {:dataset_query          (count-query)
                  :display                :gauge
                  :visualization_settings (gauge-viz (card-goal goal-id))}]
       (testing "moving a card whose goal the user can't read onto a dashboard"
         (mt/with-temp [:model/Dashboard {dash-id :id} {}
                        :model/Card      {card-id :id} gauge]
           (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:dashboard_id dash-id})))
           (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:dashboard_id           dash-id
                                                                       :visualization_settings nil})))
           (is (nil? (t2/select-one-fn :dashboard_id :model/Card :id card-id)))))
       (testing "moving it onto a dashboard that doesn't exist changes nothing"
         (mt/with-temp [:model/Card {card-id :id} gauge]
           (is (not= 200 (status! :rasta :put (format "card/%d" card-id) {:dashboard_id Integer/MAX_VALUE})))
           (is (nil? (t2/select-one-fn :dashboard_id :model/Card :id card-id)))))))))

(deftest cardless-dashcard-series-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [goal (card-goal goal-id)]
       (testing "a new dashcard without a card that turns on the goal line of its series card"
         (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal goal false))
                        :model/Dashboard     {dash-id :id}     {}
                        :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id)]
           (let [save #(save-status! % dash-id [(sent dashcard-id :card_id card-id)
                                                (sent -1 :row 4 :card_id nil :series [{:id card-id}]
                                                      :visualization_settings {:graph.show_goal true})])]
             (is (= 403 (save :rasta)))
             (is (= 200 (save :crowberto))))))
       (testing "a display change of a card that is the series of a dashcard without a card"
         (mt/with-temp [:model/Card                {card-id :id}     (line-card {:graph.goal_value goal}
                                                                                :display :table)
                        :model/Dashboard           {dash-id :id}     {}
                        :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id nil
                                                                                   :visualization_settings
                                                                                   {:graph.show_goal true})
                        :model/DashboardCardSeries _                 (series-row dashcard-id card-id)]
           (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:display "line"})))))
       (testing "a display change of a card that is the series of a dashcard with a card, which draws no goal of it"
         (mt/with-temp [:model/Card                {card-id :id}     (line-card {} :display :table)
                        :model/Card                {plain-id :id}    (line-card {})
                        :model/Dashboard           {dash-id :id}     {}
                        :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id plain-id
                                                                                   :visualization_settings
                                                                                   (line-goal goal true))
                        :model/DashboardCardSeries _                 (series-row dashcard-id card-id)]
           (is (= 200 (status! :rasta :put (format "card/%d" card-id) {:display "line"})))))
       (testing "a revert that turns on the goal line of a dashcard without a card"
         (mt/with-temp [:model/Card                {card-id :id}     (line-card {})
                        :model/Dashboard           {dash-id :id}     {}
                        :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id nil
                                                                                   :visualization_settings
                                                                                   (line-goal goal true))
                        :model/DashboardCardSeries _                 (series-row dashcard-id card-id)]
           (let [shown (dashboard-snapshot dash-id)]
             (t2/update! :model/DashboardCard :id dashcard-id {:visualization_settings (line-goal goal false)})
             (is (= 403 (revert-status! :rasta dash-id shown))))))))))

(deftest created-dashboard-places-goal-card-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-model-cleanup [:model/Dashboard]
       (mt/with-temp [:model/Card {card-id :id} (line-card (line-goal (card-goal goal-id) false))]
         (testing "creating a dashboard with a card whose goal the user can't read"
           (is (= 403 (mt/with-test-user :rasta
                        (status-of #(dashboards.write/create-dashboard!
                                     {:name      "Dashboard with a hidden goal"
                                      :dashcards [(merge layout {:card_id card-id})]})))))
           (is (not (t2/exists? :model/Dashboard :name "Dashboard with a hidden goal"))))
         (testing "saving a transient dashboard with that card"
           (mt/user-http-request :rasta :post 403 "dashboard/save"
                                 {:name      "Transient dashboard with a hidden goal"
                                  :dashcards [(merge layout {:card {:id card-id}})]})
           (is (not (t2/exists? :model/Dashboard :name "Transient dashboard with a hidden goal")))))))))

(deftest dashcard-card-swap-without-series-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card                {series-id :id}   (line-card (line-goal (card-goal goal-id) true))
                    :model/Card                {a-id :id}        (line-card {})
                    :model/Card                {b-id :id}        (line-card {})
                    :model/Dashboard           {dash-id :id}     {}
                    :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id a-id)
                    :model/DashboardCardSeries _                 (series-row dashcard-id series-id)]
       (testing "changing the card of a dashcard without sending its series, which the save removes"
         (is (= 200 (save-status! :rasta dash-id [(sent dashcard-id :card_id b-id)])))
         (is (= b-id (t2/select-one-fn :card_id :model/DashboardCard :id dashcard-id)))
         (is (not (t2/exists? :model/DashboardCardSeries :dashboardcard_id dashcard-id))))))))

(deftest card-copy-on-private-dashboard-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (let [goal (card-goal goal-id)]
       (mt/with-temp [:model/Card      {source-id :id} (line-card (line-goal goal false))
                      :model/Dashboard {dash-id :id}   {}]
         (mt/with-model-cleanup [:model/Card]
           (let [copy! (fn [viz-settings & {:as more}]
                         (status! :rasta :post "card" (merge {:name                   "Copy"
                                                              :display                "line"
                                                              :dataset_query          (count-query)
                                                              :visualization_settings viz-settings
                                                              :source_card_id         source-id}
                                                             more)))]
             (testing "a copy that turns on a hidden goal of its source"
               (is (= 403 (copy! (line-goal goal true)))))
             (testing "a copy that keeps the goals of its source as they are"
               (is (= 200 (copy! (line-goal goal false)))))
             (testing "the same copy as a question of a private dashboard, which shows it on a new dashcard"
               (is (= 403 (copy! (line-goal goal false) :dashboard_id dash-id)))))))))))

(deftest card-edit-reads-no-dashcard-test
  (testing "an edit that keeps the display and the goal settings reads no dashcard"
    (mt/with-temp [:model/Card          {card-id :id} (line-card {})
                   :model/Dashboard     {dash-id :id} {}
                   :model/DashboardCard _             (dashcard-row dash-id card-id)]
      (let [reads    (atom 0)
            original (mt/original-fn #'queries.db/dashcards-showing-cards)
            body     (-> (mt/user-http-request :rasta :get 200 (format "card/%d" card-id))
                         (select-keys [:name :description :display :visualization_settings :dataset_query
                                       :collection_id :parameters])
                         (assoc :name "Renamed"))]
        (mt/with-dynamic-fn-redefs [queries.db/dashcards-showing-cards
                                    (fn [card-ids] (swap! reads inc) (original card-ids))]
          (is (= 200 (status! :rasta :put (format "card/%d" card-id) body)))
          (is (zero? @reads))
          (testing "and a display change reads them once"
            (is (= 200 (status! :rasta :put (format "card/%d" card-id) (assoc body :display "area"))))
            (is (= 1 @reads))))))))

(deftest goal-check-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/Card :model/DashboardCard]
    (mt/with-temp [:model/Dashboard dashboard {}]
      (let [new-card! #(t2/insert-returning-instance! :model/Card
                                                      (line-card % :name "Card" :creator_id (mt/user->id :rasta)))
            ;; `n` cards on the dashboard, each with a goal on its own readable source card, shown when `shown?`
            setup!    (fn [n shown?]
                        (let [cards (mapv (fn [_] (new-card! (line-goal (card-goal (:id (new-card! {}))) shown?)))
                                          (range n))]
                          [cards (mapv #(t2/insert-returning-instance! :model/DashboardCard
                                                                       (dashcard-row (:id dashboard) (:id %)))
                                       cards)]))
            checks    {"placing cards on a dashboard"
                       [true (fn [cards _dashcards]
                               (dashboard-card/check-goal-references [] (mapv #(hash-map :card_id (:id %)) cards)))]
                       "turning on goal lines of dashcards"
                       [false (fn [_cards dashcards]
                                (dashboard-card/check-goal-references
                                 dashcards
                                 (mapv #(assoc % :visualization_settings {:graph.show_goal true}) dashcards)))]
                       "changing the display of cards on a dashboard"
                       [true (fn [cards _dashcards]
                               (card/check-updated-goal-references (mapv #(vector % {:display :area}) cards)))]}]
        (doseq [user [:crowberto :rasta]
                [description [shown? check!]] checks]
          (testing (str user ": " description)
            (let [counted (fn [n]
                            (let [[cards dashcards] (setup! n shown?)]
                              (mt/with-test-user user
                                (events.tu/statement-count! #(check! cards dashcards)))))]
              ;; not compared: a first call also fills caches that later calls read
              (counted 1)
              (is (= (counted 2) (counted 6))))))))))
