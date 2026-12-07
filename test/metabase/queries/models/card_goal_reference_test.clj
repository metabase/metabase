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

(deftest reverted-dashcard-goal-reference-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card      {card-id :id} {:dataset_query (count-query)}
                    :model/Dashboard {dash-id :id} {}]
       (let [goal-dashcard #(merge layout {:dashboard_id           dash-id
                                           :card_id                card-id
                                           :visualization_settings (gauge-viz (card-goal goal-id))})
             snapshot      #(revisions/snapshot :model/Dashboard (t2/select-one :model/Dashboard :id dash-id))
             revert-status (fn [serialized]
                             (mt/with-test-user :rasta
                               (status-of #(revision/revert-to-revision! :model/Dashboard dash-id
                                                                         (mt/user->id :rasta) serialized))))]
         (testing "restoring a dashcard whose goal another dashcard still carries is refused"
           (let [restored-id (t2/insert-returning-pk! :model/DashboardCard (goal-dashcard))
                 _           (t2/insert! :model/DashboardCard (goal-dashcard))
                 serialized  (snapshot)]
             (t2/delete! :model/DashboardCard :id restored-id)
             (is (= 403 (revert-status serialized)))))
         (testing "restoring a goal no longer on the dashboard is refused"
           (t2/delete! :model/DashboardCard :dashboard_id dash-id)
           (t2/insert! :model/DashboardCard (goal-dashcard))
           (let [serialized (snapshot)]
             (t2/delete! :model/DashboardCard :dashboard_id dash-id)
             (is (= 403 (revert-status serialized))))))))))

(deftest reverted-card-goal-reference-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card {card-id :id} {:dataset_query (count-query)}]
       (let [snapshot      #(revisions/snapshot :model/Card (t2/select-one :model/Card :id card-id))
             ;; the revert endpoint runs the update check of the card against the snapshot
             revert-status (fn [serialized]
                             (mt/with-test-user :rasta
                               (status-of #(do (api/update-check (t2/select-one :model/Card :id card-id) serialized)
                                               (revision/revert-to-revision! :model/Card card-id
                                                                             (mt/user->id :rasta) serialized)))))]
         ;; a plain update runs no goal check, so these set up revisions the user couldn't save
         (t2/update! :model/Card :id card-id {:visualization_settings (gauge-viz (card-goal goal-id))})
         (let [serialized (snapshot)]
           (testing "restoring a goal the card still carries succeeds, since it isn't new"
             (is (= :no-error (revert-status serialized))))
           (testing "restoring a goal the user can't read, which the card no longer carries, is refused"
             (t2/update! :model/Card :id card-id {:visualization_settings {}})
             (is (= 403 (revert-status serialized)))))))))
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
     (mt/with-temp [:model/Card {carrier-id :id} {:dataset_query          (count-query)
                                                  :visualization_settings (gauge-viz (card-goal goal-id))}
                    :model/Card {plain-id :id}   {:dataset_query (count-query)}]
       (doseq [[sharing dashboard-props expected] [["public"   {:public_uuid (str (random-uuid))} 403]
                                                   ["embedded" {:enable_embedding true}          403]
                                                   ["private"  {}                                403]]]
         (mt/with-temp [:model/Dashboard     {dash-id :id}     dashboard-props
                        :model/DashboardCard {dashcard-id :id} (merge layout {:dashboard_id dash-id :card_id plain-id})]
           (let [plain (merge layout {:id dashcard-id :card_id plain-id})]
             (testing (str sharing ": placing the card")
               (mt/user-http-request :rasta :put expected (format "dashboard/%d" dash-id)
                                     {:dashcards [plain (merge layout {:id -1 :card_id carrier-id})]
                                      :tabs      []}))
             (testing (str sharing ": adding it as a series")
               (mt/user-http-request :rasta :put expected (format "dashboard/%d" dash-id)
                                     {:dashcards [(assoc plain :series [{:id carrier-id}])]
                                      :tabs      []})))))))))

(deftest newly-exposed-series-as-ids-test
  (testing "series given as bare ids, as a revision revert passes them, are checked like series maps"
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Card {carrier-id :id} {:dataset_query          (count-query)
                                                    :visualization_settings (gauge-viz (card-goal goal-id))}
                      :model/Card {plain-id :id}   {:dataset_query (count-query)}]
         (mt/with-test-user :rasta
           (is (= 403 (status-of #(queries/check-newly-exposed-dashcards-goal-permissions!
                                   {:public_uuid (str (random-uuid))}
                                   [{:card_id plain-id :series []}]
                                   [{:card_id plain-id :series [carrier-id]}]))))
           (testing "and a dashcard that keeps a card as a series is grandfathered"
             (is (= :no-error (status-of #(queries/check-newly-exposed-dashcards-goal-permissions!
                                           {:public_uuid (str (random-uuid))}
                                           [{:id 1 :card_id plain-id :series [carrier-id]}]
                                           [{:id 1 :card_id plain-id :series [carrier-id]}])))))))))))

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

(defn- revert-status!
  "The status of `user` reverting the Dashboard with `dash-id` to `serialized`."
  [user dash-id serialized]
  (mt/with-test-user user
    (status-of #(revision/revert-to-revision! :model/Dashboard dash-id (mt/user->id user) serialized))))

(defn- dashboard-snapshot [dash-id]
  (revisions/snapshot :model/Dashboard (t2/select-one :model/Dashboard :id dash-id)))

(defn- dashcard-goal-values
  "What the public goal-values route of the dashcard returns for `card-id`."
  [uuid dashcard-id card-id]
  (client/client :get 202 (format "public/dashboard/%s/dashcard/%d/card/%d/goal-values" uuid dashcard-id card-id)))

(defn- card-goal-values
  "What the public goal-values route of the Card with public `uuid` returns."
  [uuid]
  (client/client :get 202 (str "public/card/" uuid "/goal-values")))

(defn- public-dashboard []
  {:public_uuid (str (random-uuid))})

(deftest dashcard-goal-toggle-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal (card-goal goal-id)]
         (doseq [[sharing dashboard-props] [["public"   (public-dashboard)]
                                            ["embedded" {:enable_embedding true}]
                                            ["private"  {}]]]
           (testing sharing
             (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                            :model/Dashboard     {dash-id :id
                                                  uuid    :public_uuid} dashboard-props
                            :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                                 :visualization_settings
                                                                                 (line-goal goal false))]
               (let [dashcard #(sent dashcard-id :card_id card-id :visualization_settings (line-goal goal %))]
                 (testing "turning on a goal line that reads a card the user can't read"
                   (is (= 403 (save-status! :rasta dash-id [(dashcard true)])))
                   (when uuid
                     (is (= {} (dashcard-goal-values uuid dashcard-id card-id)))))
                 (testing "moving the dashcard while its goal line stays off"
                   (is (= 200 (save-status! :rasta dash-id [(assoc (dashcard false) :row 2)]))))
                 (testing "renaming the dashcard while its goal line stays off"
                   (is (= 200 (save-status! :rasta dash-id [(assoc-in (dashcard false)
                                                                      [:visualization_settings :card.title]
                                                                      "Renamed")]))))
                 (testing "a user who can read the card"
                   (is (= 200 (save-status! :crowberto dash-id [(dashcard true)])))))))))))))

(deftest dashcard-draws-card-goal-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal (card-goal goal-id)]
         (mt/with-temp [:model/Card          {hidden-card-id :id} (line-card (line-goal goal false))
                        :model/Card          {shown-card-id :id}  (line-card (line-goal goal true))
                        :model/Dashboard     {dash-id :id
                                              uuid    :public_uuid} (public-dashboard)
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
               (is (= 403 (save-status! :rasta dash-id [hidden (assoc off :visualization_settings nil)])))
               (is (= {} (dashcard-goal-values uuid off-id shown-card-id))))
             (testing "a move that leaves the settings out keeps them"
               (is (= 200 (save-status! :rasta dash-id [hidden (-> off
                                                                   (dissoc :visualization_settings)
                                                                   (assoc :col 4))]))))
             (testing "a user who can read the card"
               (is (= 200 (save-status! :crowberto dash-id [(assoc hidden :visualization_settings on) off])))))))))))

(deftest card-display-draws-goal-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal {:progress.goal (card-goal goal-id)}]
         (testing "on a public card"
           (mt/with-temp [:model/Card {card-id :id
                                       uuid    :public_uuid} {:dataset_query          (count-query)
                                                              :display                :scalar
                                                              :public_uuid            (str (random-uuid))
                                                              :visualization_settings goal}]
             (let [url (format "card/%d" card-id)]
               (testing "a display that draws a stored goal"
                 (is (= 403 (status! :rasta :put url {:display "progress"})))
                 (is (= 403 (status! :rasta :put url {:display "progress" :visualization_settings nil})))
                 (is (= {} (card-goal-values uuid))))
               (testing "an edit that leaves the goal undrawn"
                 (is (= 200 (status! :rasta :put url {:name "Renamed"}))))
               (testing "a user who can read the goal's card"
                 (is (= 200 (status! :crowberto :put url {:display "progress"})))))))
         (doseq [[sharing dashboard-props] [["public" (public-dashboard)]
                                            ["archived public" (assoc (public-dashboard) :archived true)]
                                            ["private" {}]]]
           (testing (str "on a " sharing " dashboard")
             (mt/with-temp [:model/Card          {card-id :id}     {:dataset_query (count-query) :display :scalar}
                            :model/Card          {shown-id :id}    {:dataset_query          (count-query)
                                                                    :display                :progress
                                                                    :visualization_settings goal}
                            :model/Dashboard     {dash-id :id
                                                  uuid    :public_uuid} dashboard-props
                            :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                                 :visualization_settings goal)
                            :model/DashboardCard _                 (dashcard-row dash-id shown-id :row 4)]
               (let [url (format "card/%d" card-id)]
                 (testing "a display that draws a goal its dashcard stores, though another dashcard already shows it"
                   (is (= 403 (status! :rasta :put url {:display "progress"})))
                   (when (and uuid (not (:archived dashboard-props)))
                     (is (= {} (dashcard-goal-values uuid dashcard-id card-id)))))
                 (testing "a user who can read the goal's card"
                   (is (= 200 (status! :crowberto :put url {:display "progress"})))))))))))))

(deftest card-draws-own-goals-first-time-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [gauge {:dataset_query          (count-query)
                    :display                :gauge
                    :visualization_settings (gauge-viz (card-goal goal-id))}]
         (testing "a card that was only a series card becomes a dashcard's card"
           (mt/with-temp [:model/Card                {plain-id :id}    (line-card {})
                          :model/Card                {carrier-id :id}  gauge
                          :model/Dashboard           {dash-id :id
                                                      uuid    :public_uuid} (public-dashboard)
                          :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id plain-id)
                          :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                        :card_id          carrier-id
                                                                        :position         0}]
             (let [save #(save-status! % dash-id [(sent dashcard-id :card_id plain-id :series [{:id carrier-id}])
                                                  (sent -1 :row 4 :card_id carrier-id)])]
               (is (= 403 (save :rasta)))
               (is (not (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id carrier-id)))
               (is (= {} (dashcard-goal-values uuid dashcard-id plain-id)))
               (is (= 200 (save :crowberto))))))
         (testing "the card of a visualizer dashcard becomes a plain dashcard's card"
           (let [visualizer {:visualization {:display "line" :settings {}}}]
             (mt/with-temp [:model/Card          {carrier-id :id}  gauge
                            :model/Dashboard     {dash-id :id}     (public-dashboard)
                            :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id carrier-id
                                                                                 :visualization_settings visualizer)]
               (let [save #(save-status! % dash-id [(sent dashcard-id
                                                          :card_id carrier-id
                                                          :visualization_settings visualizer)
                                                    (sent -1 :row 4 :card_id carrier-id)])]
                 (is (= 403 (save :rasta)))
                 (is (= 200 (save :crowberto))))))))))))

(deftest dashboard-revert-draws-goal-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal (card-goal goal-id)]
         (testing "a revert that turns a goal line back on"
           (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                          :model/Dashboard     {dash-id :id}     (public-dashboard)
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
                 (is (= :no-error (revert-status! :crowberto dash-id shown)))))))
         (testing "a revert that only moves a dashcard, on a dashboard that shows the goal"
           (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal goal true))
                          :model/Dashboard     {dash-id :id}     (public-dashboard)
                          :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id)]
             (let [serialized (dashboard-snapshot dash-id)]
               (t2/update! :model/DashboardCard :id dashcard-id {:row 3})
               (is (= :no-error (revert-status! :rasta dash-id serialized)))))))))))

(deftest archived-card-dashcard-goal-turned-on-test
  ;; the dashboard isn't loaded with the dashcards of an archived card, so a save names them without their card
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal (card-goal goal-id) false)
                                                                        :archived true)
                      :model/Dashboard     {dash-id :id}     (public-dashboard)
                      :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id)]
         (testing "moving that dashcard while its goal line stays off"
           (is (= 200 (save-status! :rasta dash-id [(sent dashcard-id :row 2)]))))
         (testing "turning on the goal line of an archived card"
           (let [on (sent dashcard-id :row 2 :visualization_settings {:graph.show_goal true})]
             (is (= 403 (save-status! :rasta dash-id [on])))
             (is (= 200 (save-status! :crowberto dash-id [on])))))
         (testing "a revert removes the dashcard of an archived card that isn't a dashboard question"
           (let [serialized (dashboard-snapshot dash-id)]
             (is (= :no-error (revert-status! :rasta dash-id serialized)))
             (is (not (t2/exists? :model/DashboardCard :id dashcard-id))))))))))

(deftest archived-card-dashcard-with-series-moved-test
  ;; the save names the dashcard of an archived card without its card, and sends its series
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card                {card-id :id}     (line-card (line-goal (card-goal goal-id) false)
                                                                            :archived true)
                    :model/Card                {series-id :id}   (line-card {})
                    :model/Dashboard           {dash-id :id}     {}
                    :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id card-id)
                    :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                  :card_id          series-id
                                                                  :position         0}]
       (testing "moving the dashcard with the series it has"
         (is (= 200 (save-status! :rasta dash-id [(sent dashcard-id :row 2 :series [{:id series-id}])]))))))))

(deftest archived-card-goal-covers-only-its-dashcard-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal (card-goal goal-id)]
         (mt/with-temp [:model/Card          {archived-id :id}  (line-card (line-goal goal true) :archived true)
                        :model/Card          {hidden-id :id}    (line-card (line-goal goal false))
                        :model/Card          {shown-id :id}     (line-card (line-goal goal true))
                        :model/Card          {plain-id :id}     (line-card {})
                        :model/Dashboard     {dash-id :id
                                              uuid    :public_uuid} (public-dashboard)
                        :model/DashboardCard {archived-dc :id}  (dashcard-row dash-id archived-id)
                        :model/DashboardCard {hidden-dc :id}    (dashcard-row dash-id hidden-id :row 4)
                        :model/DashboardCard {plain-dc :id}     (dashcard-row dash-id plain-id :row 8)]
           (let [archived  (sent archived-dc)
                 hidden    (sent hidden-dc :row 4 :card_id hidden-id)
                 hidden-on (assoc hidden :visualization_settings {:graph.show_goal true})
                 plain     (sent plain-dc :row 8 :card_id plain-id)
                 series!   (fn [card-id]
                             (t2/delete! :model/DashboardCardSeries :dashboardcard_id plain-dc)
                             (when card-id
                               (t2/insert! :model/DashboardCardSeries
                                           {:dashboardcard_id plain-dc :card_id card-id :position 0})))]
             (testing "turning on a goal line next to the dashcard of an archived card with the same goal"
               (is (= 403 (save-status! :rasta dash-id [archived hidden-on plain])))
               (is (= {} (dashcard-goal-values uuid hidden-dc hidden-id)))
               (is (= 200 (save-status! :crowberto dash-id [archived hidden-on plain])))
               (t2/update! :model/DashboardCard :id hidden-dc {:visualization_settings {}}))
             (testing "when the archived card is known through a series row"
               (series! archived-id)
               (is (= 403 (save-status! :rasta dash-id [archived hidden-on (assoc plain :series [{:id archived-id}])])))
               (series! nil))
             (testing "pointing the dashcard of an archived card at a card that shows the goal"
               (series! shown-id)
               (is (= 403 (save-status! :rasta dash-id [(assoc archived :card_id shown-id)
                                                        hidden
                                                        (assoc plain :series [{:id shown-id}])])))
               (testing "by a revert"
                 (t2/update! :model/DashboardCard :id archived-dc {:card_id shown-id})
                 (let [serialized (dashboard-snapshot dash-id)]
                   (t2/update! :model/DashboardCard :id archived-dc {:card_id archived-id})
                   (is (= 403 (revert-status! :rasta dash-id serialized)))
                   (is (= :no-error (revert-status! :crowberto dash-id serialized)))
                   (t2/update! :model/DashboardCard :id archived-dc {:card_id archived-id})))
               (series! nil))
             (testing "a revert that turns the goal line on next to the dashcard of an archived card"
               (t2/update! :model/DashboardCard :id hidden-dc {:visualization_settings {:graph.show_goal true}})
               (let [serialized (dashboard-snapshot dash-id)]
                 (t2/update! :model/DashboardCard :id hidden-dc {:visualization_settings {} :row 6})
                 (is (= 403 (revert-status! :rasta dash-id serialized)))
                 (testing "a revert that only moves a dashcard back"
                   (t2/update! :model/DashboardCard :id hidden-dc {:visualization_settings {:graph.show_goal true}})
                   (is (= :no-error (revert-status! :rasta dash-id serialized)))))))))))))

(deftest archived-dashboard-question-dashcard-goal-test
  ;; the dashboard isn't loaded with the dashcard of a question archived on its own, so the check reads it by id
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Dashboard     {dash-id :id}     (public-dashboard)
                      :model/Card          {question-id :id} (line-card {} :dashboard_id dash-id)
                      :model/Card          {hidden-id :id}   (line-card (line-goal (card-goal goal-id) false))
                      :model/DashboardCard {question-dc :id} (dashcard-row dash-id question-id)
                      :model/DashboardCard {hidden-dc :id}   (dashcard-row dash-id hidden-id :row 4)]
         (t2/update! :model/Card :id question-id {:archived true :archived_directly true})
         (let [hidden (sent hidden-dc :row 4 :card_id hidden-id)]
           (testing "with the goal line turned on on the other dashcard"
             (let [dashcards [(sent question-dc :card_id question-id)
                              (assoc hidden :visualization_settings {:graph.show_goal true})]]
               (is (= 403 (save-status! :rasta dash-id dashcards)))
               (is (= 200 (save-status! :crowberto dash-id dashcards)))))
           (testing "the question's dashcard sent unchanged"
             (is (= 200 (save-status! :rasta dash-id [(sent question-dc) hidden]))))))))))

(deftest dashcard-id-of-another-dashboard-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Card                {carrier-id :id}  (line-card (line-goal (card-goal goal-id) true))
                      :model/Card                {plain-id :id}    (line-card {})
                      :model/Dashboard           {other-id :id}    {}
                      :model/DashboardCard       {foreign-id :id}  (dashcard-row other-id plain-id
                                                                                 :visualization_settings
                                                                                 {:graph.show_goal false})
                      :model/Dashboard           {dash-id :id
                                                  uuid    :public_uuid} (public-dashboard)
                      :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id plain-id)
                      :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                    :card_id          carrier-id
                                                                    :position         0}]
         (let [save #(save-status! % dash-id [(sent dashcard-id :card_id plain-id :series [{:id carrier-id}])
                                              (sent foreign-id :row 4 :card_id carrier-id)])]
           (is (= 403 (save :rasta)))
           (is (not (t2/exists? :model/DashboardCard :dashboard_id dash-id :card_id carrier-id)))
           (is (= {} (dashcard-goal-values uuid dashcard-id plain-id)))
           (is (= 200 (save :crowberto)))))))))

(deftest revert-deleting-dashcard-tab-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card         {card-id :id}     (line-card (line-goal (card-goal goal-id) false))
                    :model/Dashboard    {dash-id :id}     {}
                    :model/DashboardTab {old-tab :id}     {:dashboard_id dash-id :name "Old" :position 0}
                    :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id :dashboard_tab_id old-tab)]
       (let [serialized (dashboard-snapshot dash-id)
             new-tab    (t2/insert-returning-pk! :model/DashboardTab {:dashboard_id dash-id :name "New" :position 1})]
         (t2/update! :model/DashboardCard :id dashcard-id {:dashboard_tab_id new-tab})
         (testing "a revert that deletes the tab of a dashcard, so it creates the dashcard anew"
           (is (= 403 (revert-status! :rasta dash-id serialized)))
           (is (= :no-error (revert-status! :crowberto dash-id serialized)))))))))

(deftest dashcard-on-deleted-tab-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (mt/with-temp [:model/Card                {card-id :id}     (line-card (line-goal (card-goal goal-id) true))
                      :model/Card                {series-id :id}   (line-card (line-goal (card-goal goal-id) true))
                      :model/Dashboard           {dash-id :id
                                                  uuid    :public_uuid} (public-dashboard)
                      :model/DashboardTab        {tab-id :id}      {:dashboard_id dash-id :name "Tab" :position 0}
                      :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id card-id
                                                                                 :dashboard_tab_id tab-id
                                                                                 :visualization_settings
                                                                                 {:graph.show_goal false})
                      :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                    :card_id          series-id
                                                                    :position         0}]
         (let [replace-tab #(save-status! %1 dash-id
                                          [(sent dashcard-id :dashboard_tab_id -1 :card_id %2)]
                                          [{:id -1 :name "New tab"}])]
           (testing "a dashcard whose tab the save deletes is created from the request"
             (is (= 403 (replace-tab :rasta card-id)))
             (is (= 403 (replace-tab :rasta series-id)))
             (is (= {} (dashcard-goal-values uuid dashcard-id card-id))))
           (testing "a user who can read the goal's card"
             (is (= 200 (replace-tab :crowberto card-id))))))))))

(deftest measure-goal-turned-on-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (mt/with-temp [:model/Measure {measure-id :id} {:name       "Venue count"
                                                    :table_id   (mt/id :venues)
                                                    :definition (venues-count-measure)}]
      (let [goal {:id measure-id :type "measure" :column "count"}]
        (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                       :model/Dashboard     {dash-id :id
                                             uuid    :public_uuid} (public-dashboard)
                       :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                            :visualization_settings
                                                                            (line-goal goal false))]
          (let [turn-on #(save-status! :rasta dash-id [(sent dashcard-id
                                                             :card_id card-id
                                                             :visualization_settings (line-goal goal true))])]
            (testing "a measure on a table the user can't query"
              (mt/with-perm-for-group-and-table! (perms/all-users-group) (mt/id :venues) :perms/create-queries :no
                (is (= 403 (turn-on))))
              (is (= {} (dashcard-goal-values uuid dashcard-id card-id))))
            (testing "a measure on a table the user can query"
              (is (= 200 (turn-on))))))))))

(deftest goal-turned-on-source-rules-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    ;; `with-temp` deletes the card when its body returns
    (let [deleted-id (mt/with-temp [:model/Card {id :id} {:dataset_query (count-query)}] id)]
      (mt/with-temp [:model/Card {variable-id :id} {:dataset_query (venues-by-tenant)}
                     :model/Card {model-id :id}    {:type :model :dataset_query (count-query)}
                     :model/Card {trashed-id :id}  {:dataset_query (count-query) :archived true}]
        (doseq [[source turned-on added route] [[variable-id 200 400 {:status "failed" :error_type "has-parameters"}]
                                                [model-id    200 400 {:status "failed"}]
                                                [deleted-id  200 404 nil]
                                                [trashed-id  200 200 nil]]]
          (testing (str "source " source)
            (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                           :model/Dashboard     {dash-id :id
                                                 uuid    :public_uuid} (public-dashboard)
                           :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                                :visualization_settings
                                                                                (line-goal (card-goal source) false))]
              (let [save #(save-status! :rasta dash-id [(sent dashcard-id :card_id card-id :visualization_settings %)])]
                (testing "turning on a stored goal"
                  (is (= turned-on (save (line-goal (card-goal source) true))))
                  (when route
                    (testing "the goal fails when it runs"
                      (is (=? {:card {source route}} (dashcard-goal-values uuid dashcard-id card-id))))))
                (testing "adding a goal on another column of the source"
                  (is (= added (save (line-goal (card-goal source "sum") true)))))))))))))

(deftest card-revert-draws-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card {card-id :id} (line-card (line-goal (card-goal goal-id) true)
                                                         :public_uuid (str (random-uuid)))]
       (let [serialized    (revisions/snapshot :model/Card (t2/select-one :model/Card :id card-id))
             ;; the revert endpoint runs the update check of the card against the snapshot
             revert-status (fn [user]
                             (mt/with-test-user user
                               (status-of #(do (api/update-check (t2/select-one :model/Card :id card-id) serialized)
                                               (revision/revert-to-revision! :model/Card card-id (mt/user->id user)
                                                                             serialized)))))]
         (t2/update! :model/Card :id card-id {:visualization_settings (line-goal (card-goal goal-id) false)})
         (is (= 403 (revert-status :rasta)))
         (is (= :no-error (revert-status :crowberto))))))))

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
         (is (= :no-error (check-status :rasta {:name "Renamed"})))
         (is (= :no-error (check-status :crowberto {:display :progress}))))))))

(deftest card-moved-onto-dashboard-goal-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (doseq [[sharing dashboard-props] [["public" (public-dashboard)] ["private" {}]]]
       (mt/with-temp [:model/Dashboard {dash-id :id} dashboard-props
                      :model/Card      {card-id :id} {:dataset_query          (count-query)
                                                      :display                :gauge
                                                      :visualization_settings (gauge-viz (card-goal goal-id))}]
         (testing (str "moving a card whose goal the user can't read onto a " sharing " dashboard")
           (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:dashboard_id dash-id})))
           (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:dashboard_id           dash-id
                                                                       :visualization_settings nil})))
           (is (nil? (t2/select-one-fn :dashboard_id :model/Card :id card-id)))))))))

(deftest cardless-dashcard-series-goal-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal (card-goal goal-id)]
         (testing "a new dashcard without a card that turns on the goal line of its series card"
           (mt/with-temp [:model/Card          {card-id :id}     (line-card (line-goal goal false))
                          :model/Dashboard     {dash-id :id}     (public-dashboard)
                          :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id)]
             (let [save #(save-status! % dash-id [(sent dashcard-id :card_id card-id)
                                                  (sent -1 :row 4 :card_id nil :series [{:id card-id}]
                                                        :visualization_settings {:graph.show_goal true})])]
               (is (= 403 (save :rasta)))
               (is (= 200 (save :crowberto))))))
         (testing "a display change of a card that is the series of a dashcard without a card"
           (mt/with-temp [:model/Card                {card-id :id}     (line-card {:graph.goal_value goal}
                                                                                  :display :table)
                          :model/Dashboard           {dash-id :id
                                                      uuid    :public_uuid} (public-dashboard)
                          :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id nil
                                                                                     :visualization_settings
                                                                                     {:graph.show_goal true})
                          :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                        :card_id          card-id
                                                                        :position         0}]
             (is (= 403 (status! :rasta :put (format "card/%d" card-id) {:display "line"})))
             (is (= {} (dashcard-goal-values uuid dashcard-id card-id)))
             (is (= 200 (status! :crowberto :put (format "card/%d" card-id) {:display "line"})))))
         (testing "a revert that turns on the goal line of a dashcard without a card"
           (mt/with-temp [:model/Card                {card-id :id}     (line-card {})
                          :model/Dashboard           {dash-id :id}     (public-dashboard)
                          :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id nil
                                                                                     :visualization_settings
                                                                                     (line-goal goal true))
                          :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                        :card_id          card-id
                                                                        :position         0}]
             (let [shown (dashboard-snapshot dash-id)]
               (t2/update! :model/DashboardCard :id dashcard-id {:visualization_settings (line-goal goal false)})
               (is (= 403 (revert-status! :rasta dash-id shown)))
               (is (= :no-error (revert-status! :crowberto dash-id shown)))))))))))

(deftest private-dashboard-goal-then-restore-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (do-with-unreadable-card!
     (fn [goal-id]
       (let [goal (card-goal goal-id)]
         (mt/with-temp [:model/Card          {card-id :id}     (line-card {})
                        :model/Card          {shown-id :id}    (line-card (line-goal goal true))
                        :model/Dashboard     {dash-id :id}     {}
                        :model/DashboardCard {dashcard-id :id} (dashcard-row dash-id card-id
                                                                             :visualization_settings
                                                                             (line-goal goal false))]
           (let [stored (sent dashcard-id :card_id card-id :visualization_settings (line-goal goal false))]
             (testing "turning on the goal line on a private dashboard"
               (is (= 403 (save-status! :rasta dash-id
                                        [(assoc stored :visualization_settings (line-goal goal true))]))))
             (testing "placing a card whose goal the user can't read"
               (is (= 403 (save-status! :rasta dash-id [stored (sent -1 :row 4 :card_id shown-id)])))))
           (testing "archiving the card, sharing the dashboard and restoring the card"
             (is (= 200 (status! :rasta :put (format "card/%d" card-id) {:archived true})))
             (let [uuid (str (random-uuid))]
               (t2/update! :model/Dashboard :id dash-id {:public_uuid uuid :made_public_by_id (mt/user->id :crowberto)})
               (is (= 200 (status! :rasta :put (format "card/%d" card-id) {:archived false})))
               (is (= {} (dashcard-goal-values uuid dashcard-id card-id)))))))))))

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
           (is (not (t2/exists? :model/Dashboard :name "Transient dashboard with a hidden goal"))))
         (testing "a user who can read the goal's card"
           (is (= :no-error (mt/with-test-user :crowberto
                              (status-of #(dashboards.write/create-dashboard!
                                           {:name      "Dashboard with a hidden goal"
                                            :dashcards [(merge layout {:card_id card-id})]})))))))))))

(deftest dashcard-card-swap-without-series-test
  (do-with-unreadable-card!
   (fn [goal-id]
     (mt/with-temp [:model/Card                {series-id :id}   (line-card (line-goal (card-goal goal-id) true))
                    :model/Card                {a-id :id}        (line-card {})
                    :model/Card                {b-id :id}        (line-card {})
                    :model/Dashboard           {dash-id :id}     {}
                    :model/DashboardCard       {dashcard-id :id} (dashcard-row dash-id a-id)
                    :model/DashboardCardSeries _                 {:dashboardcard_id dashcard-id
                                                                  :card_id          series-id
                                                                  :position         0}]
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
           (let [copy! #(status! :rasta :post "card" {:name                   "Copy"
                                                      :display                "line"
                                                      :dataset_query          (count-query)
                                                      :visualization_settings %
                                                      :source_card_id         source-id
                                                      :dashboard_id           dash-id})]
             (testing "a copy that turns on a hidden goal of its source, as a question of a private dashboard"
               (is (= 403 (copy! (line-goal goal true)))))
             (testing "a copy that keeps the goals of its source as they are"
               (is (= 200 (copy! (line-goal goal false))))))))))))

(deftest card-edit-reads-no-dashcard-test
  (testing "an edit that keeps the display and the goal settings reads no dashcard"
    (mt/with-temp [:model/Card          {card-id :id} (line-card {})
                   :model/Dashboard     {dash-id :id} (public-dashboard)
                   :model/DashboardCard _             (dashcard-row dash-id card-id)]
      (let [reads    (atom 0)
            original (mt/original-fn #'queries.db/dashcards-with-series-cards)
            body     (-> (mt/user-http-request :rasta :get 200 (format "card/%d" card-id))
                         (select-keys [:name :description :display :visualization_settings :dataset_query
                                       :collection_id :parameters])
                         (assoc :name "Renamed"))]
        (mt/with-dynamic-fn-redefs [queries.db/dashcards-with-series-cards
                                    (fn [card-ids] (swap! reads inc) (original card-ids))]
          (is (= 200 (status! :rasta :put (format "card/%d" card-id) body)))
          (is (zero? @reads)))))))

(deftest goal-check-statement-counts-do-not-grow-with-rows-test
  (mt/with-model-cleanup [:model/Card :model/DashboardCard]
    (mt/with-temp [:model/Dashboard dashboard (public-dashboard)]
      (let [new-card! #(t2/insert-returning-instance! :model/Card
                                                      (line-card % :name "Card" :creator_id (mt/user->id :rasta)))
            ;; `n` cards on the dashboard, each with a goal on its own readable source card, shown when `shown?`
            setup!    (fn [n shown?]
                        (let [cards (mapv (fn [_] (new-card! (line-goal (card-goal (:id (new-card! {}))) shown?)))
                                          (range n))]
                          [cards (mapv #(t2/insert-returning-instance! :model/DashboardCard
                                                                       (dashcard-row (:id dashboard) (:id %)))
                                       cards)]))
            checks    {"naming stored dashcards that the caller doesn't hold"
                       [true (fn [cards dashcards]
                               (queries/check-newly-exposed-dashcards-goal-permissions!
                                dashboard [] (mapv #(sent (:id %1) :card_id (:id %2) :row 2) dashcards cards)))]
                       "placing cards on a dashboard"
                       [true (fn [cards _dashcards]
                               (queries/check-newly-exposed-dashcards-goal-permissions!
                                dashboard [] (into [] (map-indexed #(sent (- (inc %1)) :card_id (:id %2))) cards)))]
                       "turning on goal lines of dashcards, as revert and agent add pass them"
                       [false (fn [_cards dashcards]
                                (queries/check-newly-exposed-dashcards-goal-permissions!
                                 dashboard dashcards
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
              (counted 1)
              (is (= (counted 2) (counted 6))))))))))
