(ns metabase.app-db.snapshot-test-util-test
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.schema-migrations-test.impl :as impl]
   [metabase.app-db.snapshot-test-util :as snapshot]
   [metabase.app-db.snapshot-test-util.generate :as generate]
   [metabase.app-db.snapshot-test-util.server :as server]
   [metabase.test :as mt]
   [metabase.util.encryption-test :as encryption-test])
  (:import
   (java.sql Connection Statement)))

(set! *warn-on-reflection* true)

(deftest flavors-agree-test
  (testing "every flavor has a dumper, and every flavor but H2 a pinned server to dump it from"
    (is (= snapshot/flavors
           (set (keys @#'generate/flavor->dumper))))
    (is (= (disj snapshot/flavors :h2)
           (set (keys @#'server/flavor->server))))))

(deftest statements-test
  (testing "a snapshot file's statements come back without its comment header, ignoring a separator inside a line"
    (let [written ["INSERT INTO t VALUES ('a;\n--;; not a separator')" "SELECT 2"]]
      (is (= ["INSERT INTO t VALUES ('a;\n--;; not a separator');"
              "SELECT 2;"]
             (snapshot/statements (#'generate/file-content snapshot/snapshot-version :h2 written))))))
  (testing "a statement that opens with a comment line is kept"
    (is (= ["-- why\nSELECT 1"]
           (snapshot/statements "-- why\nSELECT 1\n--;;\n-- only a comment")))))

(deftest load-order-test
  (let [stmts ["CREATE TABLE a (id INT)"
               "CREATE OR REPLACE SQL SECURITY INVOKER VIEW `v` AS SELECT 1"
               "INSERT INTO a VALUES (1)"
               "CREATE OR REPLACE SQL SECURITY DEFINER VIEW `w` AS SELECT 2"]]
    (testing "the MySQL family creates its views once the session guards are off, in their original order"
      (is (= [["CREATE TABLE a (id INT)"
               "INSERT INTO a VALUES (1)"]
              ["CREATE OR REPLACE SQL SECURITY INVOKER VIEW `v` AS SELECT 1"
               "CREATE OR REPLACE SQL SECURITY DEFINER VIEW `w` AS SELECT 2"]]
             (#'snapshot/load-order :mariadb stmts))))
    (testing "other flavors run everything in order under the guards"
      (is (= [stmts []]
             (#'snapshot/load-order :postgres stmts))))))

(defn- executed-snapshot-sql! [db-type flavor stmts]
  (mt/with-temp-file [path]
    (spit path (#'generate/file-content snapshot/snapshot-version flavor stmts))
    (let [executed (atom [])
          stmt     (proxy [Statement] []
                     (execute [sql] (swap! executed conj sql) false)
                     (close []))
          conn     (proxy [Connection] []
                     (createStatement [] stmt)
                     (getAutoCommit [] false)
                     (commit []))]
      (mt/with-dynamic-fn-redefs [snapshot/flavor          (constantly flavor)
                                  snapshot/snapshot-file   (constantly (io/file path))
                                  snapshot/session-guards (constantly [[] []])]
        (snapshot/load-snapshot! conn db-type))
      @executed)))

(deftest mysql-changelog-batch-size-test
  (let [prefix "INSERT INTO `DATABASECHANGELOG` (`ID`, `ORDEREXECUTED`) VALUES "
        rows   (mapv #(format "('%d',%d)" % %) (range 101))]
    (is (= [(str prefix (str/join "," (pop rows)) ";")
            (str prefix (peek rows) ";")]
           (executed-snapshot-sql! :mysql :mysql (mapv #(str prefix %) rows))))))

(deftest mysql-changelog-batch-boundaries-test
  (let [prefix    "INSERT INTO `DATABASECHANGELOG` (`ID`, `AUTHOR`) VALUES "
        row       "('a,; VALUES (\\'tern\\')','it''s a \"bird\"')"
        other-row "('b',NULL)"
        stmts     [(str prefix row) (str prefix other-row)]
        batch     (str prefix row "," other-row ";")
        view      "CREATE OR REPLACE SQL SECURITY INVOKER VIEW `v` AS SELECT 1"]
    (is (= [batch batch (str view ";")]
           (executed-snapshot-sql! :mysql :mysql (into (conj stmts view) stmts))))
    (doseq [separators [["INSERT INTO `DATABASECHANGELOG` (`AUTHOR`, `ID`) VALUES ('tern','c')"]
                        ["INSERT INTO `other_table` (`ID`, `AUTHOR`) VALUES ('c','tern')"
                         "INSERT INTO `other_table` (`ID`, `AUTHOR`) VALUES ('d','owl')"]
                        ["INSERT INTO `DATABASECHANGELOG` VALUES ('c','tern')"
                         "INSERT INTO `DATABASECHANGELOG` VALUES ('d','owl')"]
                        [(str prefix "('c','tern'),('d','owl')")
                         (str prefix "('e','tern'),('f','owl')")]]]
      (is (= (concat [batch] (map #(str % ";") separators) [batch])
             (executed-snapshot-sql! :mysql :mysql (into stmts (concat separators stmts))))
          (pr-str separators)))))

(deftest non-mysql-changelog-inserts-stay-separate-test
  (let [stmts ["INSERT INTO `DATABASECHANGELOG` (`ID`) VALUES ('a')"
               "INSERT INTO `DATABASECHANGELOG` (`ID`) VALUES ('b')"]]
    (doseq [[db-type flavor] [[:h2 :h2]
                              [:postgres :postgres]
                              [:mysql :mariadb]
                              [:mysql :mariadb-legacy-timestamp]]]
      (is (= (mapv #(str % ";") stmts)
             (executed-snapshot-sql! db-type flavor stmts))
          (name flavor)))))

(defn- one-statement-file []
  (doto (java.io.File/createTempFile "snapshot" ".sql")
    (.deleteOnExit)
    (spit "SELECT 1")))

(deftest load-snapshot-restores-session-guards-test
  (testing "a failing guard still runs the statements that undo the guards, so the connection is not left relaxed"
    (impl/with-temp-empty-app-db [conn :h2]
      (mt/with-dynamic-fn-redefs [snapshot/snapshot-file   (constantly (one-statement-file))
                                  snapshot/session-guards (fn [_flavor]
                                                            [["SET @MB_RELAXED = 1" "NOT VALID SQL"]
                                                             ["SET @MB_RESTORED = 1"]])]
        (is (thrown? Exception (snapshot/load-snapshot! conn :h2))))
      (is (= [{:restored 1}]
             (jdbc/query {:connection conn} ["SELECT @MB_RESTORED AS restored"]))))))

(deftest load-snapshot-keeps-the-first-failure-test
  (testing "when restoring the guards fails too, the error that stopped the load is the one thrown"
    (impl/with-temp-empty-app-db [conn :h2]
      (mt/with-dynamic-fn-redefs [snapshot/snapshot-file   (constantly (one-statement-file))
                                  snapshot/session-guards (fn [_flavor]
                                                            [["NOT VALID SQL"]
                                                             ["ALSO NOT VALID"]])]
        (let [e (try
                  (snapshot/load-snapshot! conn :h2)
                  nil
                  (catch Exception e e))]
          (is (=? {:message    #"(?s).*NOT VALID SQL.*"
                   :suppressed [{:message #"(?s).*ALSO NOT VALID.*"}]}
                  {:message    (ex-message e)
                   :suppressed (mapv (fn [^Throwable s] {:message (ex-message s)})
                                     (.getSuppressed ^Throwable e))})))))))

(deftest load-snapshot-keeps-the-first-failure-on-a-dead-connection-test
  (testing "when the connection dies before autocommit is restored, the error that stopped the load is the one thrown"
    (impl/with-temp-empty-app-db [conn :h2]
      (mt/with-dynamic-fn-redefs [snapshot/snapshot-file   (constantly (one-statement-file))
                                  snapshot/session-guards (fn [_flavor]
                                                            [["NOT VALID SQL"]
                                                             ["SHUTDOWN IMMEDIATELY"]])]
        (let [e (try
                  (snapshot/load-snapshot! conn :h2)
                  nil
                  (catch Exception e e))]
          (is (=? {:message    #"(?s).*NOT VALID SQL.*"
                   :suppressed [#"(?s).*Database is already closed.*"]}
                  {:message    (ex-message e)
                   :suppressed (mapv ex-message (.getSuppressed ^Throwable e))})))))))

(deftest version-for-start-test
  (impl/with-temp-empty-app-db [conn :h2]
    (let [ids             (mapv first (snapshot/changesets conn))
          before-boundary (first ids)
          after-boundary  (last ids)
          after           (fn [version]
                            (get ids (inc (.indexOf ^java.util.List ids (snapshot/through-changeset-id version)))))]
      (testing "a snapshot can stand in for a start after its boundary, and not for one before it"
        ;; without a key whatever the environment sets, since a key alone makes the snapshot unusable
        (encryption-test/with-secret-key nil
          (is (= snapshot/snapshot-version (snapshot/version-for-start conn :h2 after-boundary)))
          (is (nil? (snapshot/version-for-start conn :h2 before-boundary)))
          (testing "the snapshot with the latest boundary before the start is the one used"
            (is (= snapshot/snapshot-versions
                   (map (comp #(snapshot/version-for-start conn :h2 %) after) snapshot/snapshot-versions)))
            (is (= (cons nil (butlast snapshot/snapshot-versions))
                   (map (comp #(snapshot/version-for-start conn :h2 %) snapshot/through-changeset-id)
                        snapshot/snapshot-versions))))))
      (testing "it is never used with an encryption key, since it was generated without one"
        (encryption-test/with-secret-key "dont-tell-anyone-about-this"
          (is (nil? (snapshot/version-for-start conn :h2 after-boundary))))))))

(defn- do-with-empty-fetch-state [thunk]
  (let [fetched  @#'snapshot/fetched
        offline? @#'snapshot/offline?
        before   [@fetched @offline?]]
    (try
      (reset! fetched {})
      (reset! offline? false)
      (thunk offline?)
      (finally
        (reset! fetched (first before))
        (reset! offline? (second before))))))

(deftest snapshot-file-never-throws-test
  (testing "a fetch failure makes the snapshot unavailable, so tests migrate from scratch"
    (testing "the fetch script cannot run"
      (do-with-empty-fetch-state
       (fn [offline?]
         (mt/with-dynamic-fn-redefs [snapshot/fetch-script (constantly (java.io.File. "/no/such/fetch"))]
           (is (nil? (snapshot/snapshot-file "v65" :h2)))
           (is (false? @offline?))))))
    (testing "the fetch script fails, for example with a checksum mismatch, and is not run again for that file"
      (do-with-empty-fetch-state
       (fn [offline?]
         (let [runs (atom 0)]
           (mt/with-dynamic-fn-redefs [snapshot/run-fetch-script (fn [_path]
                                                                   (swap! runs inc)
                                                                   {:exit 1, :err "Checksum mismatch"})]
             (is (nil? (snapshot/snapshot-file "v65" :h2)))
             (is (nil? (snapshot/snapshot-file "v65" :h2)))
             (is (= 1 @runs))
             (is (false? @offline?)))))))
    (testing "the CDN cannot be reached, so this JVM uses only the cache"
      (do-with-empty-fetch-state
       (fn [offline?]
         (mt/with-dynamic-fn-redefs [snapshot/run-fetch-script (constantly {:exit 2, :err "Could not download"})]
           (is (nil? (snapshot/snapshot-file "v65" :h2)))
           (is (true? @offline?))))))))

(deftest published-versions-test
  (testing "a version is published once its meta.edn has a :generated-at, and keeps the :executed-at a person set"
    (mt/with-dynamic-fn-redefs [snapshot/all-versions  (constantly ["v65" "v67"])
                                snapshot/snapshot-meta {"v65" {:executed-at  "2026-10-26T00:00:00Z"
                                                               :generated-at "2026-11-30T00:00:00Z"}
                                                        "v67" {:executed-at "2027-01-15T00:00:00Z"}}]
      (is (= ["v67"] (snapshot/pending-versions)))
      (is (= (java.time.OffsetDateTime/parse "2026-10-26T00:00:00Z")
             (snapshot/executed-at "v65")))))
  (testing "regenerating writes each meta.edn with the same text, apart from :generated-at"
    (doseq [version snapshot/snapshot-versions
            :let    [meta-file (str "test_resources/app_db_snapshots/" version "/meta.edn")
                     current   (slurp meta-file)
                     generated (second (re-find #":generated-at\s+\"([^\"]+)\"" current))]]
      (is (= current
             (generate/meta-content version (java.time.Instant/parse generated)))
          version)))
  (testing "a time at a whole minute keeps its seconds"
    (is (re-find #"\"2027-01-15T00:00:00Z\"}"
                 (generate/meta-content "v65" (java.time.Instant/parse "2027-01-15T00:00:00Z")))))
  (testing "a meta.edn without :executed-at gives a clear error"
    (mt/with-dynamic-fn-redefs [snapshot/snapshot-meta (constantly {:through-changeset-id "v67.2027-01-15T00:00:00"})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs an :executed-at"
                            (snapshot/executed-at "v67"))))))
