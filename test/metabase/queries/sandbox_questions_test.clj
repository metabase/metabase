(ns metabase.queries.sandbox-questions-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.collections.core :as collections]
   [metabase.collections.models.collection :as collection]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.model-persistence.db :as model-persistence.db]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.queries.core :as queries]
   [metabase.queries.db :as queries.db]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn- sandbox-questions-id []
  (collections/sandbox-questions-collection-id))

(defn- ordinary-question
  [props]
  (merge {:name (mt/random-name) :dataset_query (queries.tu/venues-query)} props))

(defn- sandbox-question
  [props]
  (assoc (ordinary-question props) :collection_id (sandbox-questions-id)))

(defn- do-with-all-users-granted-sandbox-questions
  "Runs `thunk` with a row granting the All Users group read and write on the Collection of sandbox questions, as no
  API can write one, deleting it after."
  [thunk]
  (let [id (sandbox-questions-id)]
    (assert (pos-int? id))
    (try
      (perms/grant-collection-readwrite-permissions! (perms/all-users-group) id)
      (thunk)
      (finally
        (t2/delete! :model/Permissions :collection_id id)))))

(deftest sandbox-questions-collection-test
  (testing "the migration creates the Collection of sandbox questions"
    (is (pos-int? (sandbox-questions-id)))
    (is (= :sandbox-questions
           (t2/select-one-fn :namespace :model/Collection :id (sandbox-questions-id)))))
  (testing "a Card in it is a sandbox question; one elsewhere is not"
    (is (queries/sandbox-question? {:collection_id (sandbox-questions-id)}))
    (is (not (queries/sandbox-question? {:collection_id nil})))))

(deftest one-sandbox-questions-collection-test
  (mt/with-model-cleanup [:model/Collection]
    (testing "a second Collection of sandbox questions is refused"
      (is (= "There is one Collection of sandbox questions; another cannot be created."
             (mt/user-http-request :crowberto :post 400 "collection"
                                   {:name "More sandbox questions", :namespace "sandbox-questions"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"another cannot be created"
                            (collection/create-collections! [{:name "More", :namespace :sandbox-questions}])))
      (is (= 1 (t2/count :model/Collection :namespace "sandbox-questions"))))
    (testing "a Collection does not move into the namespace, and the Collection of sandbox questions not out of it"
      (mt/with-temp [:model/Collection {id :id} {}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"different namespace"
                              (collection/update-collections! [{:id id, :namespace :sandbox-questions}])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"different namespace"
                              (collection/update-collections! [{:id (sandbox-questions-id), :namespace nil}])))
        (is (= 1 (t2/count :model/Collection :namespace "sandbox-questions")))))))

(deftest collection-listings-never-return-the-collection-test
  (doseq [path ["collection" "collection/tree"]
          :let [listed (fn [& params]
                         (into #{} (map :id) (apply mt/user-http-request :crowberto :get 200 path params)))]]
    (testing path
      (mt/with-temp [:model/Collection {control :id} {:namespace "snippets"}]
        (testing "control: an admin lists a Collection of another namespace"
          (is (contains? (listed :namespace "snippets") control))))
      (is (not (contains? (listed :namespace "sandbox-questions") (sandbox-questions-id)))))))

(deftest non-admin-cannot-read-or-write-by-id-test
  (do-with-all-users-granted-sandbox-questions
   (fn []
     (mt/with-temp [:model/Card card    (sandbox-question {})
                    :model/Card control (ordinary-question {})]
       (testing "control: an ordinary Card is read and run by id"
         (mt/user-http-request :rasta :get 200 (str "card/" (:id control)))
         (mt/user-http-request :rasta :post 202 (format "card/%d/query" (:id control))))
       (testing "a non-admin is refused every by-id read and write"
         (mt/user-http-request :rasta :get 403 (str "card/" (:id card)))
         (mt/user-http-request :rasta :get 403 (format "card/%d/query_metadata" (:id card)))
         (mt/user-http-request :rasta :post 403 (format "card/%d/query" (:id card)))
         (mt/user-http-request :rasta :put 403 (str "card/" (:id card)) {:name "changed"})
         (mt/user-http-request :rasta :post 403 (format "card/%d/copy" (:id card)))
         (mt/user-http-request :rasta :delete 403 (str "card/" (:id card)))
         (is (= (:name card) (t2/select-one-fn :name :model/Card :id (:id card)))))
       (testing "a non-admin's ad-hoc query on a sandbox question as source card is refused"
         (let [mp (mt/metadata-provider)]
           (mt/user-http-request :rasta :post 403 "dataset"
                                 (lib/query mp (lib.metadata/card mp (:id card))))))
       (testing "an admin reads and runs it by id"
         (mt/user-http-request :crowberto :get 200 (str "card/" (:id card)))
         (mt/user-http-request :crowberto :post 202 (format "card/%d/query" (:id card))))))))

(deftest collection-permissions-graph-refuses-grants-test
  (testing "no group can be granted a permission on the Collection of sandbox questions"
    (let [graph (mt/user-http-request :crowberto :get 200 "collection/graph" :namespace "sandbox-questions")
          group (u/the-id (perms/all-users-group))]
      (doseq [perm ["read" "write"]
              id   [(sandbox-questions-id) "root"]]
        (testing (str perm " on " id)
          (is (= "You cannot grant permissions on sandbox questions."
                 (mt/user-http-request :crowberto :put 400 "collection/graph"
                                       (assoc graph :namespace "sandbox-questions" :groups {group {id perm}}))))))
      (testing "the default namespace graph ignores the Collection"
        (mt/user-http-request :crowberto :put 200 "collection/graph"
                              (assoc (mt/user-http-request :crowberto :get 200 "collection/graph")
                                     :groups {group {(sandbox-questions-id) "write"}}))
        (is (not (t2/exists? :model/Permissions :collection_id (sandbox-questions-id))))))))

(defn- ids [rows]
  (into #{} (map :id) rows))

(defn- check-listing
  [user found card control]
  (when (= user :crowberto)
    (is (contains? found (:id control))))
  (is (not (contains? found (:id card)))))

(deftest search-never-returns-sandbox-questions-test
  ;; the Cards are committed before the engine macro, which builds and fills the index table: that DDL would commit a
  ;; `with-temp` transaction
  (mt/with-model-cleanup [:model/Card]
    (do-with-all-users-granted-sandbox-questions
     (fn []
       (let [props            {:name (str "zzsandboxq " (mt/random-name))}
             insert!          #(t2/insert-returning-pk! :model/Card (merge (mt/with-temp-defaults :model/Card) %))
             card             {:id (insert! (sandbox-question props))}
             control          {:id (insert! (ordinary-question props))}]
         (letfn [(check-search [& params]
                   (doseq [user [:crowberto :rasta]]
                     (testing (str "as " user)
                       (check-listing user
                                      (ids (:data (apply mt/user-http-request user :get 200 "search"
                                                         :q "zzsandboxq" :models "card" params)))
                                      card control))))]
           (testing "in-place search"
             (check-search :search_engine "in-place"))
           (testing "appdb search"
             (search.tu/with-appdb-search-if-available-without-fallback
               (check-search)))))))))

(deftest listings-never-return-sandbox-questions-test
  (mt/with-model-cleanup [:model/RecentViews]
    (do-with-all-users-granted-sandbox-questions
     (fn []
       (let [props {:name (str "zzsandboxq " (mt/random-name))}]
         (mt/with-temp [:model/Card card    (sandbox-question props)
                        :model/Card control (ordinary-question props)]
           (doseq [user [:crowberto :rasta]]
             (testing (str "as " user)
               (testing "collection items"
                 (when (= user :crowberto)
                   (is (contains? (ids (:data (mt/user-http-request user :get 200 "collection/root/items")))
                                  (:id control))))
                 (mt/user-http-request user :get 403 (format "collection/%d/items" (sandbox-questions-id)))
                 (mt/user-http-request user :get 403 (format "collection/%d" (sandbox-questions-id))))
               (testing "card list"
                 (check-listing user (ids (mt/user-http-request user :get 200 "card" :f "database" :model_id (mt/id)))
                                card control))
               (testing "card autocomplete"
                 (check-listing user
                                (ids (mt/user-http-request user :get 200
                                                           (format "database/%d/card_autocomplete_suggestions" (mt/id))
                                                           :query "zzsandboxq"))
                                card control))
               (testing "recents"
                 (doseq [c [control card]]
                   (events/publish-event! :event/card-query {:card-id (:id c) :user-id (mt/user->id user)}))
                 (check-listing user
                                (into #{} (comp (filter #(= "card" (:model %))) (map :id))
                                      (:recents (mt/user-http-request user :get 200 "activity/recents?context=views")))
                                card control))))))))))

(deftest table-metrics-never-return-sandbox-questions-test
  (let [mp    (mt/metadata-provider)
        props {:type          :metric
               :table_id      (mt/id :venues)
               :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                  (lib/aggregate (lib/count)))}]
    (mt/with-temp [:model/Card card    (sandbox-question props)
                   :model/Card control (ordinary-question props)]
      (doseq [user [:crowberto :rasta]]
        (testing (str "as " user)
          (mt/with-current-user (mt/user->id user)
            (let [found (ids (:metrics (t2/hydrate (t2/select-one :model/Table :id (mt/id :venues)) :metrics)))]
              (is (contains? found (:id control)))
              (is (not (contains? found (:id card)))))
            (let [visible (t2/select-pks-set :model/Card {:where (queries/visible-metric-cards-where-clause)})]
              (is (contains? visible (:id control)))
              (is (not (contains? visible (:id card)))))))))))

(defn- request
  [card-id method status url body]
  (testing url
    (if body
      (mt/user-http-request :crowberto method status (format url card-id) body)
      (mt/user-http-request :crowberto method status (format url card-id)))))

(defn- alert [card-id]
  {:payload_type  "notification/card"
   :payload       {:card_id card-id :send_condition "has_result"}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 * * * ?"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   [{:type    "notification-recipient/user"
                                    :user_id (mt/user->id :crowberto)}]}]})

(deftest sandbox-question-only-holds-a-query-test
  (mt/with-temp [:model/Card       card      (sandbox-question {})
                 :model/Card       control   (ordinary-question {})
                 :model/Dashboard  dashboard {}
                 :model/Collection other     {}]
    (testing "dashboard"
      (let [dashcards (fn [card-id] {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]})]
        (request (:id control) :put 200 (str "dashboard/" (:id dashboard)) (dashcards (:id control)))
        (request (:id card) :put 400 (str "dashboard/" (:id dashboard)) (dashcards (:id card))))
      (is (not (t2/exists? :model/DashboardCard :card_id (:id card)))))
    (testing "alert"
      (mt/with-model-cleanup [:model/Notification]
        (mt/user-http-request :crowberto :post 200 "notification" (alert (:id control)))
        (mt/user-http-request :crowberto :post 400 "notification" (alert (:id card)))
        (is (not (t2/exists? :model/NotificationCard :card_id (:id card))))))
    (testing "legacy pulse"
      (mt/with-model-cleanup [:model/Pulse]
        (let [pulse-of (fn [card-id]
                         {:name       (mt/random-name)
                          :creator_id (mt/user->id :crowberto)
                          :cards      [(models.pulse/card->ref {:id card-id})]
                          :channels   []})
              [pulse]  (models.pulse/create-pulses! [(pulse-of (:id control))])]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A sandbox question cannot be used here"
                                (models.pulse/create-pulses! [(pulse-of (:id card))])))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A sandbox question cannot be used here"
                                (models.pulse/update-pulse! (:id pulse)
                                                            {:cards [(models.pulse/card->ref {:id (:id card)})]})))
          (is (not (t2/exists? :model/PulseCard :card_id (:id card)))))))
    (testing "public link"
      (mt/with-temporary-setting-values [enable-public-sharing true]
        (request (:id control) :post 200 "card/%d/public_link" nil)
        (request (:id card) :post 400 "card/%d/public_link" nil)))
    (testing "embedding"
      (mt/with-temporary-setting-values [enable-embedding-modular true]
        (request (:id control) :put 200 "card/%d" {:enable_embedding true})
        (request (:id card) :put 400 "card/%d" {:enable_embedding true})))
    (testing "bookmark"
      (mt/with-model-cleanup [:model/CardBookmark]
        (request (:id control) :post 200 "bookmark/card/%d" nil)
        (request (:id card) :post 400 "bookmark/card/%d" nil)))
    (testing "move"
      (request (:id control) :put 200 "card/%d" {:collection_id (:id other)})
      ;; the API refuses with a 403, as no one writes the Collection of sandbox questions
      (request (:id card) :put 403 "card/%d" {:collection_id (:id other)})
      (mt/with-temp [:model/Card ordinary (ordinary-question {})]
        (testing "into the Collection of sandbox questions"
          (request (:id ordinary) :put 403 "card/%d" {:collection_id (sandbox-questions-id)}))
        (testing "the write function refuses a move too, for every writer"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A sandbox question cannot be moved"
                                (card/update-cards! [{:id (:id card) :collection_id (:id other)}])))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A sandbox question cannot be moved"
                                (card/update-cards! [{:id (:id ordinary) :collection_id (sandbox-questions-id)}]))))))
    (testing "archive"
      (request (:id control) :put 200 "card/%d" {:archived true})
      (request (:id card) :put 400 "card/%d" {:archived true}))
    (is (= (select-keys card [:collection_id :archived :public_uuid :enable_embedding])
           (t2/select-one [:model/Card :collection_id :archived :public_uuid :enable_embedding] :id (:id card))))))

(deftest card-cannot-read-a-sandbox-question-test
  (mt/with-model-cleanup [:model/Card]
    (mt/with-temp [:model/Card card    (sandbox-question {})
                   :model/Card control (ordinary-question {})]
      (let [mp       (mt/metadata-provider)
            reading  (fn [card-id] (lib/query mp (lib.metadata/card mp card-id)))
            new-card (fn [query] {:name                   (mt/random-name)
                                  :display                :table
                                  :visualization_settings {}
                                  :dataset_query          query})]
        (testing "POST /api/card"
          (testing "control: a Card may read an ordinary question"
            (mt/user-http-request :crowberto :post 200 "card" (new-card (reading (:id control)))))
          (is (= "A sandbox question cannot be used here."
                 (mt/user-http-request :crowberto :post 400 "card" (new-card (reading (:id card)))))))
        (testing "PUT /api/card/:id"
          (mt/user-http-request :crowberto :put 400 (str "card/" (:id control)) {:dataset_query (reading (:id card))})
          (is (empty? (lib/all-source-card-ids
                       (lib/query mp (t2/select-one-fn :dataset_query :model/Card :id (:id control)))))))))))

(deftest sandbox-question-is-not-persisted-test
  (mt/with-temp [:model/Card card    (sandbox-question {:type :model})
                 :model/Card control (ordinary-question {:type :model})]
    (testing "POST /api/persist/card/:id/persist refuses a sandbox question before its other checks"
      (mt/with-premium-features #{:cache-granular-controls}
        (is (= "A sandbox question cannot be used here."
               (mt/user-http-request :crowberto :post 400 (format "persist/card/%d/persist" (:id card)))))
        (testing "control: an ordinary model reaches the checks of its Database"
          (is (not= "A sandbox question cannot be used here."
                    (mt/user-http-request :crowberto :post 400 (format "persist/card/%d/persist" (:id control))))))))
    (testing "the models of a Database to persist leave sandbox questions out"
      (let [found (ids (model-persistence.db/unpersisted-models-for-database (mt/id)))]
        (is (contains? found (:id control)))
        (is (not (contains? found (:id card))))))))

(deftest dependency-lists-leave-sandbox-questions-out-test
  (mt/with-temp [:model/Card card    (sandbox-question {})
                 :model/Card control (ordinary-question {})]
    (let [found (into #{}
                      (map :entity_id)
                      (t2/query (queries.db/dependency-card-items {:user-id                       (mt/user->id :crowberto)
                                                                   :is-superuser?                 true
                                                                   :include-archived              :exclude
                                                                   :include-personal-collections? true
                                                                   :include-internal?             true
                                                                   :include-sample-databases?     true})))]
      (is (contains? found (:id control)))
      (is (not (contains? found (:id card)))))))

(deftest sandbox-questions-are-internal-content-test
  (mt/with-temp [:model/Card card    (sandbox-question {})
                 :model/Card control (ordinary-question {})]
    (let [found (t2/select-pks-set :model/Card {:where (mi/non-internal-filter-clause :model/Card
                                                                                      (t2/table-name :model/Card))})]
      (is (contains? found (:id control)))
      (is (not (contains? found (:id card)))))))

(deftest has-model-ignores-sandbox-questions-test
  (testing "GET /api/user/current: an admin whose only model is a sandbox question has no model"
    ;; the app DB is thrown away after the body, so the rows are inserted plainly
    (mt/with-empty-h2-app-db!
      (let [db-id   (t2/insert-returning-pk! :model/Database {:name "db", :engine :h2, :details {}})
            insert! (fn [collection-id]
                      (t2/insert! :model/Card {:name                   (mt/random-name)
                                               :type                   :model
                                               :display                :table
                                               :visualization_settings {}
                                               :creator_id             (mt/user->id :crowberto)
                                               :database_id            db-id
                                               :dataset_query          {}
                                               :collection_id          collection-id}))]
        (insert! (sandbox-questions-id))
        (is (=? {:has_model false} (mt/user-http-request :crowberto :get 200 "user/current")))
        (testing "control: an ordinary model counts"
          (insert! nil)
          (is (=? {:has_model true} (mt/user-http-request :crowberto :get 200 "user/current"))))))))

(deftest import-cannot-create-a-sandbox-question-test
  (mt/with-model-cleanup [:model/Card]
    (testing "an import cannot create a Card in the Collection of sandbox questions"
      (let [row (sandbox-question {:display :table, :visualization_settings {}, :creator_id (mt/user->id :crowberto)})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"An import cannot create a sandbox question"
                              (card/create-cards! [row] {:writer :import})))
        (is (not (t2/exists? :model/Card :name (:name row))))))
    (testing "control: an import creates an ordinary Card"
      (is (= 1 (count (card/create-cards! [(ordinary-question {:display                :table
                                                               :visualization_settings {}
                                                               :creator_id             (mt/user->id :crowberto)})]
                                          {:writer :import})))))))

(deftest admin-related-cards-never-return-sandbox-questions-test
  (let [mp     (mt/metadata-provider)
        metric (-> (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/aggregate (lib/count)))
        line   (lib/breakout metric (lib.metadata/field mp (mt/id :venues :category_id)))
        named  #(str % " " (mt/random-name))]
    (mt/with-temp [:model/Card card-metric    (sandbox-question {:name (named "zzsandboxq metric") :type :metric
                                                                 :table_id (mt/id :venues) :dataset_query metric})
                   :model/Card control-metric (ordinary-question {:name (named "zzordinary metric") :type :metric
                                                                  :table_id (mt/id :venues) :dataset_query metric})
                   :model/Card card-line      (sandbox-question {:display :line :dataset_query line})
                   :model/Card control-line   (ordinary-question {:display :line :dataset_query line})
                   :model/Card chart          (ordinary-question {:display :line :dataset_query line})]
      (testing "the cards offered as a series of a chart"
        (let [found (ids (mt/user-http-request :crowberto :get 200 (format "card/%d/series" (:id chart))))]
          (is (contains? found (:id control-line)))
          (is (not (contains? found (:id card-line))))))
      (testing "the metrics related to a table"
        (let [found (ids (:metrics (mt/user-http-request :crowberto :get 200 (format "table/%d/related" (mt/id :venues)))))]
          (is (contains? found (:id control-metric)))
          (is (not (contains? found (:id card-metric))))))
      (testing "the automatic dashboard of a table"
        (let [dashboard (pr-str (mt/user-http-request :crowberto :get 200
                                                      (format "automagic-dashboards/table/%d" (mt/id :venues))))]
          (is (str/includes? dashboard (:name control-metric)))
          (is (not (str/includes? dashboard (:name card-metric)))))))))
