(ns metabase-enterprise.metabot.doctor.tools.instance-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.instance :as doctor.instance]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures])
  (:import
   (java.time ZoneId)))

(set! *warn-on-reflection* true)

;; each tool reads the secrets of the instance from the app DB to redact its output
(use-fixtures :once (fixtures/initialize :db))

(defn- instance-status []
  (:output (tools.core/handle doctor.instance/instance-status-tool {} nil)))

(deftest ^:parallel instance-status-test
  (let [out (instance-status)]
    (testing "version, hosting, plan and token features"
      (is (str/includes? out (str "Metabase version: " config/mb-version-string)))
      (is (re-find #"(?m)^Hosting: (Metabase Cloud|self-hosted)$" out))
      (is (re-find #"(?m)^Plan: " out))
      (is (re-find #"(?m)^Token features on: " out)))
    (testing "the time zone of the server"
      (is (str/includes? out (str "Server time zone: " (ZoneId/systemDefault)))))
    (testing "the type of the application database"
      (is (str/includes? out (str "Application database: " (name (mdb/db-type))))))))

(def ^:private server-line-patterns
  [#"(?m)^Java: \d" #"(?m)^OS: " #"(?m)^JVM memory: max .+, available processors \d+"
   #"(?m)^Application database version: "])

(deftest instance-status-self-hosted-test
  (testing "a self-hosted instance also shows the facts of a bug report about the server and the application database"
    (mt/with-premium-features #{}
      (let [out                            (instance-status)
            {:keys [database jdbc-driver]} (mdb/application-database-details)]
        (is (re-find #"(?m)^Hosting: self-hosted$" out))
        (doseq [pattern server-line-patterns]
          (is (re-find pattern out) (str pattern)))
        (testing "no hosting environment, as `DATABASE_URL` does not tell the host"
          (is (not (str/includes? out "Hosting environment"))))
        (is (str/includes? out (str "Application database version: " (:name database) " " (:version database)
                                    ", JDBC driver " (:name jdbc-driver) " " (:version jdbc-driver))))))))

(deftest instance-status-cloud-test
  (testing "Metabase Cloud shows the time zone, but not the server facts or the version of the application database"
    (mt/with-premium-features #{:hosting}
      (let [out (instance-status)]
        (is (re-find #"(?m)^Hosting: Metabase Cloud$" out))
        (is (str/includes? out "Server time zone: "))
        (doseq [pattern server-line-patterns]
          (is (not (re-find pattern out)) (str pattern)))
        (is (re-find #"(?m)^Application database: [a-z0-9]+(, which is not for production use)?$" out))))))

(deftest instance-status-app-db-version-read-fails-test
  (testing "when the read of the version of the application database fails, the other lines stay"
    (mt/with-premium-features #{}
      (mt/with-dynamic-fn-redefs [mdb/application-database-details (fn [] (throw (ex-info "no connection" {})))]
        (let [out (instance-status)]
          (is (str/includes? out (str "Metabase version: " config/mb-version-string)))
          (is (re-find #"(?m)^Hosting: self-hosted$" out))
          (is (re-find #"(?m)^Java: \d" out))
          (is (str/includes? out (str "Application database: " (name (mdb/db-type)))))
          (is (re-find #"(?m)^Application database version: Metabase could not read it$" out))
          (is (not (str/includes? out "no connection"))))))))
