(ns ^:mb/driver-tests metabase.test.data.redshift-test
  "Tests for where the Redshift test extensions put a dataset. None of them queries Redshift."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.redshift :as redshift.tx]
   [metabase.test.data.sql :as sql.tx]))

(set! *warn-on-reflection* true)

(def ^:private static-dbdef
  (tx/map->DatabaseDefinition
   {:database-name     "bird-flocks-unit"
    :table-definitions [{:table-name        "bird"
                         :field-definitions []
                         :rows              [[1]]}]
    :options           {:static true}}))

(def ^:private private-dbdef
  (assoc static-dbdef
         :database-name "private-flocks-unit"
         :options {}))

(defn- forget-datasets!
  "Remove the test datasets from the record that [[redshift.tx/dataset-schema]] keeps."
  []
  (swap! @#'redshift.tx/dataset-schemas dissoc (:database-name static-dbdef) (:database-name private-dbdef)))

(deftest shared-schema-test
  (mt/test-driver :redshift
    (let [shared-schema #'redshift.tx/shared-schema
          shared        (shared-schema static-dbdef)]
      (testing "a static dataset gets one shared schema, stamped with the date and keyed by its definition"
        (is (re-matches #"sha_\d{4}_\d{2}_\d{2}_v\d+_[0-9a-f]{16}_bird_flocks_unit" shared))
        (is (= shared
               (shared-schema static-dbdef))))
      (testing "a changed definition gets a different schema"
        (is (not= shared
                  (shared-schema (assoc-in static-dbdef [:table-definitions 0 :rows] [[2]]))))))))

(deftest dataset-schema-test
  (mt/test-driver :redshift
    (try
      (let [session (redshift.tx/unique-session-schema)
            shared  (#'redshift.tx/shared-schema static-dbdef)]
        (testing "a name that no definition was seen for is in the session schema"
          (is (= session
                 (redshift.tx/dataset-schema (:database-name static-dbdef)))))
        (testing "given the definition"
          (is (= shared
                 (redshift.tx/dataset-schema static-dbdef)))
          (is (= session
                 (redshift.tx/dataset-schema private-dbdef))))
        (#'redshift.tx/remember-dataset-schema! static-dbdef)
        (#'redshift.tx/remember-dataset-schema! private-dbdef)
        (testing "given only the name, once a test extension method was handed the definition"
          (is (= shared
                 (redshift.tx/dataset-schema (:database-name static-dbdef))))
          (is (= session
                 (redshift.tx/dataset-schema (:database-name private-dbdef))))
          (is (= [shared "bird_flocks_unit_bird"]
                 (sql.tx/qualified-name-components :redshift (:database-name static-dbdef) "bird")))
          (is (= shared
                 (tx/fake-sync-schema :redshift (:database-name static-dbdef)))))
        (testing "the default dataset is found by name alone"
          (let [schema (redshift.tx/dataset-schema "test-data")]
            (is (str/starts-with? schema "sha_"))
            (is (str/ends-with? schema "_test_data")))))
      (finally
        (forget-datasets!)))))

(deftest connection-details-test
  (mt/test-driver :redshift
    (try
      (let [session (redshift.tx/unique-session-schema)]
        (testing "a static dataset's Database sees its shared schema and the session schema"
          (is (= (str "spectrum," (#'redshift.tx/shared-schema static-dbdef) "," session)
                 (:schema-filters-patterns (tx/dbdef->connection-details :redshift :db static-dbdef)))))
        (testing "any other Database sees the session schema"
          (is (= (str "spectrum," session)
                 (:schema-filters-patterns (tx/dbdef->connection-details :redshift :db private-dbdef))))
          (is (= (str "spectrum," session)
                 (:schema-filters-patterns (tx/dbdef->connection-details :redshift nil nil))))))
      (finally
        (forget-datasets!)))))

(deftest table-perms-schemas-test
  (mt/test-driver :redshift
    (testing "the schemas to grant usage on are read from the qualified table names"
      (is (= #{"sha_x" "temp_y"}
             (set (#'redshift.tx/table-perms-schemas {"\"sha_x\".\"test_data_venues\""   {}
                                                      "\"sha_x\".\"test_data_checkins\"" {}
                                                      "\"temp_y\".\"my_table\""          {}})))))))
