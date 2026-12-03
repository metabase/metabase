(ns metabase-enterprise.metabot.doctor.tools.instance-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.instance :as doctor.instance]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools.core]))

(set! *warn-on-reflection* true)

(deftest ^:parallel instance-status-test
  (let [out (:output (tools.core/handle doctor.instance/instance-status-tool {} nil))]
    (testing "version, edition, hosting, plan and token features"
      (is (str/includes? out (str "Metabase version: " config/mb-version-string)))
      (is (re-find #"(?m)^Edition: Enterprise code, with(out)? an active license token$" out))
      (is (re-find #"(?m)^Hosting: (Metabase Cloud|self-hosted)$" out))
      (is (re-find #"(?m)^Plan: " out))
      (is (re-find #"(?m)^Token features on: " out)))
    (testing "the type of the application database"
      (is (str/includes? out (str "Application database: " (name (mdb/db-type))))))))
