(ns metabase.app-db.liquibase.versions-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.liquibase.versions :as versions]
   [metabase.config.core :as config]
   [metabase.test :as mt]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs])
  (:import
   (liquibase.lockservice LockServiceFactory)))

(set! *warn-on-reflection* true)

(defn tag [s] (assoc config/mb-version-info :tag s))

;;; ------------------------------------------- the version being recorded ----------------------------------------

(deftest current-recorded-version-test
  (testing "real version tags are normalized to the edition-agnostic x.{major}... form"
    (with-redefs [config/mb-version-info (tag "v0.56.2")]
      (is (= "x.56.2" (versions/current-recorded-version)) "OSS")
      (is (= 56 (versions/current-recorded-major))))
    (with-redefs [config/mb-version-info (tag "v1.56.2")]
      (is (= "x.56.2" (versions/current-recorded-version)) "EE records the same as OSS"))
    (with-redefs [config/mb-version-info (tag "v0.56.0-SNAPSHOT")]
      (is (= "x.56.0-SNAPSHOT" (versions/current-recorded-version)) "off-head snapshot")
      (is (= 56 (versions/current-recorded-major)))))
  (testing "version->major parses the stored x. form"
    (is (= 55 (versions/version->major "x.55.2.1")))
    (is (= 9999 (versions/version->major versions/dev-version)))
    (is (nil? (versions/version->major nil)))))

(deftest prod-synthetic-version-fallback-warns-test
  (testing "a prod-mode binary that cannot parse its own version tag logs loudly before recording synthetic versions"
    (with-redefs [config/mb-version-info (tag "vUNKNOWN")
                  config/is-prod?        true]
      (reset! @#'versions/dev-version-fallback-logged? false)
      (mt/with-log-messages-for-level [messages :error]
        (is (= versions/dev-version (versions/current-recorded-version))
            "still falls back to the dev version so the instance can run")
        (is (= 1 (count (filter #(re-find #"development version" (:message %)) (messages))))
            "and logs an error explaining the degraded version tracking")
        (let [message (:message (first (filter #(re-find #"development version" (:message %)) (messages))))]
          (testing "the message names the bad tag, the version recorded, and what a release binary will do later"
            (is (re-find #"\"vUNKNOWN\"" message))
            (is (re-find #"x\.9999\.0\.0" message))
            (is (re-find #"Development build detected" message))
            (is (re-find #"version\.properties" message))))
        (versions/current-recorded-version)
        (is (= 1 (count (filter #(re-find #"development version" (:message %)) (messages))))
            "only once per process -- it is consulted several times per boot")))))

(deftest ^:parallel extract-numbers-special-case-test
  (testing "the v56 changesets that shipped in v55 report 55"
    (is (= 55 (first (#'versions/extract-numbers "v56.2025-06-05T16:48:48"))))
    (is (= 55 (first (#'versions/extract-numbers "v56.2025-05-19T16:48:48")))))
  (testing "the v65 view changesets that 1.64.2.1 ran, and 64 ships again, report 64"
    (is (= 64 (first (#'versions/extract-numbers "v65.2026-10-07T12:00:00"))))
    (is (= 64 (first (#'versions/extract-numbers "v65.2026-10-07T12:00:01")))))
  (is (= 60 (first (#'versions/extract-numbers "v60.ghdf99efd")))))

(deftest migrate-up-repairs-legacy-rollbacks-under-the-lock-test
  (testing "migrate up repairs a legacy rollback once it holds the migration lock, and not when there is nothing to run"
    (mt/with-temp-empty-app-db [_conn :h2]
      (let [lock-held-at-repair (atom [])
            repair              (dynamic-redefs/original-fn #'versions/repair-legacy-rollback!)]
        (mt/with-dynamic-fn-redefs [versions/repair-legacy-rollback!
                                    (fn [conn database unrun-change-sets]
                                      (swap! lock-held-at-repair conj
                                             (.hasChangeLogLock (.getLockService (LockServiceFactory/getInstance) database)))
                                      (repair conn database unrun-change-sets))]
          (mdb/migrate! (mdb/data-source) :up)
          (is (= [true] @lock-held-at-repair))
          (mdb/migrate! (mdb/data-source) :up)
          (is (= [true] @lock-held-at-repair)))))))
