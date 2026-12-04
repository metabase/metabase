(ns metabase-enterprise.serialization.v2.http-actions-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private fixture-yaml
  "The text of `actions/request_discount.yaml` of the test backend, an HTTP action as git holds it."
  (delay (slurp (io/resource "http_actions/request_discount.yaml"))))

(deftest storage-path-test
  (mt/with-model-cleanup [:model/Action]
    (let [[{:keys [id]}] (serialization/load :model/Action [(yaml/parse-string @fixture-yaml)])
          exported       (u/rfirst (serialization/export :model/Action (t2/select :model/Action :id id)))]
      (testing "an HTTP action is written to the top-level actions folder, its file named after its name"
        (is (= "actions/requestdiscount.yaml"
               (first (serialization/entity-file-paths (serialization/file-namer) [exported]))))))))

(defn- load-file!
  "Loads a dump holding `content` as the file `actions/requestdiscount.yaml`, with `opts` of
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

(deftest unknown-key-import-test
  (mt/with-model-cleanup [:model/Action]
    (let [content (str/replace @fixture-yaml "    sign_identity: true\n" "    sign_identity: true\n    retries: 3\n")]
      (testing "an HTTP action file with a key its definition doesn't have fails to load, naming the file and the key"
        (let [e (thrown #(load-file! content))]
          (is (serialization/load-error? e))
          (is (=? {:model :model/Action :id "2cfpNUk0Pb5sItOz4jVAg" :file "actions/requestdiscount.yaml"} (ex-data e)))
          (is (str/includes? (ex-message e) "actions/requestdiscount.yaml"))
          (is (str/includes? (u/strip-error e nil) "{:retries \"disallowed key\"}"))))
      (testing "an import that continues on errors reports the file it couldn't load"
        (is (=? [{:file "actions/requestdiscount.yaml"}]
                (map ex-data (:errors (load-file! content {:continue-on-error true}))))))
      (is (not (t2/exists? :model/Action :entity_id "2cfpNUk0Pb5sItOz4jVAg"))))))

(deftest query-key-import-test
  (mt/with-model-cleanup [:model/Action :model/Database]
    (let [content (str/replace @fixture-yaml
                               "serdes/meta:\n"
                               (str "query:\n"
                                    "- database_id: No such database\n"
                                    "  dataset_query:\n"
                                    "    database: No such database\n"
                                    "    lib/type: mbql/query\n"
                                    "    stages:\n"
                                    "    - lib/type: mbql.stage/native\n"
                                    "      native: UPDATE venues SET name = 'x'\n"
                                    "serdes/meta:\n"))]
      (testing "a hand-edited HTTP action file holding a query fails on the disallowed key, naming the file"
        (let [e (thrown #(load-file! content))]
          (is (=? {:file "actions/requestdiscount.yaml"} (ex-data e)))
          (is (str/includes? (u/strip-error e nil) "{:query [\"disallowed key\"]}"))))
      (is (not (t2/exists? :model/Database :name "No such database"))))))
