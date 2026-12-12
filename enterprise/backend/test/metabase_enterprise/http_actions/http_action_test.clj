(ns ^:synchronized metabase-enterprise.http-actions.http-action-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu
    :refer [call! crm-service-eid graphql-action request-discount saved! thrown with-crm-service]]
   [metabase-enterprise.http-request.builtin-services :as builtin-services]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.models :as http-request.models]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.test-util :as events.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (mt/with-model-cleanup [:model/Action]
                          (with-crm-service
                            (http-actions.tu/with-app
                              (thunk)))))))

(def ^:private as-data-app
  "Request options that mark a request as a data app's."
  {:request-options {:headers {"x-metabase-client" "data-app"}}})

(defn- grant-app-collection-read!
  "Let every user read the collection of [[http-actions.tu/*app*]], which holds its HTTP actions, as its viewers do."
  []
  (perms/grant-collection-read-permissions! (perms/all-users-group) (:resource_collection_id http-actions.tu/*app*)))

(deftest insert-and-select-test
  (testing "an http_action round-trips, with NULL parameters, mappings and settings stored and its parameters computed"
    (let [action (request-discount)
          {:keys [id]} (saved! action)]
      (is (= {:parameters nil :parameter_mappings nil :visualization_settings nil}
             (t2/query-one {:select [:parameters :parameter_mappings :visualization_settings]
                            :from   [:action]
                            :where  [:= :id id]})))
      (testing "and the model reads the NULLs back as nil, not as empty values"
        (is (= {:parameters nil :parameter_mappings nil :visualization_settings nil}
               (select-keys (t2/select-one :model/Action :id id)
                            [:parameters :parameter_mappings :visualization_settings]))))
      (is (=? {:id          id
               :name        (:name action)
               :type        :http_action
               :http_action (:http_action action)
               :parameters  [{:id       "deal_id"
                              :slug     "deal_id"
                              :name     "Deal ID"
                              :type     :number/=
                              :target   [:variable [:template-tag "deal_id"]]
                              :required true}
                             {:id "discount_pct" :type :number/= :required true}
                             {:id "reason" :type :string/= :required false}
                             {:id                   "priority"
                              :type                 :string/=
                              :values_source_type   :static-list
                              :values_source_config {:values ["low" "normal" "high"]}}]}
              (actions/select-action :id id))))))

(defn- import-errors!
  "The `:errors` of the 400 that importing `action` gives."
  [action]
  (:errors (thrown #(saved! action))))

(defn- error-keys!
  "The keys of the `:errors` of the 400 that importing `action` gives."
  [action]
  (set (keys (import-errors! action))))

(defn- import-update!
  "Apply `changes` to the action with `id` as an import does."
  [id changes]
  (actions.models/update-actions! [(assoc changes :id id)] {:writer :import}))

(deftest validation-test
  (testing "the fixture is valid"
    (saved! (request-discount)))
  (testing "the collection must be one an HTTP action may be in"
    (is (contains? (error-keys! (assoc (request-discount) :collection_id
                                       (t2/select-one-pk :model/Collection
                                                         :personal_owner_id (mt/user->id :crowberto))))
                   :collection_id)))
  (testing "the write function checks the definition, so an import does too"
    (is (=? {:status-code 400 :errors {:http_action.request.path some?}}
            (thrown #(saved! (assoc-in (request-discount) [:http_action :request :path] "@evil.example")))))))

(deftest secrets-only-in-headers-test
  (let [secret  "{{secrets.crm_api_token}}"
        message "Only a header can send a secret: {{secrets.crm_api_token}}."]
    (testing "an action sends a secret in a header"
      (saved! (assoc-in (request-discount) [:http_action :request :headers :X-Token] secret)))
    (testing "but not where its upstream could keep it for others to read"
      (doseq [[k action] {:http_action.request.path  (update-in (request-discount) [:http_action :request :path]
                                                                str "/" secret)
                          :http_action.request.query (assoc-in (request-discount) [:http_action :request :query :key] secret)
                          :http_action.request.body  (assoc-in (request-discount)
                                                               [:http_action :request :body :content :requested_by :note]
                                                               (str "token " secret))}]
        (testing k
          (is (= {k message} (select-keys (import-errors! action) [k])))))
      (testing "nor in a GraphQL body's variables"
        (is (=? {:http_action.request.body message}
                (import-errors! (assoc-in (graphql-action nil) [:http_action :request :body :variables :team] secret))))))))

(deftest import-of-unknown-service-test
  (testing "an import stores an action whose service isn't there, which its service brings later"
    (is (=? {:id pos-int?} (saved! (assoc-in (request-discount) [:http_action :service] "missingservice0000001"))))))

(deftest failure-condition-test-run-only-test
  (testing "a matched condition is named in the admin test's error, and not in the app's"
    (http-actions.tu/do-with-http-action!
     (assoc-in (request-discount) [:http_action :response]
               {:error_message "error" :failure_when [{:path "ok" :equals false}]})
     (constantly (http-actions.tu/json-response 200 {:ok false :error "not_in_channel"}))
     (fn [action _requests]
       (let [params {:deal_id 5 :discount_pct 10}]
         (is (= {:message "not_in_channel" :error-code "upstream-rejected" :upstream-status 200}
                (:body (call! :rasta 400 action params))))
         (is (=? {:response {:status 200}
                  :error    {:message           "not_in_channel"
                             :error-code        "upstream-rejected"
                             :failure-condition {:index 0 :path "ok"}}}
                 (mt/user-http-request :crowberto :post 200 "ee/http-action/test"
                                       {:action_id (:id action) :parameters params}))))))))

(deftest slack-failure-test
  (testing "an action of the built-in Slack service fails on Slack's 200 {ok: false}, with Slack's error as its message"
    (let [slack (first (filter #(= "slack" (:builtin %)) (builtin-services/all)))]
      (http-actions.tu/do-with-http-setup!
       (constantly (http-actions.tu/json-response 200 {:ok false :error "channel_not_found"}))
       {}
       (fn [base-url _requests]
         (mt/with-temp [:model/HttpService {eid :entity_id} (-> slack
                                                                (dissoc :builtin :entity_id)
                                                                (assoc :name (mt/random-name)))
                        :model/HttpRequestVariable _ {:service_entity_id eid :name "slack_api_url" :value base-url}
                        :model/HttpRequestSecret _ {:service_entity_id eid
                                                    :name              "slack_bot_token"
                                                    :value             "xoxb-1"
                                                    :allowed_hosts     [base-url]}]
           (mt/with-model-cleanup [:model/Action]
             (let [action (saved!
                           {:name        (str "a" (mt/random-name))
                            :type        "http_action"
                            :http_action {:service eid
                                          :request {:method "POST"
                                                    :path   "/chat.postMessage"
                                                    :body   {:type "json" :content {:channel "C1" :text "hi"}}}}})]
               (is (= {:message "channel_not_found" :error-code "upstream-rejected" :upstream-status 200}
                      (:body (call! :rasta 400 action {}))))))))))))

(deftest graphql-defaults-test
  (testing "an answer with data and errors fails by default"
    (http-actions.tu/do-with-http-action!
     (graphql-action {:result {:a {:path "data.a" :type "integer"}}})
     (constantly (http-actions.tu/json-response 200 {:data {:a 1} :errors [{:message "x"}]}))
     (fn [action _requests]
       (is (= {:message "x" :error-code "upstream-rejected" :upstream-status 200}
              (:body (call! :rasta 400 action {:team "ENG" :first 5}))))))))

(def ^:private placement-message
  "The 400 message of an HTTP action outside a data app's collection."
  "An HTTP action must be in a data app's collection.")

(deftest placement-test
  (mt/with-temp [:model/Collection {folder-id :id}  {:namespace "data-actions" :name "Discounts"}
                 :model/Collection {regular-id :id} {}]
    (doseq [[where collection-id] [["a data actions folder" folder-id]
                                   ["the data actions root" nil]
                                   ["a regular collection" regular-id]]]
      (testing (str "an HTTP action can't go in " where)
        (is (=? {:status-code 400 :message placement-message :errors {:collection_id placement-message}}
                (thrown #(saved! (assoc (request-discount) :collection_id collection-id))))))))
  (testing "it goes in a data app's collection"
    (http-actions.tu/with-app-http-actions [[app [action]] [(request-discount)]]
      (is (= (:resource_collection_id app) (:collection_id action))))))

(deftest app-collection-with-http-action-stays-writable-test
  (http-actions.tu/with-app-http-actions [[app [action]] [(request-discount)]]
    (let [coll-id (:resource_collection_id app)]
      (testing "an admin writes the app's collection that holds an HTTP action"
        (is (true? (:can_write (mt/user-http-request :crowberto :get 200 (str "collection/" coll-id)))))
        (mt/with-current-user (mt/user->id :crowberto)
          (is (contains? (collection/content-writable-collection-ids [coll-id] {:root-namespace nil :audit-rules? false})
                         coll-id))))
      (testing "but not the HTTP action, which only an import writes"
        (is (false? (:can_write (mt/user-http-request :crowberto :get 200 (str "action/" (:id action))))))))))

(defn- collection-entity-id
  "The entity id of the Collection with `id`."
  [id]
  (t2/select-one-fn :entity_id :model/Collection :id id))

(deftest import-into-app-collection-test
  (http-actions.tu/with-app
    (let [coll-id (:resource_collection_id http-actions.tu/*app*)
          entity  (assoc (http-actions.tu/request-discount-entity) :collection_id (collection-entity-id coll-id))]
      (is (=? {:collection_id coll-id} (first (serialization/load :model/Action [entity])))))))

(deftest import-into-data-actions-refused-test
  (mt/with-temp [:model/Collection {folder-id :id} {:namespace "data-actions"}]
    (let [entity (assoc (http-actions.tu/request-discount-entity) :collection_id (collection-entity-id folder-id))]
      (is (=? {:status-code 400 :message placement-message}
              (thrown #(serialization/load :model/Action [entity])))))))

(deftest import-moves-data-actions-folder-action-into-app-test
  (testing "an HTTP action that an older instance holds in a data actions folder keeps its id and entity id when an
            import moves it into an app's collection"
    (mt/with-temp [:model/Collection {folder-id :id} {:namespace "data-actions"}]
      (let [entity  (http-actions.tu/request-discount-entity)
            ;; inserted as the older instance stored it, past the write functions' placement check
            old-id  (t2/insert-returning-pk! :model/Action {:name          (:name entity)
                                                            :type          :http_action
                                                            :entity_id     (:entity_id entity)
                                                            :collection_id folder-id
                                                            :http_action   (:http_action entity)})
            coll-id (:resource_collection_id http-actions.tu/*app*)]
        (serialization/load :model/Action [(assoc entity :collection_id (collection-entity-id coll-id))])
        (is (= [{:id old-id :entity_id (:entity_id entity) :collection_id coll-id}]
               (t2/select [:model/Action :id :entity_id :collection_id] :entity_id (:entity_id entity))))))))

(deftest update-test
  (testing "an update replaces the definition, checks it, and keeps an HTTP action one"
    (let [{:keys [id]} (saved! (request-discount))
          definition   (assoc-in (:http_action (request-discount)) [:request :method] "PUT")]
      (import-update! id {:http_action definition})
      (is (=? {:http_action {:request {:method "PUT"}}} (actions/select-action :id id)))
      (is (=? {:status-code 400 :errors {:http_action.request.path some?}}
              (thrown #(import-update! id {:http_action (assoc-in definition [:request :path] "//evil.example")}))))
      (is (=? {:status-code 400 :errors {:type some?}}
              (thrown #(import-update! id {:type :query})))))))

(deftest non-http-action-has-no-definition-test
  (testing "a query action can't be given the definition of an HTTP action"
    (mt/with-temp [:model/Action {:keys [id]} {:name "Plain" :type :query}]
      (testing "through the API"
        (is (=? {:errors {:http_action some?}}
                (mt/user-http-request :crowberto :put 400 (str "action/" id)
                                      {:http_action (:http_action (request-discount))}))))
      (testing "or by an import, which updates"
        (is (=? {:status-code 400 :errors {:http_action some?}}
                (thrown #(actions.models/update-actions!
                          [{:id id :http_action (:http_action (request-discount))}]
                          {:writer :import})))))
      (is (nil? (t2/select-one-fn :http_action :model/Action :id id)))))
  (testing "or by an import that creates it"
    (is (=? {:status-code 400 :errors {:http_action some?}}
            (thrown #(actions.models/create-actions! [{:name        "Plain"
                                                       :type        :query
                                                       :http_action (:http_action (request-discount))}]
                                                     {:writer :import}))))))

(deftest unchecked-update-keeps-stored-definition-test
  (testing "changing an HTTP action's description doesn't check its stored definition, which a later rule may refuse"
    (let [{:keys [id]} (saved! (request-discount))
          stored       #(t2/select-one :model/Action :id id)]
      (t2/update! :action :id id {:http_action (json/encode (assoc-in (:http_action (request-discount))
                                                                      [:request :timeout_ms] 40000))})
      (import-update! id {:description "Now described"})
      (is (= "Now described" (:description (stored))))
      (testing "while a rename checks it"
        (is (=? {:errors {:http_action.request.timeout_ms some?}}
                (thrown #(import-update! id {:name (str "a" (mt/random-name))}))))))))

(deftest dashcard-hides-http-action-test
  (testing "a dashcard that points at an HTTP action shows no action, so no reader of the dashboard sees its definition"
    (let [{action-id :id} (saved! (request-discount))]
      (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                     :model/DashboardCard _                  {:dashboard_id dashboard-id :action_id action-id}]
        (doseq [user [:rasta :crowberto]]
          (testing user
            (let [[dashcard] (:dashcards (mt/user-http-request user :get 200 (str "dashboard/" dashboard-id)))]
              (is (= action-id (:action_id dashcard)))
              (is (not (contains? dashcard :action))))))))))

(deftest feature-gating-test
  (let [{:keys [id]} (saved! (request-discount))
        path         (str "action/" id)
        stored       #(t2/select-one :model/Action :id id)
        before       (stored)]
    (mt/with-premium-features #{}
      (testing "without the data apps feature, a stored HTTP action is refused"
        (doseq [[method route & args] [[:post (str path "/execute") {:parameters {}}]
                                       [:get "action" :type "http_action"]
                                       [:get path]]]
          (testing (str method " " route " " (pr-str args))
            (mt/assert-has-premium-feature-error
             "HTTP actions"
             (apply mt/user-http-request :crowberto method 402 route args)))))
      (testing "and nobody writes one, as with the feature"
        (doseq [user [:crowberto :rasta]]
          (testing user
            (mt/user-http-request user :post 403 "action" (request-discount))
            (mt/user-http-request user :put 403 path {:name "renamed"})
            (mt/user-http-request user :delete 403 path))))
      (testing "a non-admin reads none, as before"
        (mt/user-http-request :rasta :get 403 path)))
    (testing "and it stays as it was"
      (is (= before (stored))))))

(deftest hooks-without-feature-test
  (let [{:keys [id]} (saved! (request-discount))
        stored       #(t2/select-one :model/Action :id id)
        new-action   #(update (request-discount) :type keyword)
        unchecked    (assoc-in (:http_action (request-discount)) [:request :path] "@evil.example")]
    (mt/with-premium-features #{}
      (testing "without the data apps feature, an import creates and updates one without checking it"
        (let [[{imported-id :id}] (actions.models/create-actions!
                                   [(assoc (new-action)
                                           :http_action   unchecked
                                           :collection_id (:resource_collection_id http-actions.tu/*app*))]
                                   {:writer :import})]
          (is (= unchecked (t2/select-one-fn :http_action :model/Action :id imported-id))))
        (actions.models/update-actions! [{:id id :http_action unchecked}] {:writer :import})
        (is (= unchecked (:http_action (stored)))))
      (testing "an HTTP action has no parameters, as nothing computes them"
        (is (= [] (:parameters (actions/select-action :id id)))))
      (testing "running one is refused, whatever the grant"
        (is (=? {:status-code 402}
                (thrown #(mt/with-test-user :crowberto
                           (actions/execute-action! (actions/select-action :id id) {} {:http-grant :admin-test}))))))
      (testing "the list of actions leaves HTTP actions out"
        (is (not-any? (comp #{id} :id) (mt/user-http-request :crowberto :get 200 "action")))))))

(deftest query-action-without-feature-test
  (testing "a query action is created, read, listed, updated and deleted without the data apps feature"
    (mt/with-actions-enabled
      (mt/with-premium-features #{}
        (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "action"
                                                 {:name          "Rename venue"
                                                  :type          "query"
                                                  :dataset_query {:database (mt/id)
                                                                  :type     "native"
                                                                  :native   {:query "UPDATE venues SET name = 'x' WHERE id = 1"}}})
              path         (str "action/" id)]
          (is (=? {:id id :type "query"} (mt/user-http-request :crowberto :get 200 path)))
          (is (some #{id} (map :id (mt/user-http-request :crowberto :get 200 "action"))))
          (is (=? {:name "Renamed"} (mt/user-http-request :crowberto :put 200 path {:name "Renamed"})))
          (testing "while making it an HTTP action is refused, as only an import writes one"
            (mt/user-http-request :crowberto :put 403 path {:type "http_action"})
            (is (= :query (t2/select-one-fn :type :model/Action :id id))))
          (mt/user-http-request :crowberto :delete 204 path)
          (is (not (t2/exists? :model/Action :id id))))))))

(deftest admin-in-app-scope-test
  (let [action       (request-discount)
        {:keys [id]} (saved! action)
        path         (str "action/" id)]
    (testing "outside the data-app scope, an admin reads the definition"
      (is (=? {:http_action (:http_action action)} (mt/user-http-request :crowberto :get 200 path))))
    (testing "inside it, even an admin is refused"
      (mt/user-http-request :crowberto :get 403 path as-data-app))
    (testing "and the list leaves it out"
      (is (not-any? #{id} (map :id (mt/user-http-request :crowberto :get 200 "action" as-data-app
                                                         :type "http_action")))))))

(deftest read-policy-test
  (testing "a user who reads an app's collection can't read the HTTP action in it"
    (perms.test-util/with-restored-perms!
      (grant-app-collection-read!)
      (let [{:keys [id]} (saved! (request-discount))]
        (mt/user-http-request :rasta :get 403 (str "action/" id))
        (is (not-any? #{id} (map :id (mt/user-http-request :rasta :get 200 "action" :type "http_action"))))
        (testing "nor write it"
          (mt/user-http-request :rasta :put 403 (str "action/" id) {:name "mine"}))))))

(def ^:private sync-modes
  "A function for each remote sync mode that calls a thunk in it."
  {"without remote sync"         (fn [thunk] (thunk))
   "with remote sync read-write" (fn [thunk]
                                   (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly false)]
                                     (thunk)))
   "with remote sync read-only"  (fn [thunk]
                                   (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
                                     (thunk)))})

(deftest http-actions-are-read-only-test
  (testing "only an import writes an HTTP action, so even an admin can't create, change, move, archive or delete one"
    (mt/with-temp [:model/Collection {folder-id :id} {:namespace "data-actions"}]
      (let [{:keys [id] :as action} (saved! (request-discount))
            path                    (str "action/" id)
            stored                  #(t2/select-one :model/Action :id %)
            before                  (stored id)
            new-action              (request-discount)]
        (doseq [[mode in-mode] sync-modes]
          (testing mode
            (in-mode
             (fn []
               (is (false? (:can_write (mt/user-http-request :crowberto :get 200 path))))
               (testing "create"
                 (mt/user-http-request :crowberto :post 403 "action" new-action))
               (testing "rename"
                 (mt/user-http-request :crowberto :put 403 path {:name (str "a" (mt/random-name))}))
               (testing "edit the definition"
                 (mt/user-http-request :crowberto :put 403 path
                                       {:http_action (assoc-in (:http_action action) [:request :timeout_ms] 5000)}))
               (testing "move"
                 (mt/user-http-request :crowberto :put 403 path {:collection_id folder-id}))
               (testing "archive"
                 (mt/user-http-request :crowberto :put 403 path {:archived true}))
               (testing "delete"
                 (mt/user-http-request :crowberto :delete 403 path))))))
        (is (= before (stored id)))
        (is (not (t2/exists? :model/Action :name (:name new-action))))))))

(defn- listed!
  "The ids of the actions `GET /api/action` with `params` lists to an admin."
  [& params]
  (set (map :id (apply mt/user-http-request :crowberto :get 200 "action" params))))

(defn- item-ids
  "The ids of the actions in the items of the data app collection `collection-id` that `user` gets."
  [user collection-id]
  (set (keep #(when (= "action" (:model %)) (:id %))
             (:data (mt/user-http-request user :get 200 (str "collection/" collection-id "/items"))))))

(deftest list-filters-test
  (let [{:keys [id]} (saved! (request-discount))
        coll-id      (:resource_collection_id http-actions.tu/*app*)]
    (testing "the action list leaves HTTP actions out"
      (is (not (contains? (listed!) id))))
    (testing "an admin lists them by their type"
      (is (contains? (listed! :type "http_action") id)))
    (testing "an admin gets them in the items of their app's collection"
      (is (contains? (item-ids :crowberto coll-id) id)))
    (testing "a user who can read the app's collection doesn't, as only an admin can open them"
      (perms.test-util/with-restored-perms!
        (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
        (is (not (contains? (item-ids :rasta coll-id) id)))))))

(defn- listed-row
  "The row of the action `id` in the list `GET /api/action` with `args` gives `user`, nil when it isn't there."
  [user id & args]
  (some #(when (= id (:id %)) %) (apply mt/user-http-request user :get 200 "action" args)))

(deftest list-test
  (let [action       (request-discount)
        {:keys [id]} (saved! action)]
    (testing "an admin's list holds an HTTP action by its type, with its definition"
      (is (=? {:id id :type "http_action" :http_action (:http_action action)}
              (listed-row :crowberto id :type "http_action"))))
    (testing "and none without the type"
      (is (nil? (listed-row :crowberto id))))))

(deftest dependency-items-test
  (let [{:keys [id]} (saved! (request-discount))
        items        (fn [user superuser?]
                       (set (map :entity_id
                                 (t2/query ((:items (dependencies/spec :model/Action))
                                            {:user-id                       (mt/user->id user)
                                             :is-superuser?                 superuser?
                                             :include-archived              :exclude
                                             :include-personal-collections? false
                                             :include-internal?             false
                                             :include-sample-databases?     false})))))]
    (testing "the dependency lists hold an HTTP action for an admin"
      (is (contains? (items :crowberto true) id)))
    (testing "and not for a user who reads the app's collection that holds it"
      (perms.test-util/with-restored-perms!
        (grant-app-collection-read!)
        (is (not (contains? (items :rasta false) id)))))))

(defn- entity-edges!
  "The entities the dependency graph stores the entity `entity-type` `entity-id` as depending on, by type, once the
  dependency job ran with the data apps feature, which HTTP actions need."
  [entity-type entity-id]
  (deps.test/synchronously-run-dependency-job! #{:data-apps})
  (u/group-by :to_entity_type :to_entity_id conj #{}
              (t2/select :model/Dependency :from_entity_type (name entity-type) :from_entity_id entity-id)))

(defn- dependency-edges!
  "The entities the dependency graph stores the Action with `action-id` as depending on, by type, as
  [[entity-edges!]] reads them."
  [action-id]
  (entity-edges! :action action-id))

(defn- crm-service-id
  "The id of the test CRM's service."
  []
  (t2/select-one-pk :model/HttpService :entity_id crm-service-eid))

(defn- create-secret!
  "Create the secret `secret-name` of the test CRM's service with the write function, returning its id."
  [secret-name]
  (:id (first (http-request.models/create-http-request-secrets!
               [{:service_entity_id crm-service-eid
                 :name              secret-name
                 :value             "token-123"
                 :allowed_hosts     ["https://crm.example.com"]}]))))

(deftest used-names-kept-test
  (testing "a secret or a variable of its service that isn't set is kept for each name that HTTP actions use, so that
            it is an entity of the dependency graph"
    (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
      (let [unset           #(t2/select-fn-set :name % :service_entity_id crm-service-eid :value nil)
            _               (create-secret! "KEPT_CLASH_TOKEN")
            {action-id :id} (saved! (-> (request-discount)
                                        (assoc-in [:http_action :request :path] "/{{variables.kept_url}}/deals")
                                        (assoc-in [:http_action :request :headers]
                                                  {:X-Kept  "{{secrets.kept_token}}"
                                                   :X-Clash "{{secrets.kept_clash_token}}"})))]
        (testing "once an action that uses them is created"
          (is (set/subset? #{"crm_api_token" "kept_token"} (unset :model/HttpRequestSecret)))
          (is (set/subset? #{"crm_base_url" "kept_url"} (unset :model/HttpRequestVariable))))
        (testing "except a name that differs only in case from a stored one, which can't be created"
          ;; compared here, since MySQL and MariaDB match names ignoring case
          (is (not (contains? (t2/select-fn-set :name :model/HttpRequestSecret :service_entity_id crm-service-eid)
                              "kept_clash_token"))))
        (create-secret! "kept_token")
        (testing "once it is deleted, those that nobody uses go, but for those its service uses and those that are set"
          (actions.models/delete-actions! [action-id])
          (is (not (contains? (unset :model/HttpRequestVariable) "kept_url")))
          (is (contains? (unset :model/HttpRequestVariable) "crm_base_url"))
          (is (t2/exists? :model/HttpRequestSecret :service_entity_id crm-service-eid :name "kept_token")))))))

(deftest dependency-edges-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
      (let [{action-id :id} (saved! (assoc-in (request-discount) [:http_action :request :headers :X-Extra]
                                              "{{secrets.missing_token}}"))
            service-id      (crm-service-id)
            token-id        (create-secret! "crm_api_token")
            [{url-id :id}]  (http-request.models/create-http-request-variables!
                             [{:service_entity_id crm-service-eid
                               :name              "crm_base_url"
                               :value             "https://crm.example.com"}])
            missing-id      (t2/select-one-pk :model/HttpRequestSecret :service_entity_id crm-service-eid
                                              :name "missing_token")
            pending?        (fn [] [(deps.test/dependency-pending? :http-action-service service-id)
                                    (deps.test/dependency-pending? :action action-id)])]
        (testing "an HTTP action depends on its service only, which depends on the secrets and variables stored under
                 it, the row kept for a name that the action uses and that isn't set included"
          (is (= {:http-action-service #{service-id}} (dependency-edges! action-id)))
          (is (= {:http-action-secret #{token-id missing-id} :http-action-variable #{url-id}}
                 (entity-edges! :http-action-service service-id))))
        (testing "setting a secret that isn't set keeps its row, so nothing is stale"
          (is (= missing-id (create-secret! "missing_token")))
          (is (= [false false] (pending?))))
        (testing "renaming a secret, or changing values and allowed hosts, makes nothing stale"
          (http-request.models/update-http-request-secrets! [{:id token-id :name "other_token"}])
          (http-request.models/update-http-request-secrets! [{:id token-id :value "token-456"}])
          (http-request.models/update-http-request-secrets! [{:id            token-id
                                                              :value         "token-789"
                                                              :allowed_hosts ["https://other.example.com"]}])
          (http-request.models/update-http-request-variables! [{:id url-id :value "https://other.example.com"}])
          (is (= [false false] (pending?))))))))

(deftest service-dependency-edges-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
      (mt/with-temp [:model/HttpService {service-id :id service-eid :entity_id :as service}
                     {:name    "Edges"
                      :request {:url     "{{variables.edges_url}}"
                                :headers {:Authorization "Bearer {{secrets.edges_token}}"}}}]
        (let [{action-id :id}    (saved! (assoc-in (request-discount) [:http_action :service] service-eid))
              create!            (fn [model-create! value-name]
                                   (:id (first (model-create! [{:service_entity_id service-eid
                                                                :name              value-name
                                                                :value             "value-1"}]))))
              create-secret!     (fn [value-name]
                                   (create! #(http-request.models/create-http-request-secrets!
                                              (mapv (fn [row] (assoc row :allowed_hosts ["https://edges.example.com"])) %))
                                            value-name))
              token-id           (create-secret! "edges_token")
              extra-id           (create-secret! "edges_extra")
              url-id             (create! http-request.models/create-http-request-variables! "edges_url")
              pending?           (fn [] [(deps.test/dependency-pending? :http-action-service service-id)
                                         (deps.test/dependency-pending? :action action-id)])]
          (testing "a service depends on every secret and variable stored under it, used or not"
            (is (= {:http-action-secret #{token-id extra-id} :http-action-variable #{url-id}}
                   (entity-edges! :http-action-service service-id))))
          (testing "an HTTP action of it depends on it only"
            (is (= {:http-action-service #{service-id}} (dependency-edges! action-id))))
          (testing "changing its request or description, or renaming a value, makes nothing stale"
            (http-request.models/update-http-services!
             [{:id      service-id
               :request (assoc-in (:request service) [:headers :X-Extra] "{{secrets.edges_extra}}")}])
            (http-request.models/update-http-services! [{:id service-id :description "Changed"}])
            (http-request.models/update-http-request-secrets! [{:id extra-id :name "edges_other"}])
            (is (= [false false] (pending?))))
          (testing "deleting a value makes it stale, and the job drops its edge"
            (http-request.models/delete-http-request-secrets! [extra-id])
            (is (deps.test/dependency-pending? :http-action-service service-id))
            (is (= {:http-action-secret #{token-id} :http-action-variable #{url-id}}
                   (entity-edges! :http-action-service service-id))))
          (testing "creating one makes it stale, and the job adds its edge"
            (let [new-id (create-secret! "edges_new")]
              (is (deps.test/dependency-pending? :http-action-service service-id))
              (is (= {:http-action-secret #{token-id new-id} :http-action-variable #{url-id}}
                     (entity-edges! :http-action-service service-id)))
              (http-request.models/delete-http-request-secrets! [new-id])))
          (testing "a value of another service with the same name is never its dependency"
            (http-request.models/create-http-request-secrets!
             [{:service_entity_id crm-service-eid
               :name              "edges_token"
               :value             "token-123"
               :allowed_hosts     ["https://crm.example.com"]}])
            (is (= {:http-action-secret #{token-id} :http-action-variable #{url-id}}
                   (entity-edges! :http-action-service service-id)))))))))

(deftest service-nodes-visibility-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (let [{action-id :id :as action} (saved! (request-discount))
          service-id                 (crm-service-id)]
      (dependency-edges! action-id)
      (testing "a superuser sees the actions of a service, and the service in the graph of an action"
        (is (=? [{:id action-id :type "action" :data {:name (:name action)}}]
                (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                      :id service-id :type "http-action-service")))
        (is (=? {:data {:name "CRM"}}
                (u/seek #(= ["http-action-service" service-id] [(:type %) (:id %)])
                        (:nodes (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                      :id action-id :type "action"))))))
      (testing "anyone else sees no service"
        (mt/user-http-request :rasta :get 403 "ee/dependencies/graph/dependents"
                              :id service-id :type "http-action-service")))))

(deftest secret-nodes-visibility-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
      (let [{action-id :id} (saved! (request-discount))
            token-id        (create-secret! "crm_api_token")
            unused-id       (create-secret! "unused_token")
            orphan-id       (:id (first (http-request.models/create-http-request-secrets!
                                         [{:service_entity_id "orphanservicehttpact1"
                                           :name              "orphan_token"
                                           :value             "token-123"
                                           :allowed_hosts     ["https://crm.example.com"]}])))
            _               (dependency-edges! action-id)
            unreferenced    (fn [user]
                              (into #{}
                                    (map (juxt :type :id))
                                    (:data (mt/user-http-request user :get 200 "ee/dependencies/graph/unreferenced"
                                                                 :types "http-action-secret"
                                                                 :types "http-action-variable"))))]
        (testing "a superuser sees the service a secret is stored under as its only user, and the secret in the graph
                 of an action of the service"
          (is (= #{["http-action-service" (crm-service-id) "CRM"]}
                 (into #{}
                       (map (juxt :type :id (comp :name :data)))
                       (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                             :id token-id :type "http-action-secret"))))
          (let [node (u/seek #(= ["http-action-secret" token-id] [(:type %) (:id %)])
                             (:nodes (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                           :id action-id :type "action")))]
            (is (=? {:data {:name "crm_api_token"}} node))
            (testing "with the id of its service, whose page it opens on"
              (is (= (crm-service-id) (get-in node [:data :service_id]))))
            (is (not (contains? (:data node) :value))))
          (testing "a secret of no service is unreferenced, one no request uses is not"
            (is (contains? (unreferenced :crowberto) ["http-action-secret" orphan-id]))
            (is (not (contains? (unreferenced :crowberto) ["http-action-secret" unused-id])))))
        (testing "anyone else sees no secret"
          (mt/user-http-request :rasta :get 403 "ee/dependencies/graph/dependents"
                                :id token-id :type "http-action-secret")
          (is (= #{} (unreferenced :rasta))))))))

(deftest users-of-a-written-secret-or-variable-test
  (testing "GET /graph/dependents and /graph of a secret or variable compute what a write left pending of the services
           first, on a node whose scheduler runs too, so they read its users right after the write"
    (mt/with-premium-features #{:data-apps :dependencies}
      (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable :model/Dependency :model/DependencyStatus]
        (tu/do-with-unstarted-temp-scheduler!
         (fn []
           (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly false)]
             (let [{action-id :id} (saved! (request-discount))
                   service-id      (crm-service-id)
                   users           (fn [type id]
                                     (into #{}
                                           (map (juxt :type :id))
                                           (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                                                 :id id :type type)))
                   counts          (fn [type id]
                                     (-> (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                               :id id :type type)
                                         :nodes first :dependents_count))
                   _               (dependency-edges! action-id)
                   token-id        (create-secret! "crm_other_token")]
               (testing "a created secret"
                 (testing "is read as stored in read-only mode"
                   (mt/with-temporary-setting-values [read-only-mode true]
                     (is (= #{} (users "http-action-secret" token-id)))))
                 (mt/with-temp [:model/Card {card-id :id} {}]
                   (is (= {:http-action-service 1} (counts "http-action-secret" token-id)))
                   (is (= #{["http-action-service" service-id]} (users "http-action-secret" token-id)))
                   (testing "which leaves the other pending entities to the job"
                     (is (deps.test/dependency-pending? :card card-id)))))
               (testing "a created variable"
                 (let [[{url-id :id}] (http-request.models/create-http-request-variables!
                                       [{:service_entity_id crm-service-eid
                                         :name              "crm_region"
                                         :value             "eu"}])]
                   (is (= {:http-action-service 1} (counts "http-action-variable" url-id)))
                   (is (= #{["http-action-service" service-id]} (users "http-action-variable" url-id)))))))))))))

(deftest definitionless-action-broken-test
  (testing "an HTTP action whose row holds no definition is broken"
    (let [id (t2/insert-returning-pk! :action {:type       "http_action"
                                               :name       (str "a" (mt/random-name))
                                               :entity_id  (u/generate-nano-id)
                                               :created_at [:now]
                                               :updated_at [:now]})]
      (is (=? {:error-code "not-configured" :message #".*needs its http_action.*"}
              (mt/user-http-request :crowberto :post 400 "ee/http-action/test" {:action_id id}))))))

(deftest public-uuid-refused-test
  (mt/with-temporary-setting-values [enable-public-sharing true]
    (let [{:keys [id]} (saved! (request-discount))]
      (testing "an HTTP action can't be made public"
        (mt/user-http-request :crowberto :post 400 (format "action/%d/public_link" id))
        (is (nil? (t2/select-one-fn :public_uuid :model/Action :id id))))
      (testing "nor written with a public UUID"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"HTTP action"
                              (actions.models/update-actions! [{:id id :public_uuid (str (random-uuid))}]
                                                              {:writer :import})))))))

(deftest usages-test
  (testing "an HTTP action uses the secrets and variables of its service that its request, merged with the service's,
           names"
    (let [discount (saved! (request-discount))
          usages   (get (http-request/usages :actions) crm-service-eid)
          item     {:id (:id discount) :name (:name discount)}]
      (is (some #{item} (get-in usages [:secrets "crm_api_token"])))
      (is (some #{item} (get-in usages [:variables "crm_base_url"])))
      (is (not-any? #{item} (get-in usages [:secrets "crm_base_url"])))
      (is (every? #(= #{:id :name} (set (keys %)))
                  (concat (mapcat val (:secrets usages)) (mapcat val (:variables usages))))))))

(deftest write-statement-counts-test
  (testing "creating HTTP actions runs as many statements for 2 as for 6"
    (let [create  (fn [n]
                    (actions.models/create-actions!
                     (mapv (fn [_] (-> (request-discount)
                                       (update :type keyword)
                                       (assoc :collection_id (:resource_collection_id http-actions.tu/*app*))))
                           (range n))))
          counted (fn [n] (events.tu/statement-count! #(create n)))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))
