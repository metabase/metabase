(ns ^:synchronized metabase-enterprise.http-actions.http-action-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.http-actions.parameter :as parameter]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu
    :refer [call! crm-service-eid graphql-action request-discount saved! thrown with-crm-service]]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.models :as http-request.models]
   [metabase.actions.core :as actions]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.test-util :as events.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (mt/with-model-cleanup [:model/Action]
                          (with-crm-service
                            (thunk))))))

(def ^:private as-data-app
  "Request options that mark a request as a data app's."
  {:request-options {:headers {"x-metabase-client" "data-app"}}})

(defn- grant-data-actions-root-read!
  "Let every user read the data actions root, which holds the HTTP actions saved without a collection."
  []
  (perms/grant-collection-read-permissions! (perms/all-users-group)
                                            (assoc collection/root-collection :namespace (name collection/data-actions-ns))))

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
      (let [selected (actions/select-action :id id)]
        (is (=? {:id id :name (:name action) :type :http_action :http_action (:http_action action)} selected))
        (is (= (parameter/computed-parameters (:http_action action)) (:parameters selected)))))))

(defn- import-errors!
  "The `:errors` of the 400 that importing `action` gives."
  [action]
  (:errors (thrown #(saved! action))))

(defn- import-update!
  "Apply `changes` to the action with `id` as an import does."
  [id changes]
  (actions.models/update-actions! [(assoc changes :id id)] {:writer :import}))

(deftest validation-test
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

(deftest graphql-defaults-test
  (testing "an answer with data and errors fails by default"
    (http-actions.tu/do-with-http-action!
     (graphql-action {:result {:a {:path "data.a" :type "integer"}}})
     (constantly (http-actions.tu/json-response 200 {:data {:a 1} :errors [{:message "x"}]}))
     (fn [action _requests]
       (is (= {:message "x" :error-code "upstream-rejected" :upstream-status 200}
              (:body (call! :rasta 400 action {:team "ENG" :first 5}))))))))

(def ^:private placement-message
  "The 400 message of an HTTP action outside the data actions namespace."
  "An HTTP action must be in a data actions collection.")

(deftest placement-test
  (mt/with-temp [:model/Collection {folder-id :id}   {:namespace "data-actions" :name "Discounts"}
                 :model/Collection {app-coll-id :id} {:namespace "data-apps"}
                 :model/Collection {regular-id :id}  {}]
    (testing "an HTTP action goes in a data actions folder or the data actions root"
      (is (= folder-id (:collection_id (saved! (assoc (request-discount) :collection_id folder-id)))))
      (is (nil? (:collection_id (saved! (request-discount))))))
    (doseq [[where collection-id] [["a data app's collection" app-coll-id]
                                   ["a regular collection" regular-id]]]
      (testing (str "an HTTP action can't go in " where)
        (is (=? {:status-code 400 :message placement-message :errors {:collection_id placement-message}}
                (thrown #(saved! (assoc (request-discount) :collection_id collection-id)))))))))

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

(deftest archive-keeps-stored-definition-test
  (testing "archiving and restoring an HTTP action don't check its stored definition, which a later rule may refuse"
    (let [{:keys [id]} (saved! (request-discount))
          stored       #(t2/select-one :model/Action :id id)]
      (t2/update! :action :id id {:http_action (json/encode (assoc-in (:http_action (request-discount))
                                                                      [:request :timeout_ms] 40000))})
      (import-update! id {:archived true})
      (is (:archived (stored)))
      (import-update! id {:archived false})
      (is (not (:archived (stored))))
      (import-update! id {:description "Now described"})
      (is (= "Now described" (:description (stored))))
      (testing "while a rename checks it"
        (is (=? {:errors {:http_action.request.timeout_ms some?}}
                (thrown #(import-update! id {:name (str "a" (mt/random-name))}))))))))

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
        (let [[{imported-id :id}] (actions.models/create-actions! [(assoc (new-action) :http_action unchecked)]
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
  (testing "a user who reads the data actions root can't read the HTTP action in it"
    (perms.test-util/with-restored-perms!
      (grant-data-actions-root-read!)
      (let [{:keys [id]} (saved! (request-discount))]
        (mt/user-http-request :rasta :get 403 (str "action/" id))
        (is (not-any? #{id} (map :id (mt/user-http-request :rasta :get 200 "action" :type "http_action"))))))))

(deftest http-actions-are-read-only-test
  (testing "only an import writes an HTTP action, so even an admin can't create, change, move, archive or delete one"
    (mt/with-temp [:model/Collection {other-id :id} {}]
      (let [{:keys [id] :as action} (saved! (request-discount))
            {archived :id}          (saved! (request-discount))
            _                       (import-update! archived {:archived true})
            path                    (str "action/" id)
            stored                  #(t2/select-one :model/Action :id %)
            before                  (stored id)
            archived-before         (stored archived)
            new-action              (request-discount)]
        (is (false? (:can_write (mt/user-http-request :crowberto :get 200 path))))
        (testing "create"
          (mt/user-http-request :crowberto :post 403 "action" new-action))
        (testing "rename"
          (mt/user-http-request :crowberto :put 403 path {:name (str "a" (mt/random-name))}))
        (testing "edit the definition"
          (mt/user-http-request :crowberto :put 403 path
                                {:http_action (assoc-in (:http_action action) [:request :timeout_ms] 5000)}))
        (testing "move"
          (mt/user-http-request :crowberto :put 403 path {:collection_id other-id}))
        (testing "archive"
          (mt/user-http-request :crowberto :put 403 path {:archived true}))
        (testing "delete"
          (mt/user-http-request :crowberto :delete 403 path))
        (is (= before (stored id)))
        (is (= archived-before (stored archived)))
        (is (not (t2/exists? :model/Action :name (:name new-action))))))))

(defn- item-ids
  "The ids of the actions in the items of the data actions collection `collection-id`, `root` for the root, that
  `user` gets."
  [user collection-id]
  (set (keep #(when (= "action" (:model %)) (:id %))
             (:data (mt/user-http-request user :get 200 (str "collection/" collection-id "/items")
                                          :namespace "data-actions")))))

(deftest list-filters-test
  (mt/with-temp [:model/Collection {coll-id :id} {:namespace "data-actions"}]
    (let [action       (assoc (request-discount) :collection_id coll-id)
          {:keys [id]} (saved! action)]
      (testing "the action list leaves HTTP actions out"
        (is (not-any? (comp #{id} :id) (mt/user-http-request :crowberto :get 200 "action"))))
      (testing "an admin lists them by their type, with their definition"
        (is (=? [{:id id :type "http_action" :http_action (:http_action action)}]
                (filter (comp #{id} :id) (mt/user-http-request :crowberto :get 200 "action" :type "http_action")))))
      (testing "an admin gets them in the items of their data actions folder"
        (is (contains? (item-ids :crowberto coll-id) id)))
      (testing "a user who can read the folder doesn't, as only an admin can open them"
        (perms.test-util/with-restored-perms!
          (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id)
          (is (not (contains? (item-ids :rasta coll-id) id))))))))

(defn- listed-row
  "The row of the action `id` in the list `GET /api/action` with `args` gives `user`, nil when it isn't there."
  [user id & args]
  (some #(when (= id (:id %)) %) (apply mt/user-http-request user :get 200 "action" args)))

(deftest include-http-list-test
  (let [action       (request-discount)
        {:keys [id]} (saved! action)]
    (testing "with include-http, an admin's list holds HTTP actions with their definitions"
      (is (=? {:id id :type "http_action" :http_action (:http_action action)}
              (listed-row :crowberto id :include-http true))))))

(deftest template-names-test
  (testing "an HTTP action comes with the names that its request, merged with its service's, uses, each sorted"
    (let [{:keys [id]} (saved! (request-discount))
          expected     {:params    ["deal_id" "discount_pct" "priority" "reason" "source"]
                        :secrets   ["crm_api_token"]
                        :variables ["crm_base_url"]}]
      (is (= expected (:template_names (mt/user-http-request :crowberto :get 200 (str "action/" id)))))
      (is (= expected (:template_names (listed-row :crowberto id :include-http true))))))
  (testing "and with null for one that is broken"
    (let [{:keys [id]} (saved! (assoc-in (request-discount) [:http_action :service] "missingservice0000001"))
          action       (mt/user-http-request :crowberto :get 200 (str "action/" id))]
      (is (=? {:status {:status "broken"}} action))
      (is (contains? action :template_names))
      (is (nil? (:template_names action))))))

(deftest include-http-without-feature-test
  (let [action       (request-discount)
        {:keys [id]} (saved! action)]
    (mt/with-premium-features #{}
      (testing "without the data apps feature, an admin's list with include-http holds an HTTP action without its
               definition, so the tree can show it locked"
        (let [row (listed-row :crowberto id :include-http true)]
          (is (=? {:id id :type "http_action" :name (:name action) :collection_id nil} row))
          (is (not (contains? row :http_action))))))))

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
    (testing "and not for a user who reads the data actions root that holds it"
      (perms.test-util/with-restored-perms!
        (grant-data-actions-root-read!)
        (is (not (contains? (items :rasta false) id)))))))

(defn- entity-edges!
  "The entities the dependency graph stores the entity `entity-type` `entity-id` as depending on, by type, once the
  dependency job ran with the data apps feature, which HTTP actions need."
  [entity-type entity-id]
  (mt/with-additional-premium-features #{:data-apps}
    (deps.test/synchronously-run-dependency-job!))
  (u/group-by :to_entity_type :to_entity_id conj #{}
              (t2/select :model/Dependency :from_entity_type (name entity-type) :from_entity_id entity-id)))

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
            pending?        (fn [] [(deps.test/dependency-pending? :http-action-service service-id)
                                    (deps.test/dependency-pending? :action action-id)])]
        (testing "an HTTP action depends on its service only, which depends on the secrets and variables stored under
                 it, and not on a name that the action uses and no row has"
          (is (= {:http-action-service #{service-id}} (entity-edges! :action action-id)))
          (is (= {:http-action-secret #{token-id} :http-action-variable #{url-id}}
                 (entity-edges! :http-action-service service-id))))
        (testing "changing values and allowed hosts makes nothing stale"
          (http-request.models/update-http-request-secrets! [{:id token-id :value "token-456"}])
          (http-request.models/update-http-request-secrets! [{:id            token-id
                                                              :value         "token-789"
                                                              :allowed_hosts ["https://other.example.com"]}])
          (http-request.models/update-http-request-variables! [{:id url-id :value "https://other.example.com"}])
          (is (= [false false] (pending?))))))))

(deftest service-dependency-edges-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestVariable]
      (mt/with-temp [:model/HttpService {service-id :id service-eid :entity_id}
                     {:name    "Edges"
                      :request {:url     "{{variables.edges_url}}"
                                :headers {:Authorization "Bearer {{secrets.edges_token}}"}}}]
        (let [_                  (saved! (assoc-in (request-discount) [:http_action :service] service-eid))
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
              url-id             (create! http-request.models/create-http-request-variables! "edges_url")]
          (testing "a service depends on every secret and variable stored under it, used or not"
            (is (= {:http-action-secret #{token-id extra-id} :http-action-variable #{url-id}}
                   (entity-edges! :http-action-service service-id))))
          (testing "deleting a value drops its edge"
            (http-request.models/delete-http-request-secrets! [extra-id])
            (is (= {:http-action-secret #{token-id} :http-action-variable #{url-id}}
                   (entity-edges! :http-action-service service-id))))
          (testing "creating one adds its edge"
            (let [new-id (create-secret! "edges_new")]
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
      (entity-edges! :action action-id)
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
            _               (entity-edges! :action action-id)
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

(deftest archived-actions-are-not-dependents-test
  (mt/with-premium-features #{:data-apps :dependencies}
    (let [{kept-id :id}     (saved! (request-discount))
          {archived-id :id} (saved! (assoc (request-discount) :name "requestArchivedDiscount"))
          archive!          #(import-update! archived-id {:archived %})
          dependents        #(into #{}
                                   (map :id)
                                   (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                                         :id (crm-service-id) :type "http-action-service"
                                                         :dependent-types "action"))]
      (archive! true)
      (entity-edges! :action kept-id)
      (testing "an archived action is not among the actions of a service"
        (is (= #{kept-id} (dependents))))
      (testing "and is again once restored"
        (archive! false)
        (entity-edges! :action kept-id)
        (is (= #{kept-id archived-id} (dependents)))))))

(deftest service-action-count-test
  (testing "a service counts the actions that name it, as its secrets and variables list them: archived ones left out"
    (let [action-count #(:action_count (mt/user-http-request :crowberto :get 200
                                                             (str "ee/http-service/" (crm-service-id))))
          before       (action-count)
          {:keys [id]} (saved! (request-discount))]
      (is (= (inc before) (action-count)))
      (import-update! id {:archived true})
      (is (= before (action-count))))))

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
          usages   (get (http-request/usages) crm-service-eid)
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
                     (mapv (fn [_] (-> (request-discount) (update :type keyword))) (range n))))
          counted (fn [n] (events.tu/statement-count! #(create n)))]
      (counted 1)
      (is (= (counted 2) (counted 6))))))
