(ns metabase-enterprise.serialization.v2.http-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- load-file!
  "Loads a dump holding `content` as the file `actions/requestdiscount.yaml`, whatever action it holds, with `opts` of
  [[ee.serialization/load-metabase!]], returning its report."
  [content & {:as opts}]
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (let [file (io/file dump-dir "actions" "requestdiscount.yaml")]
      (io/make-parents file)
      (spit file content)
      (ee.serialization/load-metabase! (ee.serialization/ingest-yaml dump-dir) (merge {:reindex? false} opts)))))

(defn- thrown
  "The error `thunk` throws, or nil."
  [thunk]
  (try (thunk) nil (catch Exception e e)))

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
                "of any entity, and keeps the keys of the request's own maps, such as its JSON body's")
    ;; the definition check needs the feature: without it, an import stores the definition unchecked
    (doseq [features [#{:data-apps} #{}]]
      (testing (str "with the features " features)
        (mt/with-premium-features features
          (let [yaml   @http-actions.tu/request-discount-yaml
                edited (-> yaml
                           (with-text-after "  env: [crm_base_url]\n" "  version: 2\n")
                           (with-text-after "      max_length: 500\n" "      max_lenght: 5\n")
                           (with-text-after "        priority: \"{{params.priority}}\"\n" "        retries: 3\n")
                           (with-text-after "    sign_identity: true\n" "    retries: 3\n")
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

(deftest unknown-keys-template-action-import-test
  (testing "an import drops the keys a template action's definition doesn't declare, and keeps its config's names"
    (mt/with-premium-features #{}
      (let [yaml   (slurp (io/resource "http_actions/file_bug_report.yaml"))
            edited (-> yaml
                       (with-text-after "  template: github/create_issue\n" "  version: 2\n")
                       (with-text-after "    repo: support\n" "    retries: 3\n")
                       (with-text-after "{ max_length: 120" ", max_lenght: 5"))]
        (is (= (assoc-in (stored! yaml :http_action_provider "j6IrggZQ45BQ5XHii-ugP") [:config :retries] 3)
               (stored! edited :http_action_provider "j6IrggZQ45BQ5XHii-ugP")))))))

(deftest wrong-value-import-test
  ;; the definition check needs the feature: without it, an import stores the definition unchecked
  (mt/with-premium-features #{:data-apps}
    (mt/with-model-cleanup [:model/Action]
      (let [content (with-text-after @http-actions.tu/request-discount-yaml
                      "      X-Idempotency-Key: \"{{request.id}}\"\n" "      X-Count: 3\n")]
        (testing "an HTTP action file with a wrong value fails to load like any entity, naming the entity and the value"
          (let [e (thrown #(load-file! content))]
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
      (let [e (thrown #(load-file! (str/replace @http-actions.tu/request-discount-yaml
                                                "serdes/meta:\n" "query: []\nserdes/meta:\n")))]
        (is (=? {:model :model/Action :id "2cfpNUk0Pb5sItOz4jVAg"} (ex-data e)))
        (is (str/includes? (u/strip-error e nil) "an HTTP action has neither query nor implicit"))))))
