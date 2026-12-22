(ns metabase-enterprise.data-testing.suite-run
  "[[run-suite!]]: run the members of a test suite, in order, each under its own test type's permission rule."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models.test-suite-run :as data-testing.models.test-suite-run]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.suite :as data-testing.suite]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(defn- runnable?
  "Whether `answer`, the current user's permission to run a test or what checking it threw, allows the run, rethrowing
  what the check threw."
  [answer]
  (if (instance? Throwable answer)
    (throw answer)
    (boolean answer)))

(mu/defn- run-member :- ::data-testing.schema/test-suite-run.member
  "Run `member` of a suite, given `saved-test`, the test it names, or nil, and return its outcome. A member is
  `forbidden`, with no error, when `runnable` denies the run or the run throws a 403 that is not a typed refusal;
  `runnable` is checked before the test's subject is loaded. Any other exception from checking the user's permission,
  loading the test's subject, or the run itself is the member's `:error`. `privilege-verdicts` is the suite run's
  `:privilege-verdicts` option of [[data-testing.runner/run-test!]]."
  [{:keys [test_type test_entity_id position]} :- ::data-testing.schema/test-suite.member
   saved-test                                  :- [:maybe ::data-testing.schema/saved-test]
   runnable                                    :- [:maybe [:or :boolean (ms/InstanceOfClass Throwable)]]
   privilege-verdicts                          :- (ms/InstanceOfClass clojure.lang.Atom)]
  (let [outcome {:test_type test_type :test_entity_id test_entity_id :position position}]
    (cond
      (nil? saved-test)               (assoc outcome :status :missing)
      (not (mi/can-read? saved-test)) (assoc outcome :status :forbidden)
      :else
      (let [{:keys [subject]} (data-testing.test-type/spec test_type)
            outcome           (assoc outcome :test_id (:id saved-test) :name (:name saved-test))
            run-id            (volatile! nil)
            with-run          #(cond-> % @run-id (assoc :data_test_run_id @run-id))]
        (try
          (if-not (runnable? runnable)
            (assoc outcome :status :forbidden)
            (if-let [subject (subject saved-test)]
              (let [result (data-testing.runner/run-test! test_type subject saved-test
                                                          {:on-start           #(vreset! run-id %)
                                                           :suite-member?      true
                                                           :privilege-verdicts privilege-verdicts})]
                (with-run (assoc outcome :status (:status result) :result result)))
              (assoc outcome :status :missing)))
          (catch Exception e
            (let [{:keys [error-type status-code]} (ex-data e)]
              (cond
                error-type
                (with-run (assoc outcome
                                 :status :refused
                                 :error  {:error_code (data-testing.errors/code (str (name test_type) "-test") error-type)
                                          :message    (ex-message e)}))

                (= 403 status-code)
                (with-run (assoc outcome :status :forbidden))

                :else
                (do
                  (log/warnf e "Run of %s test %s threw an unexpected error in a suite run" (name test_type) (:id saved-test))
                  (with-run (assoc outcome :status :error :error {:message (ex-message e)})))))))))))

(mu/defn- stored-member :- ::data-testing.schema/test-suite-run.stored-member
  "`outcome` as the run history keeps it."
  [outcome :- ::data-testing.schema/test-suite-run.member]
  (dissoc outcome :test_id :name :result))

(mu/defn run-suite! :- ::data-testing.schema/test-suite-run.result
  "Run the members of `suite` in order, as the current user, and record the run. A member whose test the user may not
  read or run is `forbidden`, and one whose test this instance lacks is `missing`; neither runs. Unless the cluster
  reaper timed the run out while it ran, the suite passes iff every member passes; a timed-out run stays `timeout`,
  keeps the member outcomes, and the result reports `timeout`. For the action tests, each Database's default-login
  table privileges are read once per run. Sends the `data_test_suite_run_completed` Snowplow event with the status the
  run was recorded with."
  [suite :- ::data-testing.schema/test-suite]
  (let [members      (data-testing.db/suite-members [(:id suite)])
        tests        (data-testing.suite/saved-tests-by :entity_id (mapv data-testing.suite/member-ref members))
        {run-id :id} (data-testing.run-tracking/start-suite-run! (:id suite) api/*current-user-id*)
        timer        (u/start-timer)
        final-status (volatile! nil)]
    (try
      (let [runnable (data-testing.suite/runnable-answers tests)
            verdicts (atom {})
            outcomes (mapv #(let [ref (data-testing.suite/member-ref %)]
                              (run-member % (get tests ref) (get runnable ref) verdicts))
                           members)
            stored   (mapv stored-member outcomes)
            status   (if (every? #(= :passed (:status %)) outcomes) :passed :failed)
            status   (if (pos? (data-testing.run-tracking/finish-suite-run! run-id status stored))
                       status
                       (do (data-testing.models.test-suite-run/add-members-to-ended-test-suite-run! run-id stored)
                           :timeout))]
        (vreset! final-status status)
        {:id       run-id
         :suite_id (:id suite)
         :status   status
         :members  outcomes})
      (finally
        (let [status (or @final-status
                         ;; 0 rows finished: the reaper had already timed the run out
                         (if (pos? (data-testing.run-tracking/finish-suite-run! run-id :error nil)) :error :timeout))]
          ;; telemetry must not change the run's outcome: `track-event!` can throw before its own `try`
          (try
            (analytics/track-event! :snowplow/simple_event
                                    {:event       "data_test_suite_run_completed"
                                     :target_id   (:id suite)
                                     :result      (name status)
                                     :duration_ms (long (u/since-ms timer))})
            (catch Exception e
              (log/warn e "Failed to send the data_test_suite_run_completed Snowplow event"))))))))
