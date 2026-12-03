(ns metabase-enterprise.metabot.doctor.tools-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.redact :as redact]
   [metabase-enterprise.metabot.doctor.tools :as doctor.tools]
   [metabase.config.core :as config]
   [metabase.metabot.tools.core :as tools.core]))

(deftest ^:parallel redact-test
  (testing "redaction does not change the text yet, and nil becomes an empty string"
    (is (= "password=abc" (redact/redact "password=abc")))
    (is (= "" (redact/redact nil)))))

(deftest ^:parallel instance-status-test
  (let [out (:output (tools.core/handle doctor.tools/instance-status-tool {} nil))]
    (testing "version, edition, hosting, plan and token features"
      (is (str/includes? out (str "Metabase version: " config/mb-version-string)))
      (is (re-find #"(?m)^Edition: Enterprise code, with(out)? an active license token$" out))
      (is (re-find #"(?m)^Hosting: (Metabase Cloud|self-hosted)$" out))
      (is (re-find #"(?m)^Plan: " out))
      (is (re-find #"(?m)^Token features on: " out)))))
