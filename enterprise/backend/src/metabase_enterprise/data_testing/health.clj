(ns metabase-enterprise.data-testing.health
  "Test health: how many one-edit bugs planted in a transform its tests catch. Each mutant is the transform with its SQL
  edited in memory, and each test of the transform runs against it as an ad hoc run does. Nothing is saved."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase.lib.core :as lib]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private max-mutants
  "The most mutants a transform's health runs."
  30)

(def time-budget-ms
  "How long after a request starts its health may still start a run, chosen under the 290 s deadline of the CLI's
  request. A transform not measured by then is `not_measured` with the reason `time-budget`. A run in flight then
  finishes, and nothing limits the tests' own runs but the query timeout of each statement, so the response can still
  come after that deadline."
  240000)

(defn- out-of-time?
  "Whether `deadline`, an instant, has passed."
  [deadline]
  (t/after? (t/instant) deadline))

(defn- check-interrupted
  "Throw an InterruptedException when the current thread is interrupted, clearing the flag, so that an interrupt stops
  health between two runs even when a run did not throw on it. A client that disconnects does not interrupt the
  thread."
  []
  (when (Thread/interrupted)
    (throw (InterruptedException. "interrupted"))))

(mr/def ::test
  "One test of the subject: its entity id and name, whether it passed in the run of the request, and its definition,
  nil when it did not pass."
  [:map {:closed true}
   [:entity_id  :string]
   [:name       :string]
   [:passed?    :boolean]
   [:definition [:maybe ::data-testing.runner/definition]]])

(defn- native-sql
  "The SQL of `transform`'s query when it is a native SQL query without template tags; else nil."
  [transform]
  (let [query (get-in transform [:source :query])]
    (when (and (transforms-base.u/query-transform? transform)
               (lib/native-only-query? query)
               (empty? (lib/template-tags query)))
      (lib/raw-native-query query))))

(defn- with-sql
  "`transform` with the SQL of its native query replaced by `sql`."
  [transform sql]
  (update-in transform [:source :query] lib/with-native-query sql))

(defn- outcome!
  "What running the test with `definition` against `transform` gives: `{:status :passed}`, `{:status :failed
  :expectations names}` with the names of the expectations that failed, or else `{:status :invalid :message m}` when
  the run was refused or failed, or an expectation could not be evaluated. A failed expectation caught the mutant,
  whatever another one does. An expectation that errors tells nothing about the mutant: a warehouse error, or a mutant
  that only renames an output column the expectation reads, would otherwise count as caught."
  [transform definition privilege-verdicts]
  (try
    (let [{:keys [status expectations]} (data-testing.runner/run-adhoc-test! :transform transform definition
                                                                             privilege-verdicts)
          with-status (fn [s] (filter #(= s (:status %)) expectations))]
      (cond
        (= :passed status)          {:status :passed}
        (seq (with-status :failed)) {:status :failed :expectations (mapv :name (with-status :failed))}
        :else                       {:status  :invalid
                                     :message (get-in (first (with-status :error)) [:error :message] "")}))
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      {:status :invalid :message (or (ex-message e) (str e))})))

(mu/defn verdict :- ::data-testing.schema/adhoc-run.mutant-verdict
  "The verdict of a mutant from the `outcomes` of its tests, each `[test outcome]`: killed when a test failed, with
  the tests that failed under `:caught_by`; invalid when none failed and a run was refused or failed, or had an
  expectation that errored; else survived."
  [outcomes :- [:sequential [:tuple ::test :map]]]
  (let [failed (filter #(= :failed (:status (second %))) outcomes)]
    (cond
      (seq failed)
      {:verdict   :killed
       :caught_by (mapv (fn [[subject-test {:keys [expectations]}]]
                          {:test_entity_id (:entity_id subject-test)
                           :name           (:name subject-test)
                           :expectations   expectations})
                        failed)}

      (some #(= :invalid (:status (second %))) outcomes)
      {:verdict :invalid
       :error   {:message (some #(:message (second %)) outcomes)}}

      :else
      {:verdict :survived})))

(defn- mutants-or-reason
  "The mutants of `sql` in `driver`'s dialect, as [[sql-tools/mutants]] gives them, or `{:reason {:code :message}}`
  when they cannot be made: `unparseable` when `sql` does not parse, `mutants-failed` for any other failure, such as
  the parser's timeout. Either way the subject gets no catch rate, and the other results of the request stand."
  [driver sql]
  (try
    (sql-tools/mutants driver sql max-mutants)
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (if (sql-parsing/parse-error? e)
        {:reason {:code    "unparseable"
                  :message (tru "The SQL of the transform could not be parsed: {0}"
                                (or (sql-parsing/parse-error-message e) (ex-message e)))}}
        (do
          (log/warn e "Could not make the mutants of a transform")
          {:reason {:code    "mutants-failed"
                    :message (tru "The mutants of the transform could not be made: {0}"
                                  (or (ex-message e) (str e)))}})))))

(defn- run-all!
  "The `[test outcome]` of each of `tests` run against `transform`, or `::out-of-time` when `deadline` passes before a
  test starts. An interrupt stops the runs."
  [transform tests privilege-verdicts deadline]
  (reduce (fn [outcomes subject-test]
            (check-interrupted)
            (if (out-of-time? deadline)
              (reduced ::out-of-time)
              (conj outcomes [subject-test (outcome! transform (:definition subject-test) privilege-verdicts)])))
          []
          tests))

(defn- not-measured
  "The health of a subject that gets no catch rate, for the reason `code` with `message`."
  [subject tests code message]
  {:subject subject
   :tests   (mapv :entity_id tests)
   :status  :not_measured
   :reason  {:code code :message message}})

(defn- out-of-time
  "The health of a subject that the request's time budget ran out on before it was measured."
  [subject tests]
  (not-measured subject tests "time-budget"
                (tru "The request''s time for health, {0} seconds, ran out before this transform was measured."
                     (quot time-budget-ms 1000))))

(mu/defn unimported :- ::data-testing.schema/adhoc-run.health
  "The health of the archive transform named `subject`, which the run could not import, and its `tests`, each with its
  `:entity_id`: no catch rate, with the run's own error `message` as the reason. The code is `baseline-not-green`, as
  its tests did not run."
  [subject :- ::data-testing.schema/adhoc-run.health-subject
   tests   :- [:sequential [:map [:entity_id :string]]]
   message :- :string]
  (not-measured subject tests "baseline-not-green" message))

(mu/defn catch-rate :- [:maybe number?]
  "The share of the mutants that ran and were killed or survived that were killed; nil when none were."
  [killed   :- :int
   survived :- :int]
  (when (pos? (+ killed survived))
    (double (/ killed (+ killed survived)))))

(defn- control-failure!
  "Run `tests` against `transform` with the SQL of `mutants` as the mutants render it, before any edit: the health of
  the subject when they do not all pass, or time ran out, else nil. Without mutants there is no such run."
  [subject transform tests {:keys [original mutants]} privilege-verdicts deadline]
  (let [control (if (empty? mutants)
                  []
                  (run-all! (with-sql transform original) tests privilege-verdicts deadline))]
    (cond
      (= ::out-of-time control)
      (out-of-time subject tests)

      (not-every? #(= :passed (:status (second %))) control)
      (not-measured subject tests "control-not-green"
                    (if (some #(= :failed (:status (second %))) control)
                      (tru (str "No bugs were planted. The tests passed on the transform''s SQL. Metabase then ran "
                                "them on the same SQL as its parser rewrites it, and at least one test failed. Either "
                                "the rewritten SQL behaves differently, or a test''s result varies between runs, as it "
                                "does with random()."))
                      (tru (str "No bugs were planted. The tests passed on the transform''s SQL. Metabase then ran "
                                "them on the same SQL as its parser rewrites it, and at least one test ended in an "
                                "error: {0}")
                           (some #(:message (second %)) control)))))))

(defn- measured
  "The health of a subject whose SQL has `total` one-edit mutations, from the `results` of the mutants that ran."
  [subject tests total results]
  (let [counts   (frequencies (map :verdict results))
        killed   (get counts :killed 0)
        survived (get counts :survived 0)]
    {:subject    subject
     :tests      (mapv :entity_id tests)
     :status     :measured
     :enumerated total
     :mutants    (count results)
     :killed     killed
     :survived   survived
     :invalid    (get counts :invalid 0)
     :catch_rate (catch-rate killed survived)
     :results    results}))

(defn- run-mutants!
  "Run `tests` against `transform` with the SQL of each of `mutants` in turn: the health of the subject."
  [subject transform tests {:keys [total mutants]} privilege-verdicts deadline]
  (loop [[{:keys [id operator diff sql]} & more :as left] mutants
         results                                          []]
    (if (empty? left)
      (measured subject tests total results)
      (let [outcomes (run-all! (with-sql transform sql) tests privilege-verdicts deadline)]
        (if (= ::out-of-time outcomes)
          (out-of-time subject tests)
          (recur more (conj results (merge {:id id :operator operator :diff diff} (verdict outcomes)))))))))

(mu/defn measure! :- ::data-testing.schema/adhoc-run.health
  "The health of `transform`, the subject named `subject`, and its `tests`: the verdict of each of at most
  [[max-mutants]] mutants of its SQL against all of `tests`, and the catch rate. A subject gets no catch rate when a
  query is not native SQL, when a test did not pass as written, when its mutants cannot be made (its SQL does not
  parse, or the parser fails or times out), or when, before any edit, a test fails on the SQL as the mutants render
  it or cannot run on it. A subject without mutants is measured without a control run.
  `privilege-verdicts` is the atom of the request's runs. No run starts after `deadline`, and a run in flight when it
  passes finishes: a subject not measured by then gets no catch rate either. An interrupt stops the runs."
  [subject            :- ::data-testing.schema/adhoc-run.health-subject
   transform          :- ::data-testing.subject/transform
   tests              :- [:sequential ::test]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)
   deadline           :- (ms/InstanceOfClass java.time.Instant)]
  (let [sql (native-sql transform)]
    (cond
      (nil? sql)
      (not-measured subject tests "not-native-sql"
                    (tru "Only transforms written in SQL, without variables, get a catch rate."))

      (not-every? :passed? tests)
      (not-measured subject tests "baseline-not-green"
                    (tru "Every test of the transform must pass before bugs are planted in it."))

      (out-of-time? deadline)
      (out-of-time subject tests)

      :else
      (let [driver  (keyword (:engine (data-testing.subject/testable-database
                                       (lib/database-id (get-in transform [:source :query])))))
            mutants (mutants-or-reason driver sql)]
        (if-let [{:keys [code message]} (:reason mutants)]
          (not-measured subject tests code message)
          (or (control-failure! subject transform tests mutants privilege-verdicts deadline)
              (run-mutants! subject transform tests mutants privilege-verdicts deadline)))))))
