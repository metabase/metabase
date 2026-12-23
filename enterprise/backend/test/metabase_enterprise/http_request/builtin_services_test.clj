(ns metabase-enterprise.http-request.builtin-services-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.error :as me]
   [metabase-enterprise.http-request.builtin-services :as builtin-services]
   [metabase-enterprise.http-request.models :as models]
   [metabase-enterprise.http-request.response :as response]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase-enterprise.http-request.service :as http-request.service]
   [metabase-enterprise.http-request.test-util :as http-request.tu]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(deftest ^:parallel builtin-services-valid-test
  (let [services (builtin-services/all)]
    (testing "Metabase ships the Slack and Linear services, each keyed by its file's name"
      (is (= #{"linear" "slack" "slack_webhook"} (set (map :builtin services)))))
    (doseq [{:keys [builtin] :as service} services]
      (testing (str builtin " is a valid service file, whose definition has no problems")
        (is (nil? (me/humanize (mr/explain ::http-request.schema/external-service (dissoc service :builtin)))))
        (is (= [] (vec (http-request.service/service-problems service))))))
    (testing "each built-in has its own entity id"
      (is (apply distinct? (map :entity_id services))))))

(deftest ^:parallel slack-failure-test
  (testing "the built-in Slack service fails on Slack's 200 {ok: false}, with Slack's error as its message"
    (let [{spec :response} (first (filter #(= "slack" (:builtin %)) (builtin-services/all)))
          answer           (http-request.tu/response 200 {:ok false :error "channel_not_found"})]
      (is (=? {:error-code "upstream-rejected" :upstream-status 200 :message "channel_not_found"}
              (http-request.tu/thrown #(response/map-response spec answer [])))))))

(def ^:private alpha
  {:builtin     "alpha"
   :entity_id   "alphaservicebuiltin01"
   :name        "Alpha"
   :description "The Alpha API"
   :secrets     [{:name "alpha_token" :description "A token"}]
   :variables   [{:name "alpha_url" :default "https://alpha.example"}]
   :request     {:url "{{variables.alpha_url}}" :headers {:Authorization "Bearer {{secrets.alpha_token}}"}}
   :response    {:success_status [200]}})

(def ^:private beta
  {:builtin   "beta"
   :entity_id "betaservicebuiltin001"
   :name      "Beta"
   :request   {:url "https://beta.example"}})

(defn- builtin-rows
  "The built-in services of the worktree this thread works in, by key."
  []
  (into {} (map (juxt :builtin identity)) (t2/select :model/HttpService :builtin [:not= nil])))

(defn- do-in-new-worktree
  "Call `f` in a new remote sync worktree that has no built-in service yet."
  [f]
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
    (mdb/with-worktree-scope worktree-id
      (f))))

(defmacro ^:private in-new-worktree [& body]
  `(do-in-new-worktree (fn [] ~@body)))

(deftest first-sync-inserts-every-builtin-test
  (in-new-worktree
   (models/sync-builtin-services! [alpha beta])
   (is (=? {"alpha" {:entity_id "alphaservicebuiltin01"
                     :name      "Alpha"
                     :secrets   [{:name "alpha_token" :description "A token"}]
                     :request   {:url "{{variables.alpha_url}}"}}
            "beta"  {:entity_id "betaservicebuiltin001" :name "Beta"}}
           (builtin-rows)))))

(deftest unchanged-builtins-write-nothing-test
  (in-new-worktree
   (models/sync-builtin-services! [alpha beta])
   (let [before (builtin-rows)]
     (testing "a second sync of the same files writes nothing and publishes no event"
       (is (= [] (events.tu/published-events!
                  #(models/sync-builtin-services! [alpha beta])))))
     (testing "and every row keeps its id and its update time"
       (is (= (update-vals before (juxt :id :updated_at))
              (update-vals (builtin-rows) (juxt :id :updated_at))))))))

(deftest changed-builtin-updates-its-row-test
  (in-new-worktree
   (models/sync-builtin-services! [alpha beta])
   (let [before (builtin-rows)]
     (models/sync-builtin-services! [(assoc-in alpha [:request :timeout_ms] 5000) beta])
     (testing "the changed built-in keeps its id"
       (is (=? {:id (:id (before "alpha")) :request {:timeout_ms 5000}} ((builtin-rows) "alpha"))))
     (testing "the other is left as it was"
       (is (= (before "beta") ((builtin-rows) "beta")))))))

(deftest builtin-without-file-kept-test
  (mt/with-model-cleanup [:model/HttpRequestSecret]
    (in-new-worktree
     (models/sync-builtin-services! [alpha beta])
     (let [before            (builtin-rows)
           [{secret-id :id}] (models/create-http-request-secrets!
                              [{:service_entity_id (:entity_id alpha) :name "alpha_token" :value "a"
                                :allowed_hosts     ["https://alpha.example"]}])]
       (mt/with-temp [:model/Action {action-id :id} {:type        :http_action
                                                     :name        "alphaCall"
                                                     :http_action {:service (:entity_id alpha) :request {:method "GET"}}}]
         (testing "a built-in whose file is missing, as after a downgrade to a release without it, is kept"
           (models/sync-builtin-services! [beta])
           (is (= before (builtin-rows))))
         (testing "with its secrets and its actions"
           (is (t2/exists? :model/HttpRequestSecret :id secret-id))
           (is (t2/exists? :model/Action :id action-id))))))))

(deftest new-worktree-gets-the-builtins-test
  (in-new-worktree
   (remote-sync/ensure-built-ins!)
   (is (= (set (map :builtin (builtin-services/all))) (set (keys (builtin-rows)))))))

(deftest sync-of-every-worktree-test
  (mt/with-model-cleanup [:model/HttpService :model/HttpRequestSecret]
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
      (let [[{live :entity_id}]   (models/create-http-services! [{:name (mt/random-name) :request {:url "https://live.example"}}])
            [{orphan-id :id}
             {live-id :id}]       (models/create-http-request-secrets!
                                   [{:service_entity_id "orphanservice00000001" :name "orphan_token" :value "a"
                                     :allowed_hosts     ["https://live.example"]}
                                    {:service_entity_id live :name "live_token" :value "b"
                                     :allowed_hosts     ["https://live.example"]}])
            builtins              (set (map :builtin (builtin-services/all)))]
        (models/sync-builtin-services-of-every-worktree!)
        (testing "every worktree holds the built-ins"
          (is (= builtins (set (keys (builtin-rows)))))
          (is (= builtins (set (keys (mdb/with-worktree-scope worktree-id (builtin-rows)))))))
        (testing "a secret whose service no worktree has is deleted, and one of a live service stays"
          (is (not (t2/exists? :model/HttpRequestSecret :id orphan-id)))
          (is (t2/exists? :model/HttpRequestSecret :id live-id)))))))

(deftest builtins-are-not-synced-test
  (in-new-worktree
   (models/sync-builtin-services! [alpha])
   (let [[{custom :entity_id}] (models/create-http-services! [{:name "Custom" :request {:url "https://custom.example"}}])
         entity-ids            (fn [clause]
                                 (set (map :entity_id (t2/query {:select [:row.entity_id]
                                                                 :from   [[(t2/table-name :model/HttpService) :row]]
                                                                 :where  clause}))))]
     (testing "remote sync syncs the custom service, not the built-in"
       (is (= #{custom} (entity-ids (remote-sync/synced-filter-clause :model/HttpService :row {:library-synced?    true
                                                                                               :transforms-synced? true})))))
     (testing "the built-in is a row every instance has, which synced content can name"
       (is (= #{(:entity_id alpha)} (entity-ids (remote-sync/built-in-filter-clause :model/HttpService :row))))))))

(deftest lint-takes-built-in-services-test
  (testing "the lint takes an HTTP action of a built-in service, which no file holds as every instance has it"
    (mt/with-premium-features #{:serialization :data-apps}
      (is (= []
             (:results (ts/post-archive 200 "lint"
                                        {"collections/data_actions/post_to_slack.yaml"
                                         (str/join "\n" ["name: postToSlack"
                                                         "entity_id: slackPostAction000001"
                                                         "type: http_action"
                                                         "http_action:"
                                                         "  service: IV7OKnQHmFV6Q2_ugBPA_"
                                                         "  request:"
                                                         "    method: POST"
                                                         "    path: /chat.postMessage"
                                                         "serdes/meta:"
                                                         "- model: Action"
                                                         ""])})))))))
