(ns metabase.actions.http-test
  (:require
   [clojure.test :refer :all]
   [metabase.actions.core :as actions]
   [metabase.actions.http :as actions.http]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
   [metabase.events.test-util :as events.tu]
   [metabase.http-request.core :as http-request]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(def ^:private request-discount
  "The test backend's `actions/request_discount.yaml`, as the API takes it."
  {:name        "requestDiscount"
   :description "Send a discount request to the test CRM for approval"
   :type        "http_action"
   :http_action {:parameters [{:slug "deal_id" :type "integer" :required true}
                              {:slug "discount_pct" :type "number" :required true :min 0 :max 50}
                              {:slug "reason" :type "string" :max_length 500}
                              {:slug "priority" :type "enum" :values ["low" "normal" "high"] :default "normal"}]
                 :secrets    ["crm_api_token"]
                 :env        ["crm_base_url"]
                 :request    {:method        "POST"
                              :url           "{{env.crm_base_url}}/api/v2/deals/{{params.deal_id}}/discounts"
                              :headers       {:Authorization     "Bearer {{secrets.crm_api_token}}"
                                              :X-Idempotency-Key "{{request.id}}"}
                              :query         {:source "metabase"}
                              :body          {:type    "json"
                                              :content {:discount     "{{params.discount_pct}}"
                                                        :reason       "{{params.reason}}"
                                                        :priority     "{{params.priority}}"
                                                        :requested_by {:id "{{user.id}}" :email "{{user.email}}"}}}
                              :timeout_ms    10000
                              :sign_identity true}
                 :response   {:success_status [201]
                              :error_message  "error.message"
                              :result         {:request_id  {:path "id" :type "string"}
                                               :status      {:type "enum" :values ["approved" "pending_approval"]}
                                               :approved_by "string"}}}})

(def ^:private file-bug-report
  "The test backend's `actions/file_bug_report.yaml`, a template action, as the API takes it, binding its token slot to
  another secret."
  {:name                 "fileBugReport"
   :type                 "http_action_provider"
   :http_action_provider {:template   "github/create_issue"
                          :config     {:owner "metabase" :repo "support"}
                          :secrets    {:github_token "github_token_support"}
                          :parameters {:title {:max_length 120}}}})

(defn- named
  "`action` with a name no other action has."
  [action]
  (assoc action :name (str "a" (mt/random-name))))

(defn- create!
  "Create `action` through the API as an admin, expecting `status`, 200 by default."
  ([action]
   (create! action 200))
  ([action status]
   (mt/user-http-request :crowberto :post status "action" action)))

(def ^:private as-data-app
  "Request options that mark a request as a data app's."
  {:request-options {:headers {"x-metabase-client" "data-app"}}})

(defn- data-actions-root
  "The data actions root Collection, for granting permissions on it."
  []
  (assoc collection/root-collection :namespace (name collection/data-actions-ns)))

(defn- thrown-data
  "The ex-data of what `thunk` throws, or nil when it returns."
  [thunk]
  (try
    (thunk)
    nil
    (catch ExceptionInfo e
      (ex-data e))))

(deftest insert-and-select-test
  (testing "an http_action round-trips, with NULL parameters, mappings and settings stored and its parameters computed"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [action (named request-discount)
              {:keys [id]} (create! action)]
          (is (= {:parameters nil :parameter_mappings nil :visualization_settings nil :http_action_provider nil}
                 (t2/query-one {:select [:parameters :parameter_mappings :visualization_settings :http_action_provider]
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
                                  :name     "Deal Id"
                                  :type     :number/=
                                  :target   [:variable [:template-tag "deal_id"]]
                                  :required true}
                                 {:id "discount_pct" :type :number/= :required true}
                                 {:id "reason" :type :string/= :required false}
                                 {:id                   "priority"
                                  :type                 :string/=
                                  :values_source_type   :static-list
                                  :values_source_config {:values ["low" "normal" "high"]}}]}
                  (actions/select-action :id id)))))))
  (testing "parameters map their types, and a hidden one is left out"
    (is (= [{:id "flag" :slug "flag" :name "Flag" :type :boolean/= :target [:variable [:template-tag "flag"]]
             :required false}
            {:id "day" :slug "day" :name "Day" :type :date/single :target [:variable [:template-tag "day"]]
             :required false}
            {:id "at" :slug "at" :name "When" :type :date/single :target [:variable [:template-tag "at"]]
             :required true}]
           (actions.http/computed-parameters
            {:parameters [{:slug "flag" :type "boolean"}
                          {:slug "day" :type "date"}
                          {:slug "fixed" :type "string" :hidden true :default "x"}
                          {:slug "at" :type "datetime" :name "When" :required true}]}))))
  (testing "a template action is stored too"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [action (named file-bug-report)
              {:keys [id]} (create! action)]
          (is (=? {:type                 :http_action_provider
                   :http_action          nil
                   :http_action_provider (:http_action_provider action)}
                  (actions/select-action :id id))))))))

(defn- error-keys!
  "The keys of the `:errors` of the 400 that creating `action` gives."
  [action]
  (set (keys (:errors (create! action 400)))))

(deftest validation-matrix-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [valid   (named request-discount)
            request (fn [f & args] (named (apply update-in valid [:http_action :request] f args)))]
        (testing "the fixture itself is valid"
          (create! valid))
        (testing "each rule refuses the definition, naming where"
          (are [k action] (contains? (error-keys! action) k)
            :http_action.secrets
            (request assoc-in [:headers :X-Key] "{{secrets.undeclared}}")

            :http_action.env
            (request assoc :url "{{env.undeclared}}/x")

            :http_action.parameters
            (request assoc-in [:query :q] "{{params.undeclared}}")

            :http_action.request.url
            (request assoc :url "https://{{params.deal_id}}.example.com/x")

            :http_action.request.body
            (request assoc :method "GET")

            :http_action.response.error_message
            (named (assoc-in valid [:http_action :response :error_message] "errors.0.text"))

            :name
            (assoc valid :name "9x")

            :collection_id
            (named (assoc valid :collection_id (t2/select-one-pk :model/Collection
                                                                 :personal_owner_id (mt/user->id :crowberto))))

            :http_action.request.timeout_ms
            (request assoc :timeout_ms 40000)

            (keyword "http_action.request.headers.Bad Name")
            (request assoc :headers {(keyword "Bad Name") "x"})

            :http_action.request.headers.X-B
            (request assoc :headers {:X-B "a\r\nHost: evil"})

            :http_action.request.url
            (request assoc :url "{{env.crm_base_url}}/{{user.password}}")

            :http_action.request.url
            (request assoc :url "{{env.crm_base_url}}/{{foo.x}}")

            :http_action.request
            (request assoc :url "{{env.crm_base_url}}/{{config.x}}")

            :http_action.request.body
            (request update :body dissoc :type)

            :http_action.request.body.content
            (request update :body dissoc :content)

            :http_action.request.body.content
            (request assoc :body {:type "form" :content "a=b"})

            :http_action.request.method
            (request assoc :method "TRACE")

            :http_action.request.url
            (request assoc :url "ftp://crm.example.com/{{params.deal_id}}")

            :http_action.request.query
            (request assoc :url "{{env.crm_base_url}}/x?source=web")

            :http_action.parameters
            (named (update-in valid [:http_action :parameters] conj {:slug "deal_id" :type "string"}))

            (keyword "http_action.parameters[3]")
            (named (assoc-in valid [:http_action :parameters 3]
                             {:slug "priority" :type "enum" :values ["low"] :hidden true}))

            (keyword "http_action.parameters[0].max_length")
            (named (assoc-in valid [:http_action :parameters 0 :max_length] 5))

            :http_action_provider
            (named (assoc valid :http_action_provider (:http_action_provider file-bug-report)))

            :http_action_provider.template
            (named (assoc-in file-bug-report [:http_action_provider :template] "create_issue"))

            :http_action_provider.secrets.github_token
            (named (assoc-in file-bug-report [:http_action_provider :secrets :github_token] "github token"))))
        (testing "a duplicate name, ignoring case"
          (is (contains? (error-keys! (update valid :name #(.toUpperCase ^String %))) :name)))
        (testing "the write function checks the definition, so an import does too"
          (is (=? {:status-code 400 :errors {:http_action.secrets some?}}
                  (thrown-data #(actions.models/create-actions! [(-> (named request-discount)
                                                                     (update :type keyword)
                                                                     (assoc-in [:http_action :request :headers :X-Key]
                                                                               "{{secrets.undeclared}}"))]
                                                                {:writer :import})))))))))

(deftest update-test
  (testing "PUT replaces the definition, checks it, and keeps an HTTP action one"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [{:keys [id]} (create! (named request-discount))
              path         (str "action/" id)
              definition   (assoc-in (:http_action request-discount) [:request :method] "PUT")]
          (is (=? {:http_action {:request {:method "PUT"}}}
                  (mt/user-http-request :crowberto :put 200 path {:http_action definition})))
          (is (=? {:name "renamed"} (mt/user-http-request :crowberto :put 200 path {:name "renamed"})))
          (is (=? {:errors {:http_action.secrets some?}}
                  (mt/user-http-request :crowberto :put 400 path
                                        {:http_action (assoc-in definition [:request :headers :X-Key]
                                                                "{{secrets.x}}")})))
          (is (=? {:errors {:type some?}}
                  (mt/user-http-request :crowberto :put 400 path {:type "query"}))))))))

(deftest non-http-action-has-no-definition-test
  (testing "a query action can't be given the definition of an HTTP action"
    (mt/with-temp [:model/Action {:keys [id]} {:name "Plain" :type :query}]
      (testing "through the API"
        (is (=? {:errors {:http_action some?}}
                (mt/user-http-request :crowberto :put 400 (str "action/" id)
                                      {:http_action (:http_action request-discount)}))))
      (testing "or by an import, which updates"
        (is (=? {:status-code 400 :errors {:http_action_provider some?}}
                (thrown-data #(actions.models/update-actions!
                               [{:id id :http_action_provider (:http_action_provider file-bug-report)}]
                               {:writer :import})))))
      (is (= {:http_action nil :http_action_provider nil}
             (t2/select-one [:model/Action :http_action :http_action_provider] :id id)))))
  (testing "or by an import that creates it"
    (mt/with-model-cleanup [:model/Action]
      (is (=? {:status-code 400 :errors {:http_action some?}}
              (thrown-data #(actions.models/create-actions! [{:name        "Plain"
                                                              :type        :query
                                                              :http_action (:http_action request-discount)}]
                                                            {:writer :import})))))))

(deftest archive-keeps-stored-definition-test
  (testing "archiving and restoring an HTTP action don't check its stored definition, which a later rule may refuse"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [{:keys [id]} (create! (named request-discount))
              path         (str "action/" id)]
          (t2/update! :action :id id {:http_action (json/encode (assoc-in (:http_action request-discount)
                                                                          [:request :timeout_ms] 40000))})
          (is (=? {:archived true} (mt/user-http-request :crowberto :put 200 path {:archived true})))
          (is (=? {:archived false} (mt/user-http-request :crowberto :put 200 path {:archived false})))
          (is (=? {:description "Now described"}
                  (mt/user-http-request :crowberto :put 200 path {:description "Now described"})))
          (testing "while a rename checks it"
            (is (=? {:errors {:http_action.request.timeout_ms some?}}
                    (mt/user-http-request :crowberto :put 400 path {:name (str "a" (mt/random-name))})))))))))

(deftest dashcard-hides-http-action-test
  (testing "a dashcard that points at an HTTP action shows no action, so no reader of the dashboard sees its definition"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [{action-id :id} (create! (named request-discount))]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard _                  {:dashboard_id dashboard-id :action_id action-id}]
            (doseq [user [:rasta :crowberto]]
              (testing user
                (let [[dashcard] (:dashcards (mt/user-http-request user :get 200 (str "dashboard/" dashboard-id)))]
                  (is (= action-id (:action_id dashcard)))
                  (is (not (contains? dashcard :action))))))))))))

(deftest feature-gating-test
  (mt/with-model-cleanup [:model/Action]
    (testing "without the data apps feature, creating an HTTP action is refused"
      (mt/with-premium-features #{}
        (create! (named request-discount) 402)))
    (let [{:keys [id]} (mt/with-premium-features #{:data-apps}
                         (create! (named request-discount)))
          path         (format "action/%d/execute" id)]
      (testing "and so is running one"
        (mt/with-premium-features #{}
          (mt/user-http-request :crowberto :post 402 path {:parameters {}})))
      (testing "with the feature, running one still needs a grant"
        (mt/with-premium-features #{:data-apps}
          (is (=? {:error-code "not-allowed"}
                  (mt/user-http-request :crowberto :post 403 path {:parameters {}}))))))))

(deftest admin-in-app-scope-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [action       (named request-discount)
            {:keys [id]} (create! action)
            path         (str "action/" id)]
        (testing "outside the data-app scope, an admin reads the definition"
          (is (=? {:http_action (:http_action action)} (mt/user-http-request :crowberto :get 200 path))))
        (testing "inside it, even an admin is refused"
          (mt/user-http-request :crowberto :get 403 path as-data-app))
        (testing "and the list leaves it out"
          (is (not-any? #{id} (map :id (mt/user-http-request :crowberto :get 200 "action" as-data-app
                                                             :type "http_action")))))))))

(deftest read-policy-test
  (testing "a user with read on the data actions root can't read an HTTP action"
    (mt/with-premium-features #{:data-apps}
      (perms.test-util/with-restored-perms!
        (mt/with-model-cleanup [:model/Action]
          (perms/grant-collection-read-permissions! (perms/all-users-group) (data-actions-root))
          (let [{:keys [id]} (create! (named request-discount))]
            (mt/user-http-request :rasta :get 403 (str "action/" id))
            (is (not-any? #{id} (map :id (mt/user-http-request :rasta :get 200 "action" :type "http_action"))))
            (testing "nor write it"
              (mt/user-http-request :rasta :put 403 (str "action/" id) {:name "mine"}))))))))

(defn- listed!
  "The ids of the actions `GET /api/action` with `params` lists to an admin."
  [& params]
  (set (map :id (apply mt/user-http-request :crowberto :get 200 "action" params))))

(deftest list-filters-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [{:keys [id]} (create! (named request-discount))]
        (testing "the action list and the data actions root have no HTTP actions"
          (is (not (contains? (listed!) id)))
          (is (not-any? #(= ["action" id] [(:model %) (:id %)])
                        (:data (mt/user-http-request :crowberto :get 200 "collection/root/items"
                                                     :namespace "data-actions")))))
        (testing "an admin lists them by their type"
          (is (contains? (listed! :type "http_action") id)))))))

(deftest archive-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [{:keys [id]} (create! (named request-discount))
            path         (str "action/" id)]
        (testing "archiving takes the action out of execution"
          (is (=? {:archived true :archived_directly true}
                  (mt/user-http-request :crowberto :put 200 path {:archived true})))
          (is (nil? (actions/select-action :id id :archived false)))
          (is (contains? (listed! :type "http_action" :archived true) id))
          (is (not (contains? (listed! :type "http_action") id))))
        (testing "restoring brings it back"
          (is (=? {:archived false :archived_directly false}
                  (mt/user-http-request :crowberto :put 200 path {:archived false})))
          (is (=? {:id id} (actions/select-action :id id :archived false))))
        (testing "an archived action uses nothing"
          (mt/user-http-request :crowberto :put 200 path {:archived true})
          (is (not-any? #{{:id id :name (t2/select-one-fn :name :model/Action :id id)}}
                        (get-in (http-request/usages :actions) [:secrets "crm_api_token"]))))))))

(deftest public-uuid-refused-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-model-cleanup [:model/Action]
        (let [{:keys [id]} (create! (named request-discount))]
          (testing "an HTTP action can't be made public"
            (mt/user-http-request :crowberto :post 400 (format "action/%d/public_link" id))
            (is (nil? (t2/select-one-fn :public_uuid :model/Action :id id))))
          (testing "nor written with a public UUID"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"HTTP action"
                                  (actions.models/update-actions! [{:id id :public_uuid (str (random-uuid))}]
                                                                  {:writer :import})))))))))

(deftest usages-test
  (testing "an HTTP action uses the secrets and env values it declares, and a template action those it binds"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [discount (create! (named request-discount))
              bug      (create! (named file-bug-report))
              usages   (http-request/usages :actions)
              item     (fn [action] {:id (:id action) :name (:name action)})]
          (is (some #{(item discount)} (get-in usages [:secrets "crm_api_token"])))
          (is (some #{(item discount)} (get-in usages [:env "crm_base_url"])))
          (is (some #{(item bug)} (get-in usages [:secrets "github_token_support"])))
          (is (not-any? #{(item discount)} (get-in usages [:secrets "crm_base_url"])))
          (is (every? #(= #{:id :name} (set (keys %)))
                      (concat (mapcat val (:secrets usages)) (mapcat val (:env usages))))))))))

(deftest write-statement-counts-test
  (testing "creating HTTP actions runs as many statements for 2 as for 6"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action]
        (let [create  (fn [n]
                        (actions.models/create-actions!
                         (mapv (fn [_] (-> (named request-discount) (update :type keyword))) (range n))))
              counted (fn [n] (events.tu/statement-count! #(create n)))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))
