(ns mage.start-db-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [mage.start-db :as start-db]))

(set! *warn-on-reflection* true)

(def ^:private mysql-versions
  "A list in the form of endoflife.date: newest first, with one version that has no announced end of support,
  versions whose support ended on a date, and one whose support ended with no date."
  [{:cycle "26.10" :eol false        :releaseDate "2026-10-20"}
   {:cycle "9.7"   :eol "2999-04-30" :releaseDate "2026-04-21"}
   {:cycle "9.6"   :eol "2026-04-21" :releaseDate "2026-01-20"}
   {:cycle "8.4"   :eol "2999-04-30" :releaseDate "2024-04-30"}
   {:cycle "8.0"   :eol "2026-04-30" :releaseDate "2018-04-19"}
   {:cycle "5.5"   :eol true         :releaseDate "2010-12-03"}])

(deftest supported-version-test
  (with-redefs [start-db/all-versions (fn [info]
                                        (is (= "https://endoflife.date/api/mysql.json" (:eol-url info)))
                                        mysql-versions)]
    (testing "oldest is the oldest version whose support has not ended, also when a version has no end date"
      (is (= "8.4" (start-db/supported-version :mysql :oldest))))
    (testing "latest is the newest version whose support has not ended"
      (is (= "26.10" (start-db/supported-version :mysql :latest)))))
  (testing "a database that endoflife.date does not list needs no lookup"
    (with-redefs [start-db/all-versions (fn [_] (throw (ex-info "no lookup expected" {})))]
      (is (= "23.3" (start-db/supported-version :clickhouse :oldest)))
      (is (= "latest" (start-db/supported-version :clickhouse :latest)))))
  (testing "a database that is not in the table is an error"
    (is (thrown-with-msg? Exception #"No versions are known for ldap" (start-db/supported-version :ldap :latest)))))
