(ns metabase-enterprise.data-testing.health-test
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.executor :as data-testing.executor]
   [metabase-enterprise.data-testing.health :as data-testing.health]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.compress :as u.compress]
   [metabase.util.malli.registry :as mr]
   [metabase.util.yaml :as yaml])
  (:import
   (java.sql Connection)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- test-named
  "A test of a subject, as health takes it, with entity id and name `n`."
  [n]
  {:entity_id n :name n :passed? true :definition {:inputs [] :expectations []}})

(deftest ^:parallel verdict-test
  (let [failed  {:status :failed :expectations ["e1"]}
        invalid {:status :invalid :message "refused"}
        passed  {:status :passed}]
    (testing "a mutant is killed when a test fails, whatever the other tests did"
      (is (= {:verdict   :killed
              :caught_by [{:test_entity_id "a" :name "a" :expectations ["e1"]}]}
             (data-testing.health/verdict [[(test-named "a") failed] [(test-named "b") invalid]]))))
    (testing "invalid when no test fails and a run was refused or failed"
      (is (= {:verdict :invalid :error {:message "refused"}}
             (data-testing.health/verdict [[(test-named "a") passed] [(test-named "b") invalid]]))))
    (testing "survived when every test passes"
      (is (= {:verdict :survived}
             (data-testing.health/verdict [[(test-named "a") passed]]))))))

(deftest ^:parallel catch-rate-test
  (testing "killed over killed and survived; invalid mutants are left out"
    (is (= 0.75 (data-testing.health/catch-rate 3 1))))
  (testing "nil when no mutant was killed or survived"
    (is (nil? (data-testing.health/catch-rate 0 0)))))

(deftest ^:parallel mutant-verdict-schema-test
  (testing "the response schema states exactly the keys each verdict has"
    (let [caught {:test_entity_id "a" :name "a" :expectations ["e1"]}]
      (doseq [[verdict valid?] [[{:verdict :killed :caught_by [caught]}           true]
                                [{:verdict :killed}                               false]
                                [{:verdict :killed :caught_by []}                 false]
                                [{:verdict :survived}                             true]
                                [{:verdict :survived :caught_by [caught]}         false]
                                [{:verdict :invalid :error {:message "refused"}}  true]
                                [{:verdict :invalid}                              false]
                                [{:verdict :invalid :error {:message "x"} :caught_by [caught]} false]]]
        (testing (pr-str verdict)
          (is (= valid? (mr/validate ::data-testing.schema/adhoc-run.mutant-verdict verdict)))
          (is (= valid? (mr/validate ::data-testing.schema/adhoc-run.mutant
                                     (assoc verdict :id "drop-where@6" :operator "drop-where" :diff "")))))))
    (testing "and `verdict` builds each of them"
      (doseq [outcomes [[[(test-named "a") {:status :failed :expectations ["e1"]}]]
                        [[(test-named "a") {:status :passed}]]
                        [[(test-named "a") {:status :invalid :message "refused"}]]]]
        (is (mr/validate ::data-testing.schema/adhoc-run.mutant-verdict
                         (data-testing.health/verdict outcomes)))))))

;;; ------------------------------------------- Health against a warehouse -------------------------------------------

(defn- people-transform
  "A transform with the SQL `sql`."
  [sql]
  {:name   "People"
   :source {:type :query :query (lib/native-query (mt/metadata-provider) sql)}
   :target {:type     "table"
            :database (mt/id)
            :schema   (:schema (data-testing.test-util/table-ref :people))
            :name     "health_people"}})

(defn- people-test
  "The definition of a test that gives `people` the rows `rows` and has `expectations`."
  [rows expectations]
  {:inputs       [{:table   (data-testing.test-util/table-ref :people)
                   :format  :rows
                   :columns (data-testing.test-util/id+name)
                   :rows    rows}]
   :expectations expectations})

(defn- subject-health!
  "The health of a transform with the SQL `sql`, whose one test is a [[people-test]] of `rows` and `expectations`."
  [sql rows expectations]
  (mt/with-test-user :crowberto
    (data-testing.health/measure!
     {:entity_id "healthPeople000000001" :name "People" :from :instance}
     (people-transform sql)
     [{:entity_id  "healthTest00000000001"
       :name       "a test"
       :passed?    true
       :definition (people-test rows expectations)}]
     (atom {})
     (t/plus (t/instant) (t/hours 1)))))

(defn- named-people-sql
  "SQL that keeps the people with an id over 1 and a name. It has 7 mutants."
  []
  (str "SELECT id, name FROM " (data-testing.test-util/qualified :people) " WHERE id > 1 AND name IS NOT NULL"))

(defn- only-bob
  "An expectation that the output is Bob's row alone."
  []
  {:type    :equals
   :name    "only Bob"
   :format  :rows
   :columns (data-testing.test-util/id+name)
   :rows    [{"id" 2 "name" "Bob"}]})

(defn- named-people-health!
  "The health of a transform of [[named-people-sql]] whose one test passes, catches 5 mutants and misses 2."
  []
  (subject-health! (named-people-sql)
                   [{"id" 2 "name" "Bob"} {"id" 3 "name" nil}]
                   [(only-bob)]))

(defn- mutant-with
  "The mutant of the `operator` in the health entry `health`."
  [health operator]
  (some #(when (= operator (:operator %)) %) (:results health)))

(deftest invalid-mutant-left-out-of-catch-rate-test
  (testing "an invalid mutant is left out of the catch rate"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [run-adhoc-test! (dynamic-redefs/original-fn #'data-testing.runner/run-adhoc-test!)]
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                      (fn [subject-type subject definition verdicts options]
                                        ;; Only the `drop-where` mutant has no WHERE.
                                        (let [sql (lib/raw-native-query (get-in subject [:source :query]))]
                                          (when-not (str/includes? sql "WHERE")
                                            (throw (ex-info "refused" {}))))
                                        (run-adhoc-test! subject-type subject definition verdicts options))]
            (is (=? {:mutants 7 :killed 4 :survived 2 :invalid 1 :catch_rate (double 2/3)}
                    (named-people-health!)))))))))

(deftest run-time-limit-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
      (with-redefs [data-testing.health/run-limit-seconds {:min 1, :max 1}]
        (let [;; As a product instead of a quotient, a series has a billion rows.
              series  " AND (SELECT COUNT(*) FROM generate_series(1, 100000 / 10000) AS g) > 5"
              sleeps  (str (named-people-sql) " AND (SELECT COUNT(*) FROM (SELECT pg_sleep(1.5)) AS s) = 1")
              rows    [{"id" 2 "name" "Bob"} {"id" 3 "name" nil}]
              health! (fn [sql] (subject-health! sql rows [(only-bob)]))]
          (testing "the database stops a mutant that hardly ends, which is invalid and says why"
            (let [{:keys [status results]} (health! (str (named-people-sql) series))
                  slow                     (filter #(re-find #"time limit of 1 second" (get-in % [:error :message] ""))
                                                   results)]
              (is (= :measured status))
              (is (=? [{:operator "arithmetic-swap" :verdict :invalid}] slow))))
          (testing "after two of them no more mutants run, and the subject is not measured"
            (is (=? {:status :not_measured
                     :reason {:code "time-budget" :message #"With 2 of the planted bugs, .* time limit of 1 second.*"}}
                    (health! (str (named-people-sql) series series)))))
          (testing "the limit is one for the run: a statement after the one that it stops does not start"
            (let [sleeps (fn [n]
                           {:type :empty
                            :name n
                            :sql  "SELECT 1 WHERE (SELECT COUNT(*) FROM (SELECT pg_sleep(4)) AS s) = 0"})
                  timer  (u/start-timer)]
              (is (=? {:status :not_measured
                       :reason {:code "control-not-green" :message #"(?s).*reached the time limit of 1 second.*"}}
                      (subject-health! (named-people-sql) rows [(sleeps "first") (sleeps "second")])))
              (is (< (u/since-ms timer) 3500))))
          (testing "SQL that is slow without an edit is not measured, for that reason"
            (is (=? {:status :not_measured
                     :reason {:code "control-not-green" :message #"(?s).*reached the time limit of 1 second.*"}}
                    (health! sleeps))))
          (testing "a test's own run, on the same pool of connections, has no such limit"
            (is (=? {:status :passed}
                    (mt/with-test-user :crowberto
                      (data-testing.runner/run-adhoc-test! :transform
                                                           (people-transform sleeps)
                                                           (people-test rows [(only-bob)])
                                                           (atom {})
                                                           {}))))))))))

(deftest database-that-cannot-stop-a-run-is-not-measured-test
  (testing "no run of health starts on a database whose driver takes no statement timeout, as ClickHouse's"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [supports? (dynamic-redefs/original-fn #'driver.u/supports?)]
          (mt/with-dynamic-fn-redefs [driver.u/supports? (fn [driver feature database]
                                                           (and (not= :jdbc/set-query-timeout feature)
                                                                (supports? driver feature database)))
                                      data-testing.runner/run-adhoc-test! (fn [& _] (throw (AssertionError. "a run")))]
            (is (=? {:status :not_measured
                     :reason {:code "mutants-failed" :message #".* cannot be sure to stop a query .*"}}
                    (named-people-health!)))))))))

(deftest no-statement-starts-after-a-cancel-test
  (testing (str "once a run is canceled, no statement but a drop reaches the connection: a cancel misses one that has "
                "not begun")
    (let [canceled (doto (a/promise-chan) (a/put! ::stop))
          ;; Throws an UnsupportedOperationException for any use.
          conn     (proxy [Connection] [])
          query    {:query "SELECT 1" :params []}]
      (binding [qp.pipeline/*canceled-chan* canceled]
        (are [run] (thrown-with-msg? Exception #"stopped before this statement" run)
          (data-testing.executor/create-temp-table! :postgres conn "t" query)
          (data-testing.executor/execute! :postgres conn query)
          (data-testing.executor/table-columns :postgres conn "t")
          (data-testing.executor/run-query :postgres conn ["SELECT 1" []] 1))))))

(deftest ^:parallel mutant-time-limit-follows-the-control-run-test
  (testing "a mutant's run gets ten times the longest control run, at least 5 and at most 30 seconds"
    (are [durations seconds] (= seconds (#'data-testing.health/mutant-limit-seconds
                                         (for [ms durations] [(test-named "a") {:status :passed :duration-ms ms}])))
      [40.5]         5
      [100 1210 300] 13
      [9000]         30)))

(deftest enumerated-counts-edits-over-the-cap-test
  (testing "`:enumerated` counts every edit of the SQL, also those over the cap"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [mutants (dynamic-redefs/original-fn #'sql-tools/mutants)]
          (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [driver sql _n] (mutants driver sql 3))]
            (is (=? {:enumerated 7 :mutants 3}
                    (named-people-health!)))))))))

(deftest measured-sql-keeps-string-literal-test
  (testing "health measures SQL with the strings that the caller wrote, which the parser would change"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (doseq [[expression written changed]
                [["E'x\\\\y'" "x\\y" "xy"]
                 ["to_char(DATE '2026-03-04', '\"Added\" YYYY')" "Added 2026" "ADDeD 2026"]]]
          (testing expression
            ;; With the string changed, the transform would keep the other person.
            (is (=? {:status :measured :mutants pos?}
                    (subject-health! (str "SELECT id, name FROM " (data-testing.test-util/qualified :people)
                                          " WHERE id > 0 AND name <> " expression)
                                     [{"id" 1 "name" written} {"id" 2 "name" changed}]
                                     [{:type    :equals
                                       :name    "the other person"
                                       :format  :rows
                                       :columns (data-testing.test-util/id+name)
                                       :rows    [{"id" 2 "name" changed}]}])))))))))

(deftest expectation-query-warehouse-error-is-invalid-test
  (testing "a mutant whose expectation query the warehouse cancels is invalid, not killed"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [run-query (dynamic-redefs/original-fn #'data-testing.executor/run-query)
              in-mutant (atom false)
              canceled  (atom 0)
              control   (named-people-health!)
              health    (mt/with-dynamic-fn-redefs
                          [data-testing.executor/run-query
                           (fn [driver conn [sql :as query] max-rows]
                             (cond
                               ;; The mutant's own query; the next query of its run is its expectation's.
                               (str/includes? sql "id >= 1")
                               (do (reset! in-mutant true)
                                   (run-query driver conn query max-rows))

                               (first (reset-vals! in-mutant false))
                               (do (swap! canceled inc)
                                   (data-testing.executor/execute!
                                    driver conn {:query "SET LOCAL statement_timeout = 50" :params []})
                                   (run-query driver conn ["SELECT pg_sleep(10)" []] max-rows))

                               :else
                               (run-query driver conn query max-rows)))]
                          (named-people-health!))]
          (testing "control: no test catches the mutant when its query runs"
            (is (=? {:verdict :survived} (mutant-with control "comparison-boundary"))))
          (is (= 1 @canceled))
          (is (=? {:verdict :invalid} (mutant-with health "comparison-boundary")))
          (is (=? {:killed 5 :survived 1 :invalid 1} health)))))))

(deftest renamed-output-column-is-not-a-catch-test
  (testing "a mutant that returns the same values, one of them in a column of another name, is not killed"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [[int-type text-type] (data-testing.test-util/cast-types)
              ;; Each name has one row, so its least and greatest ids are equal.
              health! (fn [aggregate]
                        (subject-health! (str "SELECT name, " aggregate " FROM "
                                              (data-testing.test-util/qualified :people) " GROUP BY name")
                                         [{"id" 1 "name" "Ann"} {"id" 2 "name" "Bob"}]
                                         [{:type    :equals
                                           :name    "one id per name"
                                           :format  :rows
                                           :columns [{:name "name" :cast_type text-type}
                                                     {:name "min" :cast_type int-type}]
                                           :rows    [{"name" "Ann" "min" 1} {"name" "Bob" "min" 2}]}]))]
          (testing "control: with an alias, the mutant keeps the column's name and survives"
            (is (=? {:verdict :survived} (mutant-with (health! "MIN(id) AS min") "aggregate-swap"))))
          (testing "without an alias"
            (let [health (health! "MIN(id)")]
              (is (=? {:verdict :killed} (mutant-with health "drop-group-key")))
              (is (not= :killed (:verdict (mutant-with health "aggregate-swap")))))))))))

(deftest failed-expectation-beside-an-errored-one-on-a-warehouse-test
  (testing "on a warehouse, an expectation that errors does not stop the others, in either order"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [divides {:type :empty
                       :name "divides by the row count"
                       :sql  (str "SELECT 1 FROM "
                                  (data-testing.test-util/qualified (:schema (data-testing.test-util/table-ref :people))
                                                                    "health_people")
                                  " HAVING 1 / COUNT(*) < 0")}
              ;; Of its 3 mutants, `drop-where` still gives Bob's row, and the other two give no row.
              health! (fn [expectations]
                        (subject-health! (str "SELECT id, name FROM " (data-testing.test-util/qualified :people)
                                              " WHERE id = 2")
                                         [{"id" 2 "name" "Bob"}]
                                         expectations))]
          (testing "control: alone, the expectation that errors catches nothing"
            (is (=? {:mutants 3 :killed 0 :survived 1 :invalid 2} (health! [divides]))))
          (doseq [expectations [[(only-bob)] [(only-bob) divides] [divides (only-bob)]]]
            (testing (mapv :name expectations)
              (let [health (health! expectations)]
                (is (=? {:mutants 3 :killed 2 :survived 1 :invalid 0 :catch_rate (double 2/3)} health))
                (is (= [["only Bob"] ["only Bob"]]
                       (into [] (comp (mapcat :caught_by) (map :expectations)) (:results health))))))))))))

(deftest failed-expectation-beside-an-errored-one-is-a-catch-test
  (testing "a run in which one expectation fails and another errors caught the mutant: it is failed, naming the failed one"
    (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                (fn [& _]
                                  {:status       :failed
                                   :expectations [{:name "only Bob" :status :failed}
                                                  {:name "share named" :status :error :error {:message "division by zero"}}
                                                  {:name "no nulls" :status :passed}]})]
      (is (= {:status :failed :expectations ["only Bob"]}
             (dissoc (#'data-testing.health/outcome! {} {} (atom {}) 30) :duration-ms))))))

(deftest refused-control-run-reason-test
  (testing "the reason of a control run that is not green says whether a test failed or ended in an error"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (testing "a test fails on the SQL as rendered"
          (let [mutants (dynamic-redefs/original-fn #'sql-tools/mutants)]
            (mt/with-dynamic-fn-redefs [sql-tools/mutants (fn [driver sql n]
                                                            (update (mutants driver sql n) :original
                                                                    str/replace " AND name IS NOT NULL" ""))]
              (is (=? {:status :not_measured
                       :reason {:code    "control-not-green"
                                :message (str "No bugs were planted. The tests passed on the transform's SQL. Metabase "
                                              "then ran them on the same SQL as its parser rewrites it, and at least "
                                              "one test failed. Either the rewritten SQL behaves differently, or a "
                                              "test's result varies between runs, as it does with random().")}}
                      (named-people-health!))))))
        (testing "the run is refused"
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test!
                                      (fn [& _]
                                        (throw (data-testing.errors/ex ::data-testing.errors/shared-write-login
                                                                       "Data tests require a writable connection."
                                                                       {})))]
            (is (=? {:status :not_measured
                     :reason {:code    "control-not-green"
                              :message #".* at least one test ended in an error: Data tests require a writable .*"}}
                    (named-people-health!)))))
        (testing "the run throws an exception without a message"
          (mt/with-dynamic-fn-redefs [data-testing.runner/run-adhoc-test! (fn [& _] (throw (NullPointerException.)))]
            (is (=? {:status :not_measured
                     :reason {:code    "control-not-green"
                              :message #".* at least one test ended in an error: java.lang.NullPointerException"}}
                    (named-people-health!)))))))))

(defn- post-health
  "The response of the ad hoc run endpoint, with test health, to an archive of `entities`, a map from a path to an
  entity."
  [entities]
  (mt/with-additional-premium-features #{:data-test-quality}
    (mt/user-http-request :crowberto :post 200 "ee/data-test-run/adhoc"
                          {:request-options {:headers {"content-type" "multipart/form-data"}}}
                          [[:file (u.compress/tgz-bytes
                                   (into {}
                                         (map (fn [[path entity]]
                                                [(str "export/" path)
                                                 (.getBytes ^String (yaml/generate-string entity) "UTF-8")]))
                                         entities))]
                           [:health "true"]])))

(defn- transform-file
  "A Transform of [[named-people-sql]] as an export writes it, with the entity id `eid`, of the Database `db-name`."
  [eid db-name]
  {:name        eid
   :entity_id   eid
   :creator_id  "someone@example.com"
   :source      {:type  "query"
                 :query {:lib/type "mbql/query"
                         :database db-name
                         :stages   [{:lib/type "mbql.stage/native" :native (named-people-sql)}]}}
   :target      {:type     "table"
                 :database db-name
                 :schema   (:schema (data-testing.test-util/table-ref :people))
                 :name     "health_people"}
   :tags        []
   :indexes     []
   :serdes/meta [{:model "Transform"}]})

(defn- test-file
  "A TransformTest as an export writes it, with the entity id `eid`, of the transform `subject-eid`: of Bob, the output
  is the row `expected`."
  [eid subject-eid expected]
  {:name         eid
   :entity_id    eid
   :creator_id   "someone@example.com"
   :transform_id subject-eid
   :inputs       [{:table   (data-testing.test-util/table-ref :people)
                   :format  "rows"
                   :columns (data-testing.test-util/id+name)
                   :rows    [{"id" 2 "name" "Bob"}]}]
   :expectations [{:type    "equals"
                   :name    "the output"
                   :format  "rows"
                   :columns (data-testing.test-util/id+name)
                   :rows    [expected]}]
   :serdes/meta  [{:model "TransformTest"}]})

(deftest unimportable-transform-gets-a-reason-test
  (testing "an archive transform that does not import gets a health entry with the reason it has no catch rate"
    (mt/test-driver :postgres
      (data-testing.test-util/with-transforms-enabled #{:transforms-basic :transforms-testing}
        (let [db-name  (:name (mt/db))
              bob      {"id" 2 "name" "Bob"}
              response (post-health
                        {"collections/transforms/a.yaml"   (transform-file "healthImports00000001" db-name)
                         "collections/transforms/a/t.yaml" (test-file "healthTestPasses00001" "healthImports00000001"
                                                                      bob)
                         "collections/transforms/b.yaml"   (transform-file "healthTestFails000001" db-name)
                         "collections/transforms/b/t.yaml" (test-file "healthTestFails000002" "healthTestFails000001"
                                                                      {"id" 2 "name" "Ann"})
                         "collections/transforms/c.yaml"   (transform-file "healthNoImport0000001" "no such database")
                         "collections/transforms/c/t.yaml" (test-file "healthTestErrors00001" "healthNoImport0000001"
                                                                      bob)})
              entry    (fn [eid] (some #(when (= eid (get-in % [:subject :entity_id])) %) (:health response)))]
          (is (= ["passed" "failed" "error"] (map :status (:results response))))
          (is (=? {:error {:message #"(?s).*\"no such database\".*"}} (last (:results response))))
          (testing "control: a transform that imports gets an entry, with a reason when its test fails"
            (is (=? {:status "measured"} (entry "healthImports00000001")))
            (is (=? {:status "not_measured" :reason {:code "baseline-not-green"}} (entry "healthTestFails000001"))))
          (is (=? {:subject {:entity_id "healthNoImport0000001"
                             :name      "healthNoImport0000001"
                             :from      "archive"
                             :file      "collections/transforms/c.yaml"}
                   :tests   ["healthTestErrors00001"]
                   :status  "not_measured"
                   :reason  {:code    "baseline-not-green"
                             :message (get-in (last (:results response)) [:error :message])}}
                  (entry "healthNoImport0000001"))))))))
