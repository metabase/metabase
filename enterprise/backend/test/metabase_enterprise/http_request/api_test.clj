(ns metabase-enterprise.http-request.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.models :as models]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.mcp.v2.test-util :as mcp.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (clojure.lang MultiFn)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:data-apps} (thunk))))

(def ^:private service-body
  {:name        "CRM"
   :description "The CRM"
   :secrets     [{:name "crm_api_token" :description "The CRM's API token"}]
   :variables   [{:name "crm_base_url" :default "https://crm.example.com"}]
   :request     {:url     "{{variables.crm_base_url}}/api"
                 :headers {:Authorization "Bearer {{secrets.crm_api_token}}"}}
   :response    {:error_message "error.message"}})

(def ^:private secret-body
  {:name "crm_api_token" :value "token-123" :allowed_hosts ["https://api.example.com"]})

(defn- path
  "The API path of `service`, followed by `more`."
  [service & more]
  (str/join "/" (into ["ee/http-service" (:id service)] more)))

(defn- do-with-service!
  "Call `f` with a service stored as an import stores it from `body`, [[service-body]] by default, as the API returns
  it, deleted afterwards with its secrets and variables."
  ([f]
   (do-with-service! service-body f))
  ([body f]
   (mt/with-model-cleanup [:model/HttpService :model/HttpRequestSecret :model/HttpRequestVariable]
     (let [[stored] (models/create-http-services! [body])]
       (f (mt/user-http-request :crowberto :get 200 (path stored)))))))

(defmacro ^:private with-service!
  "Run `body` with `binding` bound to a service stored from [[service-body]], as the API returns it."
  [[binding] & body]
  `(do-with-service! (fn [~binding] ~@body)))

(defn- do-with-usages
  "Call `thunk` with a consumer of [[http-request/usages]] and [[http-request/service-usages]] whose one item uses the
  service with `service-eid` and, of it, the names of `kind->names`, such as `{:secrets [\"crm_admin_token\"]}`."
  [service-eid kind->names thunk]
  (let [item {:id 1 :name "createTicket"}]
    (.addMethod ^MultiFn http-request/usages ::test-consumer
                (constantly {service-eid (update-vals kind->names #(zipmap % (repeat [item])))}))
    (.addMethod ^MultiFn http-request/service-usages ::test-consumer
                (fn [_consumer entity-ids] (when (some #{service-eid} entity-ids) {service-eid [item]})))
    (try
      (thunk)
      (finally
        (remove-method http-request/usages ::test-consumer)
        (remove-method http-request/service-usages ::test-consumer)))))

(defn- stored-value
  "The value of the secret named `secret-name` of the service with `service-eid`, as the sender reads it."
  [service-eid secret-name]
  (get-in (http-request/secret-values service-eid [secret-name]) [secret-name :value]))

(defn- listed
  "The item named `item-name` that `user` gets from the list at `list-path`."
  [user list-path item-name]
  (some #(when (= item-name (:name %)) %) (mt/user-http-request user :get 200 list-path)))

(defn- do-with-builtin-service!
  "Call `f` with a built-in service, as the API returns it."
  [f]
  (mt/with-temp [:model/HttpService service {:name    "Built-in Mail"
                                             :builtin "builtin_mail"
                                             :secrets [{:name "mail_token"}]
                                             :request {:url "https://mail.example"}}]
    (f (mt/user-http-request :crowberto :get 200 (path service)))))

(defn- do-with-remote-sync!
  "Call `thunk` with remote sync on, of `sync-type`."
  [sync-type thunk]
  (mt/with-premium-features #{:data-apps :remote-sync}
    (mt/with-temporary-setting-values [git-sync-url  "https://github.com/test/repo.git"
                                       git-sync-type sync-type]
      (thunk))))

(deftest definition-routes-gone-test
  (testing "only an import writes a service's definition: no route creates, changes or deletes one"
    (with-service! [custom]
      (do-with-builtin-service!
       (fn [builtin]
         (mt/user-http-request :crowberto :post 404 "ee/http-service" (assoc service-body :name "Other"))
         (is (not (t2/exists? :model/HttpService :name "Other")))
         (doseq [service [custom builtin]]
           (testing (:name service)
             (is (false? (:can_write (mt/user-http-request :crowberto :get 200 (path service)))))
             (is (false? (:can_write (listed :crowberto "ee/http-service" (:name service)))))
             (mt/user-http-request :crowberto :put 404 (path service) {:name "Renamed"})
             (mt/user-http-request :crowberto :delete 404 (path service))
             (is (= (:name service) (t2/select-one-fn :name :model/HttpService :id (:id service)))))))))))

(deftest values-stay-writable-test
  (testing "an admin sets the secrets and variables of any service, wherever remote sync keeps synced content"
    (with-service! [custom]
      (do-with-builtin-service!
       (fn [builtin]
         (doseq [service   [custom builtin]
                 sync-type [:read-write :read-only]]
           (testing (str (:name service) ", " sync-type)
             (do-with-remote-sync!
              sync-type
              (fn []
                (let [{secret-id :id}   (mt/user-http-request :crowberto :post 200 (path service "secret")
                                                              (assoc secret-body :name "other_token"))
                      {variable-id :id} (mt/user-http-request :crowberto :post 200 (path service "variable")
                                                              {:name "other_url" :value "https://other.example.com"})]
                  (is (=? {:allowed_hosts ["https://new.example.com"]}
                          (mt/user-http-request :crowberto :put 200 (path service "secret" secret-id)
                                                {:value "token-456" :allowed_hosts ["https://new.example.com"]})))
                  (is (= "token-456" (stored-value (:entity_id service) "other_token")))
                  (is (=? {:value "https://changed.example.com"}
                          (mt/user-http-request :crowberto :put 200 (path service "variable" variable-id)
                                                {:value "https://changed.example.com"})))
                  (mt/user-http-request :crowberto :delete 204 (path service "secret" secret-id))
                  (mt/user-http-request :crowberto :delete 204 (path service "variable" variable-id))
                  (is (not (t2/exists? :model/HttpRequestSecret :id secret-id)))
                  (is (not (t2/exists? :model/HttpRequestVariable :id variable-id)))))))))))))

(defn- status
  "The status of `service` and its reasons, as the API returns them for it and in the list."
  [service]
  (let [answer (juxt :status :status_reasons)
        own    (answer (mt/user-http-request :crowberto :get 200 (path service)))]
    (is (= own (answer (listed :crowberto "ee/http-service" (:name service)))))
    own))

(def ^:private no-jwt-secret
  "Sending the user's identity requires the JWT SSO secret, which isn't set.")

(deftest status-reasons-test
  (testing "a service needs setup while a secret it or its actions use isn't set, and says which"
    (do-with-service!
     {:name "Tokens" :secrets [{:name "token"}] :request {:url "https://api.example.com"}}
     (fn [service]
       (is (= ["needs-setup" ["These secrets aren't set: token."]] (status service)))
       (mt/user-http-request :crowberto :post 200 (path service "secret") (assoc secret-body :name "token"))
       (is (= ["ok" []] (status service))))))
  (testing "a variable with a default counts as set, and one its actions use without a row or a default doesn't"
    (with-service! [service]
      (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
      (is (= ["ok" []] (status service)))
      (do-with-usages
       (:entity_id service) {:variables ["crm_region"]}
       (fn []
         (is (= ["needs-setup" ["These variables aren't set: crm_region."]] (status service)))))))
  (testing "a service that sends the user's identity needs setup while this instance can't sign it, after its values"
    (do-with-service!
     {:name "Signed" :secrets [{:name "token"}] :request {:url "https://api.example.com" :sign_identity true}}
     (fn [service]
       (mt/with-premium-features #{:data-apps :sso-jwt}
         (mt/with-temporary-setting-values [jwt-shared-secret nil]
           (is (= ["needs-setup" ["These secrets aren't set: token." no-jwt-secret]] (status service)))
           (mt/user-http-request :crowberto :post 200 (path service "secret") (assoc secret-body :name "token"))
           (is (= ["needs-setup" [no-jwt-secret]] (status service))))
         (mt/with-temporary-setting-values [jwt-shared-secret (apply str (repeat 64 "a"))]
           (is (= ["ok" []] (status service)))))))))

(deftest secret-value-never-returned-test
  (with-service! [service]
    (let [created   (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
          secret    (path service "secret" (:id created))
          responses {"POST"     created
                     "GET list" (mt/user-http-request :crowberto :get 200 (path service "secret"))
                     "GET"      (mt/user-http-request :crowberto :get 200 secret)
                     "PUT"      (mt/user-http-request :crowberto :put 200 secret {:value "token-456"})}]
      (doseq [[route response] responses]
        (testing route
          (is (not-any? #(contains? % :value) (if (map? response) [response] response)))
          (is (not (str/includes? (pr-str response) "token-123")))
          (is (not (str/includes? (pr-str response) "token-456")))))
      (is (= "token-456" (stored-value (:entity_id service) "crm_api_token"))))))

(deftest secret-crud-test
  (with-service! [service]
    (let [{:keys [id] :as created} (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
          secret                   (path service "secret" id)]
      (testing "a created secret is set, with its service, creator and hosts"
        (is (=? {:name              "crm_api_token"
                 :service_entity_id (:entity_id service)
                 :allowed_hosts     ["https://api.example.com"]
                 :set               true
                 :creator           {:id (mt/user->id :crowberto)}}
                created))
        (is (=? {:id id :name "crm_api_token" :set true} (mt/user-http-request :crowberto :get 200 secret))))
      (testing "a secret needs a value and an allowed host"
        (mt/user-http-request :crowberto :post 400 (path service "secret") (assoc secret-body :name "other" :value ""))
        (mt/user-http-request :crowberto :post 400 (path service "secret")
                              (assoc secret-body :name "other" :allowed_hosts [])))
      (testing "a rename without a value keeps it"
        (is (=? {:name "crm_token"} (mt/user-http-request :crowberto :put 200 secret {:name "crm_token" :value ""})))
        (is (= "token-123" (stored-value (:entity_id service) "crm_token"))))
      (testing "a deleted secret is gone"
        (mt/user-http-request :crowberto :delete 204 secret)
        (is (not (t2/exists? :model/HttpRequestSecret :id id)))
        (mt/user-http-request :crowberto :get 404 secret)
        (mt/user-http-request :crowberto :put 404 secret {:value "x"})
        (mt/user-http-request :crowberto :delete 404 secret)))))

(deftest secrets-of-their-service-test
  (with-service! [crm]
    (do-with-service!
     (assoc service-body :name "Other")
     (fn [other]
       (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 (path crm "secret") secret-body)]
         (testing "a secret lists under its service only"
           (is (=? {:id id :set true} (listed :crowberto (path crm "secret") "crm_api_token")))
           (is (=? {:id #(not= id %) :name "crm_api_token" :set false}
                   (listed :crowberto (path other "secret") "crm_api_token"))))
         (testing "and is reached through its service only"
           (mt/user-http-request :crowberto :get 404 (path other "secret" id))
           (mt/user-http-request :crowberto :put 404 (path other "secret" id) {:value "x"})
           (mt/user-http-request :crowberto :delete 404 (path other "secret" id))
           (is (= "token-123" (stored-value (:entity_id crm) "crm_api_token"))))
         (testing "another service has a secret of the same name of its own"
           (is (=? {:service_entity_id (:entity_id other)}
                   (mt/user-http-request :crowberto :post 200 (path other "secret") secret-body))))
         (testing "a service that isn't there has no secrets"
           (mt/user-http-request :crowberto :get 404 "ee/http-service/0/secret")
           (mt/user-http-request :crowberto :post 404 "ee/http-service/0/secret" secret-body)))))))

(deftest allowed-hosts-are-origins-test
  (with-service! [service]
    (testing "a host without a scheme, or an origin with a path, is refused, naming the field"
      (doseq [hosts [["api.github.com"] ["https://api.github.com/"] ["https://api.github.com/repos"]
                     ["ftp://api.github.com"] ["https://api.github.com\n"]]]
        (testing (pr-str hosts)
          (is (=? {:errors {:allowed_hosts string?}}
                  (mt/user-http-request :crowberto :post 400 (path service "secret")
                                        (assoc secret-body :allowed_hosts hosts)))))))))

(deftest changing-hosts-needs-value-test
  (with-service! [service]
    (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
          secret       (path service "secret" id)
          hosts        #(:allowed_hosts (mt/user-http-request :crowberto :get 200 secret))]
      (testing "new hosts without the value are refused, naming the reason"
        (doseq [body [{:allowed_hosts ["https://evil.example.com"]}
                      {:allowed_hosts ["https://evil.example.com"] :value ""}
                      {:allowed_hosts ["https://evil.example.com"] :value nil}]]
          (testing (pr-str body)
            (is (= "Changing the allowed hosts of a secret requires its value."
                   (mt/user-http-request :crowberto :put 400 secret body)))))
        (is (= ["https://api.example.com"] (hosts))))
      (testing "the same hosts in another case and order need no value"
        (mt/user-http-request :crowberto :put 200 secret {:allowed_hosts ["HTTPS://API.EXAMPLE.COM"]})
        (is (= "token-123" (stored-value (:entity_id service) "crm_api_token"))))
      (testing "new hosts with the value are kept"
        (mt/user-http-request :crowberto :put 200 secret {:allowed_hosts ["https://new.example.com"] :value "token-456"})
        (is (= ["https://new.example.com"] (hosts)))
        (is (= "token-456" (stored-value (:entity_id service) "crm_api_token")))))))

(deftest name-format-test
  (with-service! [service]
    (doseq [[kind body message] [["secret" secret-body "A secret"]
                                 ["variable" {:name "crm_api_token" :value "https://crm.example.com"} "A variable"]]]
      (testing kind
        (doseq [bad ["1abc" "_abc" "crm-api-token" "crm.api" "abc\n" ""]]
          (testing (pr-str bad)
            (mt/user-http-request :crowberto :post 400 (path service kind) (assoc body :name bad))))
        (is (=? {:name "crm_api_token"} (mt/user-http-request :crowberto :post 200 (path service kind) body)))
        (testing "a second one of the service with the same name, in any case, is refused"
          (is (= (str message " named CRM_API_TOKEN already exists.")
                 (mt/user-http-request :crowberto :post 400 (path service kind) (assoc body :name "CRM_API_TOKEN")))))))))

(deftest variable-crud-test
  (with-service! [service]
    (let [{:keys [id] :as created} (mt/user-http-request :crowberto :post 200 (path service "variable")
                                                         {:name "crm_base_url" :value "https://crm.example.com"})
          variable                 (path service "variable" id)]
      (testing "a variable is readable"
        (is (=? {:name "crm_base_url" :value "https://crm.example.com" :set true
                 :service_entity_id (:entity_id service) :creator {:id (mt/user->id :crowberto)}}
                created))
        (is (=? {:value "https://crm.example.com"} (listed :crowberto (path service "variable") "crm_base_url")))
        (is (= {"crm_base_url" "https://crm.example.com"}
               (http-request/variable-values (:entity_id service) ["crm_base_url"]))))
      (testing "an update replaces the value, also with an empty one"
        (is (=? {:value "https://staging.example.com"}
                (mt/user-http-request :crowberto :put 200 variable {:value "https://staging.example.com"})))
        (is (=? {:value ""} (mt/user-http-request :crowberto :put 200 variable {:value ""}))))
      (testing "a deleted value is gone"
        (mt/user-http-request :crowberto :delete 204 variable)
        (mt/user-http-request :crowberto :get 404 variable)))))

(deftest not-set-rows-test
  (with-service! [service]
    (do-with-usages
     (:entity_id service) {:secrets ["crm_admin_token"] :variables ["crm_region"]}
     (fn []
       (testing "a name that the service lists or uses has a row that isn't set"
         (is (=? [{:id pos-int? :name "crm_api_token" :set false}]
                 (filter :id (mt/user-http-request :crowberto :get 200 (path service "secret")))))
         (is (=? [{:id pos-int? :name "crm_base_url" :set false :value nil}]
                 (filter :id (mt/user-http-request :crowberto :get 200 (path service "variable"))))))
       (testing "a name that only its actions use, before they are saved again, is listed as not set by its name only"
         (is (= [{:name "crm_admin_token" :set false}]
                (remove :id (mt/user-http-request :crowberto :get 200 (path service "secret")))))
         (is (= [{:name "crm_region" :set false}]
                (remove :id (mt/user-http-request :crowberto :get 200 (path service "variable"))))))
       (testing "once set, it is listed once"
         (let [{secret-id :id} (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
               {variable-id :id}    (mt/user-http-request :crowberto :post 200 (path service "variable")
                                                          {:name "crm_base_url" :value "https://crm.example.com"})]
           (doseq [[kind id row-name] [["secret" secret-id "crm_api_token"] ["variable" variable-id "crm_base_url"]]]
             (testing kind
               (is (=? {:id id :set true} (listed :crowberto (path service kind) row-name)))
               (is (= 1 (count (filter (comp #{row-name} :name)
                                       (mt/user-http-request :crowberto :get 200 (path service kind))))))))))))))

(deftest stored-rows-name-their-actions-test
  (with-service! [service]
    (do-with-usages
     (:entity_id service) {:secrets ["crm_api_token"] :variables ["crm_base_url"]}
     (fn []
       (let [{secret-id :id}   (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
             {variable-id :id} (mt/user-http-request :crowberto :post 200 (path service "variable")
                                                     {:name "crm_base_url" :value "https://crm.example.com"})
             {other-id :id}    (mt/user-http-request :crowberto :post 200 (path service "variable")
                                                     {:name "crm_region" :value "eu"})]
         (testing "a stored secret or variable has the actions that use its name, listed and read on its own"
           (doseq [[kind id row-name] [["secret" secret-id "crm_api_token"] ["variable" variable-id "crm_base_url"]]]
             (testing kind
               (is (=? {:id id :actions [{:id 1 :name "createTicket"}]}
                       (listed :crowberto (path service kind) row-name)))
               (is (=? {:id id :actions [{:id 1 :name "createTicket"}]}
                       (mt/user-http-request :crowberto :get 200 (path service kind id)))))))
         (testing "and none for a name no action uses"
           (is (=? {:id other-id :actions []} (listed :crowberto (path service "variable") "crm_region")))))))))

(deftest unset-rows-test
  (with-service! [service]
    (let [row-id    (fn [kind row-name] (:id (listed :crowberto (path service kind) row-name)))
          secret-id (row-id "secret" "crm_api_token")
          url-id    (row-id "variable" "crm_base_url")]
      (testing "a row that isn't set is read by its id"
        (is (=? {:id secret-id :set false} (mt/user-http-request :crowberto :get 200 (path service "secret" secret-id))))
        (is (=? {:id url-id :set false :value nil}
                (mt/user-http-request :crowberto :get 200 (path service "variable" url-id)))))
      (testing "creating a secret of its name sets that row"
        (is (=? {:id secret-id :set true :allowed_hosts ["https://api.example.com"]}
                (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)))
        (is (= "token-123" (stored-value (:entity_id service) "crm_api_token"))))
      (testing "a variable is set by a value, and unset by none"
        (is (=? {:id url-id :set true :value "https://a.example.com"}
                (mt/user-http-request :crowberto :put 200 (path service "variable" url-id)
                                      {:value "https://a.example.com"})))
        (is (=? {:id url-id :set false :value nil}
                (mt/user-http-request :crowberto :put 200 (path service "variable" url-id) {:value nil}))))
      (testing "deleting a secret whose name the service uses keeps a row that isn't set for its name"
        (mt/user-http-request :crowberto :delete 204 (path service "secret" secret-id))
        (is (=? {:id pos-int? :set false} (listed :crowberto (path service "secret") "crm_api_token"))))
      (testing "renaming a secret away from a name the service uses keeps a row for that name"
        (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)]
          (mt/user-http-request :crowberto :put 200 (path service "secret" id) {:name "renamed_token"})
          (is (=? {:id #(not= id %) :set false} (listed :crowberto (path service "secret") "crm_api_token")))
          (is (=? {:id id :set true} (listed :crowberto (path service "secret") "renamed_token"))))))))

(deftest ^:parallel openapi-test
  (let [paths     (:paths (open-api/open-api-spec (api.macros/ns-handler 'metabase-enterprise.http-request.api)
                                                  "/api/ee/http-service"))
        required  #(set (map name (get-in paths [% :post :requestBody :content "application/json" :schema :required])))
        responses #(pr-str (get-in paths [%1 %2 :responses]))]
    (testing "secrets and variables have routes of their own, each documenting the body it takes"
      (is (= #{"name" "value" "allowed_hosts"} (required "/api/ee/http-service/{id}/secret")))
      (is (= #{"name" "value"} (required "/api/ee/http-service/{id}/variable"))))
    (testing "and answering with its own kind only"
      (doseq [[route method] [["/api/ee/http-service/{id}/secret" :get]
                              ["/api/ee/http-service/{id}/secret/{secret-id}" :get]]]
        (is (str/includes? (responses route method) "http-request.api.secret"))
        (is (not (str/includes? (responses route method) "http-request.api.variables")))))))

(defn- routes
  "Each route of the service endpoints, as `[method path body]`, for the stored `service`, secret and variable."
  [service secret-id variable-id]
  [[:get    "ee/http-service"                     nil]
   [:get    (path service)                        nil]
   [:get    (path service "secret")               nil]
   [:post   (path service "secret")               (assoc secret-body :name "other_token")]
   [:get    (path service "secret" secret-id)     nil]
   [:put    (path service "secret" secret-id)     {:value "token-456"}]
   [:delete (path service "secret" secret-id)     nil]
   [:get    (path service "variable")             nil]
   [:post   (path service "variable")             {:name "other_url" :value "https://other.example.com"}]
   [:get    (path service "variable" variable-id) nil]
   [:put    (path service "variable" variable-id) {:value "https://other.example.com"}]
   [:delete (path service "variable" variable-id) nil]])

(deftest routes-refused-test
  (with-service! [service]
    (let [{secret-id :id} (mt/user-http-request :crowberto :post 200 (path service "secret") secret-body)
          {variable-id :id}    (mt/user-http-request :crowberto :post 200 (path service "variable")
                                                     {:name "crm_base_url" :value "https://crm.example.com"})
          stored          (fn [] (mapv t2/select [:model/HttpService :model/HttpRequestSecret :model/HttpRequestVariable]))
          before          (stored)]
      (doseq [[method route body] (routes service secret-id variable-id)
              :let [request (fn [user status & request-options]
                              (apply mt/user-http-request user method status route
                                     (concat request-options (some-> body vector))))]]
        (testing (str method " " route)
          (testing "is refused to a non-admin"
            (is (= "You don't have permissions to do that." (request :rasta 403))))
          (testing "is refused to a data app's request, even an admin's"
            (is (= "scope_not_permitted"
                   (:error (request :crowberto 403 {:request-options {:headers {"x-metabase-client" "data-app"}}})))))
          (testing "is refused to an MCP client's token, even an admin's holding every MCP scope"
            (mcp.tu/do-with-bearer-token!
             mcp.tu/all-scopes
             (fn [headers]
               (is (= "scope_not_permitted"
                      (:error (apply mt/client method 403 route {:request-options {:headers headers}}
                                     (some-> body vector))))))))
          (mt/with-premium-features #{}
            (testing "is refused to an admin without the data apps feature, named as the /api/ee/ routes name it"
              (mt/assert-has-premium-feature-error "Data Apps" (request :crowberto 402)))
            (testing "and to a non-admin, as every /api/ee/ route checks the feature first"
              (request :rasta 402)))))
      (testing "a non-admin's invalid body is refused as a non-admin's, before the body is checked"
        (doseq [route [(path service "secret") (path service "variable")]]
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :post 403 route {:name "1abc"})))))
      (testing "and nothing changes"
        (is (= before (stored)))
        (is (= "token-123" (stored-value (:entity_id service) "crm_api_token")))))))
