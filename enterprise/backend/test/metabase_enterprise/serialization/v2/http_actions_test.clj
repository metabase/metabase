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
  "Loads a dump holding `content` as the file `collections/data_actions/requestdiscount.yaml`, whatever action it
  holds, with `opts` of [[ee.serialization/load-metabase!]], returning its report."
  [content & {:as opts}]
  (load-files! {"collections/data_actions/requestdiscount.yaml" content} opts))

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
    (testing "a hand-edited HTTP action file holding an implicit action fails, naming the entity"
      (let [e (is (thrown? Exception (load-file! (str/replace @http-actions.tu/request-discount-yaml
                                                              "serdes/meta:\n"
                                                              "implicit:\n- kind: row/create\nserdes/meta:\n"))))]
        (is (=? {:model :model/Action :id "2cfpNUk0Pb5sItOz4jVAg"} (ex-data e)))
        (is (str/includes? (u/strip-error e nil) "{:implicit \"disallowed key\"}"))))))
