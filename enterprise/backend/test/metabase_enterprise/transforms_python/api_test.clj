(ns ^:mb/driver-tests ^:mb/transforms-python-test metabase-enterprise.transforms-python.api-test
  "Tests for /api/ee/transforms-python endpoints."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.test-util :as transforms.tu]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest test-run-test
  (mt/test-drivers #{:postgres}
    (mt/with-premium-features #{:transforms-basic :transforms-python}
      (let [program ["import pandas as pd"
                     "import sys"
                     "def transform():"
                     "  print(\"out1\")"
                     "  print(\"err1\", file=sys.stderr)"
                     "  print(\"out2\")"
                     "  print(\"err2\", file=sys.stderr)"
                     "  return pd.DataFrame({'x': [42, 43]})"]
            body    {:source_tables [(transforms.tu/default-source-table-entry)]
                     :code (str/join "\n" program)}
            {:keys [error logs output]} (mt/user-http-request :crowberto :post 200 "ee/transforms-python/test-run" body)]
        (is (nil? error))
        (is (str/includes? logs "out1\nerr1\nout2\nerr2"))
        (is (=? {:cols [{:name "x"}] :rows [{:x 42} {:x 43}]} output))))))

(defn- test-run [& {:keys [program user features source-tables extra-opts]
                    :or   {program       ["import pandas as pd" "def transform():" "  return pd.DataFrame()"]
                           user          :crowberto
                           features      #{:transforms :transforms-python}}}]
  (let [source-tables (or source-tables
                          [(transforms.tu/default-source-table-entry)])
        body (merge {:source_tables source-tables, :code (str/join "\n" program)} extra-opts)]
    (mt/with-premium-features features
      (mt/user-http-request-full-response user :post "ee/transforms-python/test-run" body))))

(deftest test-run-with-inputs-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/python)
    (mt/dataset transforms-dataset/transforms-test
      (let [program       ["def transform(customers):" "  return customers"]
            source-tables [(transforms.tu/source-table-entry "customers" (mt/id :transforms_customers))]
            {:keys [status body]} (test-run :program program :source-tables source-tables)]
        (is (= 200 status))
        (is (nil? (:error body)))
        (is (seq (:rows (:output body))))))))

(deftest test-run-empty-results-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/python)
    (mt/dataset transforms-dataset/transforms-test
      (let [program       ["import pandas as pd" "def transform(customers):" "  return pd.DataFrame()"]
            source-tables [(transforms.tu/source-table-entry "customers" (mt/id :transforms_customers))]
            {:keys [status body]} (test-run :program program :source-tables source-tables)]
        (is (= 200 status))
        (is (nil? (:error body)))
        (is (empty? (:rows (:output body))))))))

(deftest test-run-error-test
  (mt/test-drivers #{:postgres}
    (let [program ["import pandas as pd" "def transform():" "  totallynotsourcecode"]
          {:keys [status body]} (test-run :program program)]
      (is (= 200 status))
      (is (=? {:message "Python execution failure (exit code 1)"} (:error body)))
      (is (str/includes? (:logs body "") "Traceback")))))

(deftest test-run-feature-test
  (mt/test-drivers #{:postgres}
    (is (=? {:status 402} (test-run :features #{})))
    (testing "transforms alone is not enough"
      (is (=? {:status 402} (test-run :features #{:transforms-basic}))))
    (is (=? {:status 200} (test-run :features #{:transforms-basic :transforms-python})))))

(deftest ^:synchronized test-run-permissions-test
  (mt/test-drivers (mt/normal-drivers-with-feature :transforms/python)
    (mt/with-data-analyst-role! (mt/user->id :lucky)
      (mt/with-model-cleanup [:model/PermissionsGroup]
        (let [[lucky-group] (perms-group/create-permissions-groups! [{:name "Lucky Transforms Group"}])]
          (mt/with-temp [:model/PermissionsGroupMembership _ {:group_id (:id lucky-group) :user_id (mt/user->id :lucky)}]
            (mt/with-db-perm-for-group! lucky-group (mt/id) :perms/transforms :yes
              (is (=? {:status 403} (test-run :user :rasta)))
              (is (=? {:status 200} (test-run :user :lucky :features #{:advanced-permissions :transforms :transforms-python}))))))))))

(deftest test-run-input-limit-test
  (mt/test-drivers #{:postgres}
    (mt/dataset transforms-dataset/transforms-test
      (testing "maximum"
        (is (=? {:status 400} (test-run :extra-opts {:per_input_row_limit 10000}))))
      (testing "minimum"
        (is (=? {:status 400} (test-run :extra-opts {:per_input_row_limit 0}))))
      (testing "truncates sources"
        (let [program       ["def transform(customers):" "  return customers"]
              source-tables [(transforms.tu/source-table-entry "customers" (mt/id :transforms_customers))]
              response      (test-run :program program :source-tables source-tables :extra-opts {:per_input_row_limit 2})]
          (is (=? {:body {:output {:rows #(= 2 (count %))}}} response)))))))

(deftest test-run-output-limit-test
  (mt/test-drivers #{:postgres}
    (testing "maximum"
      (is (=? {:status 400} (test-run :extra-opts {:output_row_limit 10000}))))
    (testing "minimum"
      (is (=? {:status 400} (test-run :extra-opts {:output_row_limit 0}))))
    (testing "truncates outputs"
      (let [program  ["import pandas as pd" "def transform():" "  return pd.DataFrame({'x': [1,2,3,4]})"]
            response (test-run :program program :extra-opts {:output_row_limit 2})]
        (is (=? {:body {:output {:rows #(= 2 (count %))}}} response))))))

(deftest ^:synchronized test-run-timeout-test
  (mt/test-drivers #{:postgres}
    (let [program ["import pandas as pd"
                   "import time"
                   "def transform():"
                   "  time.sleep(30)"
                   "  return pd.DataFrame()"]]
      (mt/with-temporary-setting-values [python-runner-test-run-timeout-seconds 1]
        (let [response (test-run :program program)]
          (is (=? {:body {:error {:message "Python execution timed out"}}} response)))))))

(deftest test-run-cols-meta-empty-return-test
  (mt/test-drivers #{:postgres}
    (let [program  ["import pandas as pd"
                    "def transform():"
                    "  return pd.DataFrame(columns=['y', 'z', 'x'])"]
          response (test-run :program program)]
      (is (=? {:output {:cols [{:name "y"} {:name "z"} {:name "x"}]}} (:body response))))))
