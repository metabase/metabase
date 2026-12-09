(ns metabase-enterprise.serialization.v2.http-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.resolve :as http-actions.resolve]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase-enterprise.http-request.builtin-services :as builtin-services]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as extract]
   [metabase.app-db.core :as mdb]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; an HTTP action lives in a data app's collection
(use-fixtures :each (fn [thunk] (http-actions.tu/with-app (thunk))))

(defn- in-app
  "`content`, the text of an HTTP action file, in the collection of [[http-actions.tu/*app*]]."
  [content]
  (str "collection_id: " (:collection_id (http-actions.tu/in-app-collection {})) "\n" content))

(defn- load-files!
  "Loads a dump holding each file of `path->content`, with `opts` of [[ee.serialization/load-metabase!]], returning its
  report."
  [path->content opts]
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (doseq [[path content] path->content
            :let [file (apply io/file dump-dir (str/split path #"/"))]]
      (io/make-parents file)
      (spit file content))
    (ee.serialization/load-metabase! (ee.serialization/ingest-yaml dump-dir) (merge {:reindex? false} opts))))

(defn- load-file!
  "Loads a dump holding `content`, in the collection of [[http-actions.tu/*app*]], as an action file, whatever action
  it holds, with `opts` of [[ee.serialization/load-metabase!]], returning its report."
  [content & {:as opts}]
  (load-files! {"collections/data_apps/app/requestdiscount.yaml" (in-app content)} opts))

(deftest http-actions-folder-not-read-test
  (testing "an HTTP action file in a top-level http-actions folder isn't read"
    (mt/with-model-cleanup [:model/Action]
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (let [file (io/file dump-dir "http-actions" "requestdiscount.yaml")]
          (io/make-parents file)
          (spit file (in-app @http-actions.tu/request-discount-yaml))
          (ee.serialization/load-metabase! (ee.serialization/ingest-yaml dump-dir) {:reindex? false})
          (is (not (t2/exists? :model/Action :entity_id "2cfpNUk0Pb5sItOz4jVAg"))))))))

(defn- with-text-after
  "`content` with `text` added after `marker`, which it holds exactly once."
  [content marker text]
  (let [i (str/index-of content marker)]
    (assert (and i (= i (str/last-index-of content marker))) marker)
    (str/replace content marker (str marker text))))

(defn- stored!
  "The column `k` of the Action with the entity id `entity-id` once a dump holding `content` loads."
  [content k entity-id]
  (mt/with-model-cleanup [:model/Action]
    (load-file! content)
    (t2/select-one-fn k :model/Action :entity_id entity-id)))

(deftest unknown-keys-import-test
  (testing (str "an import drops the keys an HTTP action's definition doesn't declare, at any depth, as it drops those "
                "of any entity, and keeps the keys of the request's own maps, such as its JSON body's; so an action's "
                "`sign_identity`, which only its service sets, is dropped")
    ;; the definition check needs the feature: without it, an import stores the definition unchecked
    (doseq [features [#{:data-apps} #{}]]
      (testing (str "with the features " features)
        (mt/with-premium-features features
          (let [yaml   @http-actions.tu/request-discount-yaml
                edited (-> yaml
                           (with-text-after "  service: crmservicehttpaction1\n" "  version: 2\n")
                           (with-text-after "      max_length: 500\n" "      max_lenght: 5\n")
                           (with-text-after "        priority: \"{{params.priority}}\"\n" "        retries: 3\n")
                           (with-text-after "    timeout_ms: 10000\n" "    sign_identity: true\n")
                           (with-text-after "{ path: id, type: string" ", format: uuid"))]
            (is (= (assoc-in (stored! yaml :http_action "2cfpNUk0Pb5sItOz4jVAg") [:request :body :content :retries] 3)
                   (stored! edited :http_action "2cfpNUk0Pb5sItOz4jVAg")))))))))

(deftest unknown-keys-failure-condition-import-test
  (testing "an import drops a key a failure condition doesn't declare, as for the rest of the definition"
    (mt/with-premium-features #{:data-apps}
      (let [yaml (with-text-after @http-actions.tu/request-discount-yaml
                   "    error_message: error.message\n"
                   "    failure_when: [{ path: error, equals: false }]\n")]
        (is (= (stored! yaml :http_action "2cfpNUk0Pb5sItOz4jVAg")
               (stored! (with-text-after yaml "{ path: error, equals: false" ", note: x")
                        :http_action
                        "2cfpNUk0Pb5sItOz4jVAg")))))))

(deftest wrong-value-import-test
  ;; the definition check needs the feature: without it, an import stores the definition unchecked
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [content (with-text-after @http-actions.tu/request-discount-yaml
                      "      X-Idempotency-Key: \"{{request.id}}\"\n" "      X-Count: 3\n")]
        (testing "an HTTP action file with a wrong value fails to load like any entity, naming the entity and the value"
          (let [e (is (thrown? Exception (load-file! content)))]
            (is (serialization/load-error? e))
            (is (=? {:model :model/Action :id "2cfpNUk0Pb5sItOz4jVAg"} (ex-data e)))
            (is (str/includes? (u/strip-error e nil) "http_action.request.headers"))))
        (testing "an import that continues on errors reports the entity it couldn't load"
          (is (=? [{:model :model/Action :id "2cfpNUk0Pb5sItOz4jVAg"}]
                  (map ex-data (:errors (load-file! content {:continue-on-error true}))))))
        (is (not (t2/exists? :model/Action :entity_id "2cfpNUk0Pb5sItOz4jVAg")))))))

(deftest query-key-import-test
  (mt/with-model-cleanup [:model/Action]
    (testing "a hand-edited HTTP action file holding a query fails, naming the entity"
      (let [e (is (thrown? Exception (load-file! (str/replace @http-actions.tu/request-discount-yaml
                                                              "serdes/meta:\n" "query: []\nserdes/meta:\n"))))]
        (is (=? {:model :model/Action :id "2cfpNUk0Pb5sItOz4jVAg"} (ex-data e)))
        (is (str/includes? (u/strip-error e nil) "an HTTP action has neither query nor implicit"))))))

(def ^:private service-eid
  "The entity id of the service that [[import-service-with-actions-test]] imports, which no other test stores."
  "importedservicehttp01")

(defn- action-file
  "The file of an HTTP action modelled on [[http-actions.tu/request-discount-yaml]], named `action-name` with
  `entity-id`, naming the service with [[service-eid]] and sending its request to `path`."
  [action-name entity-id path]
  (-> @http-actions.tu/request-discount-yaml
      (str/replace "name: requestDiscount" (str "name: " action-name))
      (str/replace "2cfpNUk0Pb5sItOz4jVAg" entity-id)
      (str/replace http-actions.tu/crm-service-eid service-eid)
      (str/replace "\"/api/v2/deals/{{params.deal_id}}/discounts\"" (pr-str path))))

(deftest import-service-with-actions-test
  (testing "one import of a service and of actions that name it loads the service first, so it checks each action on it"
    (mt/with-premium-features #{:data-apps}
      (mt/with-model-cleanup [:model/Action :model/HttpService]
        (let [report (load-files! {"collections/data_apps/app/a.yaml" (in-app (action-file "importedA" "importedactionhttp001"
                                                                                           "/deals/{{params.deal_id}}"))
                                   "collections/data_apps/app/b.yaml" (in-app (action-file "importedB" "importedactionhttp002"
                                                                                           "/deals/{{params.missing}}"))
                                   "services/imported.yaml"           (-> @http-actions.tu/crm-service-yaml
                                                                          (str/replace http-actions.tu/crm-service-eid service-eid)
                                                                          (str/replace "name: CRM" "name: Imported CRM"))}
                                  {:continue-on-error true})]
          (testing "an action whose request its service makes wrong is refused"
            (is (=? [{:model :model/Action :id "importedactionhttp002"}] (map ex-data (:errors report))))
            (is (not (t2/exists? :model/Action :entity_id "importedactionhttp002"))))
          (testing "and the other runs on the service"
            (is (=? {:definition {:service service-eid :request {:url "{{variables.crm_base_url}}/deals/{{params.deal_id}}"}}}
                    (http-actions.resolve/resolve-action
                     (t2/select-one :model/Action :entity_id "importedactionhttp001"))))))))))

(deftest export-action-with-service-test
  (testing "an export of an HTTP action takes the service it names, and no other"
    (http-actions.tu/with-crm-service
      (mt/with-temp [:model/HttpService {other-eid :entity_id} {:name "Other" :request {:url "https://other.example"}}]
        (mt/with-model-cleanup [:model/Action]
          (let [{:keys [id]} (http-actions.tu/load-request-discount!)
                exported     (set (for [entity (into [] (extract/extract {:targets [[:model/Action id]] :no-settings true}))]
                                    [(:model (last (:serdes/meta entity))) (:entity_id entity)]))]
            (is (contains? exported ["Action" "2cfpNUk0Pb5sItOz4jVAg"]))
            (is (contains? exported ["HttpService" http-actions.tu/crm-service-eid]))
            (is (not (contains? exported ["HttpService" other-eid])))))))))

(deftest export-leaves-out-builtin-services-test
  (testing "an export of an HTTP action that names a built-in service leaves the service out: every instance has it"
    (mt/with-temp [:model/HttpService {builtin-eid :entity_id} {:name    "Built-in Mail"
                                                                :builtin "builtin_mail"
                                                                :request {:url "https://mail.example"}}
                   :model/Action      {id :id}                  {:type        :http_action
                                                                 :name        "sendMail"
                                                                 :http_action {:service builtin-eid :request {:method "POST"}}}]
      (let [exported (set (for [entity (into [] (extract/extract {:targets [[:model/Action id]] :no-settings true}))]
                            [(:model (last (:serdes/meta entity))) (:entity_id entity)]))]
        (is (contains? exported ["Action" (t2/select-one-fn :entity_id :model/Action :id id)]))
        (is (not (contains? exported ["HttpService" builtin-eid])))))))

(defn- service-file
  "The file of a service named `service-name` with `entity-id`, modelled on [[http-actions.tu/crm-service-yaml]]."
  [service-name entity-id]
  (-> @http-actions.tu/crm-service-yaml
      (str/replace http-actions.tu/crm-service-eid entity-id)
      (str/replace "name: CRM" (str "name: " service-name))))

(deftest import-of-builtin-entity-id-refused-test
  (mt/with-model-cleanup [:model/HttpService]
    (testing "a service file with the entity id of a built-in that the worktree holds fails, naming the entity"
      (mt/with-temp [:model/HttpService _ {:name      "Built-in Mail"
                                           :builtin   "builtin_mail"
                                           :entity_id "builtinmailservice001"
                                           :request   {:url "https://mail.example"}}]
        (let [e (is (thrown? Exception (load-files! {"services/mail.yaml" (service-file "Mail" "builtinmailservice001")} {})))]
          (is (serialization/load-error? e))
          (is (=? {:model :model/HttpService :id "builtinmailservice001"} (ex-data e)))
          (is (=? {:name "Built-in Mail" :request {:url "https://mail.example"}}
                  (t2/select-one :model/HttpService :entity_id "builtinmailservice001"))))))
    (testing "and so does one with the entity id of a shipped built-in that the worktree lacks"
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
        (mdb/with-worktree-scope worktree-id
          (let [slack-eid (:entity_id (first (filter #(= "slack" (:builtin %)) (builtin-services/all))))
                e         (is (thrown? Exception (load-files! {"services/slack.yaml" (service-file "My Slack" slack-eid)} {})))]
            (is (=? {:model :model/HttpService :id slack-eid} (ex-data e)))
            (is (not (t2/exists? :model/HttpService :entity_id slack-eid)))))))))
