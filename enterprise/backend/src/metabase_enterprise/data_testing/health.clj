(ns metabase-enterprise.data-testing.health
  "Test health: how many one-edit bugs planted in a transform its tests catch. Each mutant is the transform with its SQL
  edited in memory, and each test of the transform runs against it as an ad hoc run does. Nothing is saved."
  (:require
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

(def ^:private max-mutants
  "The most mutants a transform's health runs."
  30)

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
  :expectations names}` with the names of the expectations that did not pass, or `{:status :invalid :message m}` when
  the run was refused or failed."
  [transform definition privilege-verdicts]
  (try
    (let [{:keys [status expectations]} (data-testing.runner/run-adhoc-test! :transform transform definition
                                                                             privilege-verdicts)]
      (if (= :passed status)
        {:status :passed}
        {:status       :failed
         :expectations (into [] (comp (remove #(= :passed (:status %))) (map :name)) expectations)}))
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      {:status :invalid :message (ex-message e)})))

(mu/defn verdict :- ::data-testing.schema/adhoc-run.mutant-verdict
  "The verdict of a mutant from the `outcomes` of its tests, each `[test outcome]`: killed when a test failed, with
  the tests that failed under `:caught_by`; invalid when none failed and a run was refused or failed; else survived."
  [outcomes :- [:sequential [:tuple ::test :map]]]
  (let [failed (filter #(= :failed (:status (second %))) outcomes)]
    (cond
      (seq failed)
      {:verdict   :killed
       :caught_by (mapv (fn [[test {:keys [expectations]}]]
                          {:test_entity_id (:entity_id test) :name (:name test) :expectations expectations})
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
                  :message (tru "The SQL of the transform could not be parsed: {0}" (ex-message e))}}
        (do
          (log/warn e "Could not make the mutants of a transform")
          {:reason {:code    "mutants-failed"
                    :message (tru "The mutants of the transform could not be made: {0}" (ex-message e))}})))))

(defn- run-all!
  "The `[test outcome]` of each of `tests` run against `transform`."
  [transform tests privilege-verdicts]
  (mapv (fn [test] [test (outcome! transform (:definition test) privilege-verdicts)]) tests))

(defn- not-measured
  "The health of a subject that gets no catch rate, for the reason `code` with `message`."
  [subject tests code message]
  {:subject subject
   :tests   (mapv :entity_id tests)
   :status  :not_measured
   :reason  {:code code :message message}})

(mu/defn catch-rate :- [:maybe number?]
  "The share of the mutants that ran and were killed or survived that were killed; nil when none were."
  [killed   :- :int
   survived :- :int]
  (when (pos? (+ killed survived))
    (double (/ killed (+ killed survived)))))

(mu/defn subject-health! :- ::data-testing.schema/adhoc-run.health
  "The health of `transform`, the subject named `subject`, and its `tests`: the verdict of each of at most
  [[max-mutants]] mutants of its SQL against all of `tests`, and the catch rate. A subject gets no catch rate when a
  query is not native SQL, when a test did not pass as written, when its mutants cannot be made (its SQL does not
  parse, or the parser fails or times out), or when a test fails on the SQL as the mutants render it before any
  edit. `privilege-verdicts` is the atom of the request's runs."
  [subject            :- ::data-testing.schema/adhoc-run.health-subject
   transform          :- ::data-testing.subject/transform
   tests              :- [:sequential ::test]
   privilege-verdicts :- (ms/InstanceOfClass clojure.lang.Atom)]
  (let [sql (native-sql transform)]
    (cond
      (nil? sql)
      (not-measured subject tests "not-native-sql"
                    (tru "Only transforms written in SQL, without variables, get a catch rate."))

      (not-every? :passed? tests)
      (not-measured subject tests "baseline-not-green"
                    (tru "Every test of the transform must pass before bugs are planted in it."))

      :else
      (let [driver  (keyword (:engine (data-testing.subject/testable-database
                                       (get-in transform [:source :query :database]))))
            mutants (mutants-or-reason driver sql)]
        (if-let [{:keys [code message]} (:reason mutants)]
          (not-measured subject tests code message)
          (let [control (run-all! (with-sql transform (:original mutants)) tests privilege-verdicts)]
            (if-not (every? #(= :passed (:status (second %))) control)
              (not-measured subject tests "control-not-green"
                            (tru "A test fails on the SQL of the transform as the mutants render it, before any edit."))
              (let [results (mapv (fn [{:keys [id operator diff] mutant-sql :sql}]
                                    (merge {:id id :operator operator :diff diff}
                                           (verdict (run-all! (with-sql transform mutant-sql) tests
                                                              privilege-verdicts))))
                                  (:mutants mutants))
                    counts  (frequencies (map :verdict results))
                    killed  (get counts :killed 0)
                    survived (get counts :survived 0)]
                {:subject    subject
                 :tests      (mapv :entity_id tests)
                 :status     :measured
                 :enumerated (:total mutants)
                 :mutants    (count results)
                 :killed     killed
                 :survived   survived
                 :invalid    (get counts :invalid 0)
                 :catch_rate (catch-rate killed survived)
                 :results    results}))))))))
