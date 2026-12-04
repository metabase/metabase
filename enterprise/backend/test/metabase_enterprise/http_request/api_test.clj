(ns metabase-enterprise.http-request.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (clojure.lang MultiFn)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk] (mt/with-premium-features #{:data-apps} (thunk))))

(def ^:private secret-body
  {:name "crm_api_token" :value "token-123" :allowed_hosts ["https://api.example.com"]})

(defn- do-with-usages
  "Call `thunk` with a consumer of [[http-request/usages]] that answers `result`."
  [result thunk]
  (.addMethod ^MultiFn http-request/usages ::test-consumer (constantly result))
  (try
    (thunk)
    (finally
      (remove-method http-request/usages ::test-consumer))))

(defmacro ^:private with-usages
  [result & body]
  `(do-with-usages ~result (fn [] ~@body)))

(defn- listed
  "The item named `item-name` that `user` gets from the list at `path`."
  [user path item-name]
  (some #(when (= item-name (:name %)) %) (mt/user-http-request user :get 200 path)))

(defn- stored-value
  "The value of the secret named `secret-name`, as the sender reads it."
  [secret-name]
  (get-in (http-request/secret-values [secret-name]) [secret-name :value]))

(deftest secret-value-never-returned-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (let [created   (mt/user-http-request :crowberto :post 200 "ee/http-request/secret" secret-body)
          path      (str "ee/http-request/secret/" (:id created))
          responses {"POST"     created
                     "GET list" (mt/user-http-request :crowberto :get 200 "ee/http-request/secret")
                     "GET"      (mt/user-http-request :crowberto :get 200 path)
                     "PUT"      (mt/user-http-request :crowberto :put 200 path {:value "token-456"})}]
      (doseq [[route response] responses]
        (testing route
          (is (not-any? #(contains? % :value) (if (map? response) [response] response)))
          (is (not (str/includes? (pr-str response) "token-123")))
          (is (not (str/includes? (pr-str response) "token-456")))))
      (is (= "token-456" (stored-value "crm_api_token"))))))

(deftest secret-crud-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (let [{:keys [id] :as created} (mt/user-http-request :crowberto :post 200 "ee/http-request/secret" secret-body)
          path                     (str "ee/http-request/secret/" id)]
      (testing "a created secret is set, with its creator and hosts"
        (is (=? {:name          "crm_api_token"
                 :allowed_hosts ["https://api.example.com"]
                 :set           true
                 :used_by       []
                 :creator       {:id (mt/user->id :crowberto)}}
                created))
        (is (=? {:id id :name "crm_api_token" :set true} (mt/user-http-request :crowberto :get 200 path))))
      (testing "a secret needs a value and an allowed host"
        (mt/user-http-request :crowberto :post 400 "ee/http-request/secret" (assoc secret-body :name "other" :value ""))
        (mt/user-http-request :crowberto :post 400 "ee/http-request/secret" (assoc secret-body :name "other" :allowed_hosts [])))
      (testing "a rename without a value keeps it"
        (is (=? {:name "crm_token"} (mt/user-http-request :crowberto :put 200 path {:name "crm_token" :value ""})))
        (is (= "token-123" (stored-value "crm_token"))))
      (testing "a deleted secret is gone"
        (mt/user-http-request :crowberto :delete 204 path)
        (is (not (t2/exists? :model/HttpRequestSecret :id id)))
        (mt/user-http-request :crowberto :get 404 path)
        (mt/user-http-request :crowberto :put 404 path {:value "x"})
        (mt/user-http-request :crowberto :delete 404 path)))))

(deftest allowed-hosts-are-origins-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (testing "a host without a scheme, or an origin with a path, is refused, naming the field"
      (doseq [hosts [["api.github.com"] ["https://api.github.com/"] ["https://api.github.com/repos"]
                     ["ftp://api.github.com"] ["https://api.github.com\n"]]]
        (testing (pr-str hosts)
          (is (=? {:errors {:allowed_hosts string?}}
                  (mt/user-http-request :crowberto :post 400 "ee/http-request/secret"
                                        (assoc secret-body :allowed_hosts hosts)))))))
    (testing "origins are kept lower-cased, each once, in order"
      (is (= ["https://api.github.com" "http://localhost:8080"]
             (:allowed_hosts (mt/user-http-request :crowberto :post 200 "ee/http-request/secret"
                                                   (assoc secret-body :allowed_hosts ["HTTPS://API.GitHub.com"
                                                                                      "https://api.github.com"
                                                                                      "http://localhost:8080"]))))))))

(deftest changing-hosts-needs-value-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "ee/http-request/secret" secret-body)
          path         (str "ee/http-request/secret/" id)
          hosts        #(:allowed_hosts (mt/user-http-request :crowberto :get 200 path))]
      (testing "new hosts without the value are refused, naming the reason"
        (doseq [body [{:allowed_hosts ["https://evil.example.com"]}
                      {:allowed_hosts ["https://evil.example.com"] :value ""}
                      {:allowed_hosts ["https://evil.example.com"] :value nil}]]
          (testing (pr-str body)
            (is (= "Changing the allowed hosts of a secret requires its value."
                   (mt/user-http-request :crowberto :put 400 path body)))))
        (is (= ["https://api.example.com"] (hosts))))
      (testing "the same hosts in another case and order need no value"
        (mt/user-http-request :crowberto :put 200 path {:allowed_hosts ["HTTPS://API.EXAMPLE.COM"]})
        (is (= "token-123" (stored-value "crm_api_token"))))
      (testing "new hosts with the value are kept"
        (mt/user-http-request :crowberto :put 200 path {:allowed_hosts ["https://new.example.com"] :value "token-456"})
        (is (= ["https://new.example.com"] (hosts)))
        (is (= "token-456" (stored-value "crm_api_token")))))))

(deftest name-format-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv]
    (doseq [[path body kind] [["ee/http-request/secret" secret-body "A secret"]
                              ["ee/http-request/env"
                               {:name "crm_api_token" :value "https://crm.example.com"}
                               "An env value"]]]
      (testing path
        (doseq [bad ["1abc" "_abc" "crm-api-token" "crm.api" "abc\n" ""]]
          (testing (pr-str bad)
            (mt/user-http-request :crowberto :post 400 path (assoc body :name bad))))
        (is (=? {:name "crm_api_token"} (mt/user-http-request :crowberto :post 200 path body)))
        (testing "a second one with the same name, in any case, is refused"
          (is (= (str kind " named CRM_API_TOKEN already exists.")
                 (mt/user-http-request :crowberto :post 400 path (assoc body :name "CRM_API_TOKEN")))))))))

(deftest unknown-kind-test
  (testing "the endpoints hold secrets and env values alone: another kind is no route"
    (mt/user-http-request :crowberto :get 404 "ee/http-request/other")
    (mt/user-http-request :crowberto :post 404 "ee/http-request/other" {:name "crm_api_token" :value "x"})))

(deftest env-crud-test
  (mt/with-model-cleanup [:model/HttpRequestEnv]
    (let [{:keys [id] :as created} (mt/user-http-request :crowberto :post 200 "ee/http-request/env"
                                                         {:name "crm_base_url" :value "https://crm.example.com"})
          path                     (str "ee/http-request/env/" id)]
      (testing "an env value is readable"
        (is (=? {:name "crm_base_url" :value "https://crm.example.com" :set true :used_by []
                 :creator {:id (mt/user->id :crowberto)}}
                created))
        (is (=? {:value "https://crm.example.com"} (listed :crowberto "ee/http-request/env" "crm_base_url")))
        (is (= {"crm_base_url" "https://crm.example.com"} (http-request/env-values ["crm_base_url"]))))
      (testing "an update replaces the value, also with an empty one"
        (is (=? {:value "https://staging.example.com"}
                (mt/user-http-request :crowberto :put 200 path {:value "https://staging.example.com"})))
        (is (=? {:value ""} (mt/user-http-request :crowberto :put 200 path {:value ""}))))
      (testing "a deleted value is gone"
        (mt/user-http-request :crowberto :delete 204 path)
        (mt/user-http-request :crowberto :get 404 path)))))

(deftest not-set-rows-test
  (mt/with-model-cleanup [:model/HttpRequestSecret :model/HttpRequestEnv]
    (let [used-by [{:id 1 :name "Create ticket"}]]
      (with-usages {:secrets {"crm_api_token" used-by} :env {"crm_base_url" used-by}}
        (testing "a used name that is not set is listed as not set"
          (is (= {:name "crm_api_token" :set false :used_by used-by}
                 (listed :crowberto "ee/http-request/secret" "crm_api_token")))
          (is (= {:name "crm_base_url" :set false :used_by used-by}
                 (listed :crowberto "ee/http-request/env" "crm_base_url"))))
        (testing "once set, it is listed once, with the items that use it"
          (let [{:keys [id]} (mt/user-http-request :crowberto :post 200 "ee/http-request/secret" secret-body)]
            (mt/user-http-request :crowberto :post 200 "ee/http-request/env" {:name "crm_base_url" :value "https://crm.example.com"})
            (is (=? {:id id :set true :used_by used-by} (listed :crowberto "ee/http-request/secret" "crm_api_token")))
            (is (=? {:set true :used_by used-by} (listed :crowberto "ee/http-request/env" "crm_base_url")))
            (is (= 1 (count (filter (comp #{"crm_api_token"} :name)
                                    (mt/user-http-request :crowberto :get 200 "ee/http-request/secret")))))
            (is (=? {:used_by used-by} (mt/user-http-request :crowberto :get 200 (str "ee/http-request/secret/" id))))))))))

(deftest env-usage-default-test
  (testing "an item that falls back to a default while an env value isn't set says so in the list"
    (let [used-by [{:id 1 :name "Post a message" :default "https://slack.com/api"}
                   {:id 2 :name "Look up a deal"}]]
      (with-usages {:env {"slack_api_url" used-by}}
        (is (= {:name "slack_api_url" :set false :used_by used-by}
               (listed :crowberto "ee/http-request/env" "slack_api_url")))))))

(defn- routes
  "Each route of the secret and env endpoints, as `[method path body]`, for the stored secret and env value."
  [secret-id env-id]
  [[:get    "ee/http-request/secret"                     nil]
   [:post   "ee/http-request/secret"                     (assoc secret-body :name "other_token")]
   [:get    (str "ee/http-request/secret/" secret-id)    nil]
   [:put    (str "ee/http-request/secret/" secret-id)    {:value "token-456"}]
   [:delete (str "ee/http-request/secret/" secret-id)    nil]
   [:get    "ee/http-request/env"                        nil]
   [:post   "ee/http-request/env"                        {:name "other_url" :value "https://other.example.com"}]
   [:get    (str "ee/http-request/env/" env-id)          nil]
   [:put    (str "ee/http-request/env/" env-id)          {:value "https://other.example.com"}]
   [:delete (str "ee/http-request/env/" env-id)          nil]])

(deftest routes-refused-test
  (mt/with-temp [:model/HttpRequestSecret {secret-id :id} {:name          "crm_api_token"
                                                           :value         "token-123"
                                                           :allowed_hosts ["https://api.example.com"]}
                 :model/HttpRequestEnv    {env-id :id}    {:name "crm_base_url" :value "https://crm.example.com"}]
    (doseq [[method path body] (routes secret-id env-id)
            :let [refused (fn [user & request-options]
                            (apply mt/user-http-request user method 403 path
                                   (concat request-options (some-> body vector))))]]
      (testing (str method " " path)
        (testing "for a non-admin"
          (is (= "You don't have permissions to do that." (refused :rasta))))
        (testing "for a data app's request, even an admin's"
          (is (= "scope_not_permitted"
                 (:error (refused :crowberto {:request-options {:headers {"x-metabase-client" "data-app"}}})))))))
    (is (= "token-123" (stored-value "crm_api_token")))))

(deftest routes-need-feature-test
  (mt/with-temp [:model/HttpRequestSecret {secret-id :id} {:name          "crm_api_token"
                                                           :value         "token-123"
                                                           :allowed_hosts ["https://api.example.com"]}
                 :model/HttpRequestEnv    {env-id :id}    {:name "crm_base_url" :value "https://crm.example.com"}]
    (let [stored (fn [] [(t2/select :model/HttpRequestSecret) (t2/select :model/HttpRequestEnv)])
          before (stored)]
      (mt/with-premium-features #{}
        (doseq [[method path body] (routes secret-id env-id)]
          (testing (str method " " path)
            (testing "is refused to an admin without the data apps feature, named as the /api/ee/ routes name it"
              (mt/assert-has-premium-feature-error
               "Data Apps"
               (apply mt/user-http-request :crowberto method 402 path (some-> body vector))))
            (testing "and to a non-admin, as every /api/ee/ route checks the feature first"
              (apply mt/user-http-request :rasta method 402 path (some-> body vector))))))
      (testing "and nothing changes"
        (is (= before (stored)))
        (is (= "token-123" (stored-value "crm_api_token")))
        (is (= {"crm_base_url" "https://crm.example.com"} (http-request/env-values ["crm_base_url"])))))))
