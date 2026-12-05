(ns metabase-enterprise.dependencies.task.util-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase-enterprise.dependencies.task.analysis-finding]
   [metabase-enterprise.dependencies.task.dependency :as task.dependency]
   [metabase-enterprise.dependencies.task.result-metadata :as task.result-metadata]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase.app-db.core :as mdb]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.core :as task]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.util Date)
   (java.util.concurrent CountDownLatch TimeUnit)
   (java.util.concurrent.locks ReentrantLock)
   (metabase_enterprise.dependencies.task.backfill BackfillDependencies)
   (metabase_enterprise.dependencies.task.entity_check DependencyEntityCheck)
   (metabase_enterprise.dependencies.task.result_metadata UpdateResultMetadata)
   (org.quartz Scheduler TriggerKey)))

(set! *warn-on-reflection* true)

(defn- seconds-until-next-run ^long []
  (let [fire-time (.getNextFireTime (.getTrigger ^Scheduler (task/scheduler)
                                                 (TriggerKey. "metabase.dependencies.task.result-metadata.trigger")))]
    (quot (- (.getTime ^Date fire-time) (u/now-epoch-ms)) 1000)))

(deftest schedule-run-keeps-earlier-run-test
  (testing "scheduling a later run keeps a run already pending earlier, and an earlier run replaces a later one"
    (mt/with-temp-scheduler!
      (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 3600)
      (is (< 3000 (seconds-until-next-run)))
      (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 60)
      (is (< (seconds-until-next-run) 61))
      (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 3600)
      (is (< (seconds-until-next-run) 61)))))

(deftest schedule-run-leaves-earlier-run-alone-test
  (testing "scheduling a later run while an earlier one is pending does not replace the pending trigger"
    (mt/with-temp-scheduler!
      (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 60)
      (let [scheduled (atom 0)]
        (mt/with-dynamic-fn-redefs [task/schedule-task! (fn [& _] (swap! scheduled inc))]
          (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 60)
          (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 3600))
        (is (zero? @scheduled))))))

(deftest schedule-run-moves-past-due-run-test
  (testing "scheduling a run moves a run pending in the past, which Quartz may not fire for minutes, to a second from now"
    (mt/with-temp-scheduler!
      (mt/with-dynamic-fn-redefs [task.util/next-fire-time (constantly (Date. (- (.getTime (Date.)) (* 20 60 1000))))]
        (task.util/schedule-run! (task/scheduler) @#'task.result-metadata/job 3600))
      (is (<= 0 (seconds-until-next-run) 1)))))

(defn- test-job
  "A job with `job-key` and `batch-size` whose batch is `run-batch!`."
  [job-key batch-size run-batch!]
  (assoc @#'task.result-metadata/job
         :job-key    job-key
         :batch-size (constantly batch-size)
         :run-batch! run-batch!))

(def ^:private ^:dynamic *runner*
  "Which of a test's runners the current thread is."
  nil)

(defn- run-batch!
  "Run a batch of `job` the way a `kind` of runner does."
  [kind job]
  (case kind
    :in-place  (task.util/run-batch-in-place! job {})
    :scheduled (task.util/run-and-reschedule! nil job)))

(defn- runner-waiting?
  "Wait until a runner is queued on the lock of `job`. The timeout only keeps a broken lock from hanging the test."
  [job]
  (let [^ReentrantLock lock (#'task.util/batch-lock job)]
    (true? (u/poll {:thunk #(.hasQueuedThreads lock), :done? true?, :timeout-ms 10000, :interval-ms 5}))))

(deftest run-batch-in-place-test
  (testing "a batch run in place says whether it took anything"
    (is (= :worked (task.util/run-batch-in-place! (test-job "test.worked" 1 (constantly 1)) {})))
    (is (= :idle (task.util/run-batch-in-place! (test-job "test.idle" 1 (constantly nil)) {}))))
  (testing "a batch size that isn't positive disables the job"
    (is (= :disabled (task.util/run-batch-in-place! (test-job "test.disabled" 0 #(throw (ex-info "ran" {}))) {}))))
  (testing "a batch does not hold up a batch of another job"
    (let [inner (promise)]
      (task.util/run-batch-in-place!
       (test-job "test.outer" 1 (fn [_]
                                  (deliver inner (deref (future (task.util/run-batch-in-place!
                                                                 (test-job "test.inner" 1 (constantly nil))
                                                                 {}))
                                                        10000 :blocked))
                                  nil))
       {})
      (is (= :idle @inner)))))

(deftest batches-of-one-job-do-not-overlap-test
  (doseq [[first-kind second-kind] [[:in-place :scheduled] [:scheduled :in-place] [:in-place :in-place]]]
    (testing (str "a batch run " (name second-kind) " waits for a batch of the same job running " (name first-kind))
      (let [events     (atom [])
            entered    (promise)
            release    (promise)
            job        (test-job "test.overlap" 1 (fn [_]
                                                    (swap! events conj [*runner* :start])
                                                    (when (= :first *runner*)
                                                      (deliver entered true)
                                                      (deref release 10000 nil))
                                                    (swap! events conj [*runner* :end])
                                                    nil))
            first-run  (binding [*runner* :first] (future (run-batch! first-kind job)))
            _          (is (true? (deref entered 10000 false)))
            second-run (binding [*runner* :second] (future (run-batch! second-kind job)))]
        (is (runner-waiting? job))
        (is (= [[:first :start]] @events))
        (deliver release true)
        (is (not= ::timed-out (deref first-run 10000 ::timed-out)))
        (is (not= ::timed-out (deref second-run 10000 ::timed-out)))
        (is (= [[:first :start] [:first :end] [:second :start] [:second :end]] @events))))))

(deftest waiting-run-gets-a-turn-between-batches-test
  (testing "a runner taking batch after batch lets a waiting run in right after the batch it waited for"
    (let [events    (atom [])
          entered   (promise)
          release   (promise)
          job       (test-job "test.fair" 1 (fn [_]
                                              (when (= 1 (count (swap! events conj *runner*)))
                                                (deliver entered true)
                                                (deref release 10000 nil))
                                              nil))
          drain     (binding [*runner* :drain] (future (dotimes [_ 3] (run-batch! :in-place job))))
          _         (is (true? (deref entered 10000 false)))
          scheduled (binding [*runner* :scheduled] (future (run-batch! :scheduled job)))]
      (is (runner-waiting? job))
      (deliver release true)
      (is (not= ::timed-out (deref drain 10000 ::timed-out)))
      (is (not= ::timed-out (deref scheduled 10000 ::timed-out)))
      (is (= [:drain :scheduled :drain :drain] @events)))))

(defn- venues-query
  "A query of the venues table."
  []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(deftest ^:synchronized runners-on-different-nodes-claim-the-same-entity-test
  (testing "two runners on nodes that share the app DB but no JVM lock both read an entity without a status before
           either inserts one, and both claim it without failing"
    (mt/with-premium-features #{:dependencies}
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (venues-query)}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (let [pending-statuses   (mt/original-fn #'dependencies.db/pending-statuses)
                ids-without-status (mt/original-fn #'dependencies.db/entity-ids-without-status)
                both-read          (CountDownLatch. 2)
                arrivals           (atom 0)
                has-status?        #(t2/exists? :model/DependencyStatus :entity_type "card" :entity_id card-id)
                card?              (fn [entity-type id] (and (= :card entity-type) (= card-id id)))
                read-pending       (fn [status-model entity-type & args]
                                     (filterv #(card? entity-type (:entity_id %))
                                              (apply pending-statuses status-model entity-type args)))
                read-together      (fn [status-model entity-type & args]
                                     ;; only this test's card, so each runner reads it as missing
                                     (let [ids (filterv #(card? entity-type %)
                                                        (apply ids-without-status status-model entity-type args))]
                                       (when (and (seq ids) (pos? (.getCount both-read)))
                                         (.countDown both-read)
                                         (.await both-read 30 TimeUnit/SECONDS)
                                         ;; the second runner to get here inserts only once the first one's status
                                         ;; exists, so its insert always meets it
                                         (when (= 2 (swap! arrivals inc))
                                           (u/poll {:thunk has-status? :done? true? :timeout-ms 30000 :interval-ms 5})))
                                       ids))
                run-in-place!      #(try
                                      (task.util/run-batch-in-place! @#'task.dependency/job {})
                                      (catch Throwable e e))]
            (mt/with-dynamic-fn-redefs [;; each node has a lock of its own
                                        task.util/batch-lock                       (fn [_job] (ReentrantLock. true))
                                        dependencies.db/pending-statuses           read-pending
                                        dependencies.db/entity-ids-without-status  read-together]
              (let [runs (doall (repeatedly 2 #(future (run-in-place!))))]
                (is (= [:worked :worked] (map #(deref % 60000 ::timed-out) runs))
                    "both runners take the card without failing or hanging")
                (is (= 0 (.getCount both-read)) "both runners read the card before either inserted its status"))
              (testing "later batches compute the card until its count is clear"
                (is (= :drained (task.util/drain! [run-in-place!])))))
            (is (= [{:stale 0 :fail_count 0}]
                   (t2/select [:model/DependencyStatus :stale :fail_count] :entity_type "card" :entity_id card-id))
                "the card has one status, cleared")
            (is (= [[:table (mt/id :venues)]]
                   (t2/select-fn-vec (juxt :to_entity_type :to_entity_id) :model/Dependency
                                     :from_entity_type "card" :from_entity_id card-id)))))))))

(deftest ^:synchronized jobs-run-in-every-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (doseq [job [(BackfillDependencies.) (DependencyEntityCheck.) (UpdateResultMetadata.)]]
      (testing (.getName (class job))
        (let [scopes (atom #{})]
          (mt/with-dynamic-fn-redefs [task.util/run-and-reschedule! (fn [& _] (swap! scopes conj (mdb/worktree-id)))]
            (mdb/with-worktree-scope worktree-id
              (task.tu/execute-job! job)))
          (is (contains? @scopes mdb/default-worktree-id))
          (is (contains? @scopes worktree-id)))))))

(def ^:private ^:dynamic *bound* nil)

(deftest keep-in-parallel-order-test
  (testing (str "returns the non-nil values in input order though the calls finish in reverse, running them at once "
                "on pool threads in the caller's bindings")
    (let [threads  (atom #{})
          started  (CountDownLatch. 4)
          finished (vec (repeatedly 4 promise))]
      (is (= [[:a 0] [:a 2] [:a 3]]
             (binding [*bound* :a]
               (task.util/keep-in-parallel 4
                                           (fn [x]
                                             (swap! threads conj (Thread/currentThread))
                                             (.countDown started)
                                             (.await started 10 TimeUnit/SECONDS)
                                             (when (< x 3)
                                               (deref (finished (inc x)) 10000 nil))
                                             (deliver (finished x) true)
                                             (when-not (= 1 x)
                                               [*bound* x]))
                                           (range 4)))))
      (is (= 4 (count @threads)))
      (is (not (contains? @threads (Thread/currentThread))))))
  (testing "calls each one on the caller's thread inside a transaction"
    (let [threads (atom #{})]
      (t2/with-transaction [_]
        (is (= [0 1 2 3]
               (task.util/keep-in-parallel 4
                                           (fn [x] (swap! threads conj (Thread/currentThread)) x)
                                           (range 4)))))
      (is (= #{(Thread/currentThread)} @threads)))))

(deftest ^:parallel keep-in-parallel-stops-at-throw-test
  (testing "once a call throws, no further call starts, and the batch throws what it threw"
    (testing "on one thread"
      (let [called (atom [])
            thrown (ex-info "stop" {})]
        (is (identical? thrown
                        (try
                          (task.util/keep-in-parallel 1
                                                      (fn [x]
                                                        (swap! called conj x)
                                                        (throw thrown))
                                                      (range 20))
                          (catch Throwable e
                            e))))
        (is (= [0] @called))))
    (testing "on several threads, once the call still running has finished uninterrupted"
      (let [called   (atom #{})
            thrown   (ex-info "stop" {})
            started  (promise)
            throwing (promise)
            outcome  (atom nil)
            result   (try
                       (task.util/keep-in-parallel 2
                                                   (fn [x]
                                                     (swap! called conj x)
                                                     (case (long x)
                                                       0 (do (deref started 10000 nil)
                                                             (deliver throwing true)
                                                             (throw thrown))
                                                       1 (do (deliver started true)
                                                             (deref throwing 10000 nil)
                                                             ;; long enough for a batch that didn't wait to end first
                                                             (reset! outcome [(try
                                                                                (deref (promise) 200 :waited)
                                                                                (catch InterruptedException _
                                                                                  :interrupted))
                                                                              (Thread/interrupted)]))
                                                       x))
                                                   (range 20))
                       (catch Throwable e
                         [e @outcome]))]
        (is (= [thrown [:waited false]] result))
        (is (= #{0 1} @called))))))

(defn- threads-ended?
  "Wait until none of `threads` is alive, returning false when one still is after 10 seconds."
  [threads]
  (true? (u/poll {:thunk       #(not-any? (fn [^Thread thread] (.isAlive thread)) threads)
                  :done?       true?
                  :timeout-ms  10000
                  :interval-ms 5})))

(deftest ^:parallel keep-in-parallel-thread-limit-test
  (testing "no more than `threads` calls run at once, and no thread outlives the batch"
    (let [threads (atom #{})
          started (CountDownLatch. 2)
          checked (CountDownLatch. 2)
          third   (promise)
          early   (atom [])]
      (task.util/keep-in-parallel 2
                                  (fn [x]
                                    (swap! threads conj (Thread/currentThread))
                                    (if (< x 2)
                                      (do (.countDown started)
                                          (.await started 10 TimeUnit/SECONDS)
                                          (swap! early conj (deref third 200 false))
                                          ;; a call returning before the other has checked would free its thread for
                                          ;; a third call within the limit
                                          (.countDown checked)
                                          (.await checked 10 TimeUnit/SECONDS))
                                      (deliver third true))
                                    x)
                                  (range 20))
      (is (= [false false] @early))
      (is (= 2 (count @threads)))
      (is (true? (threads-ended? @threads)))))
  (testing "nor a batch a call threw in"
    (let [threads (atom #{})
          started (CountDownLatch. 2)]
      (is (thrown-with-msg? Exception #"stop"
                            (task.util/keep-in-parallel 2
                                                        (fn [x]
                                                          (swap! threads conj (Thread/currentThread))
                                                          (.countDown started)
                                                          (.await started 10 TimeUnit/SECONDS)
                                                          (when (zero? x)
                                                            (throw (ex-info "stop" {})))
                                                          x)
                                                        (range 6))))
      (is (= 2 (count @threads)))
      (is (true? (threads-ended? @threads))))))

(deftest ^:parallel keep-in-parallel-small-input-test
  (testing "no input gives no values, and one element is computed on the caller's thread"
    (let [f (fn [x] [x (Thread/currentThread)])]
      (is (= [] (task.util/keep-in-parallel 4 f nil)))
      (is (= [] (task.util/keep-in-parallel 4 f [])))
      (is (= [[:one (Thread/currentThread)]] (task.util/keep-in-parallel 4 f [:one]))))))

(deftest batch-threads-test
  (testing "a scheduled batch computes on one thread, and a batch run in place on dependency-job-threads threads"
    (mt/with-temp-env-var-value! [mb-dependency-job-threads                  5
                                  mb-application-db-max-connection-pool-size 40]
      (doseq [[kind expected] [[:scheduled 1] [:in-place 5]]]
        (let [opts (promise)]
          (run-batch! kind (test-job "test.threads" 1 (fn [o] (deliver opts o) nil)))
          (is (= expected (:threads (deref opts 0 {:threads :none}) 1)) (name kind)))))))

(deftest dependency-job-threads-at-least-one-test
  (testing "a dependency-job-threads setting that isn't positive means one thread"
    (doseq [threads ["0" "-1"]]
      (mt/with-temp-env-var-value! [mb-dependency-job-threads threads]
        (is (= 1 (deps.settings/dependency-job-threads)))))))

(deftest dependency-job-threads-pool-size-test
  (testing (str "dependency-job-threads is 4 unless set, limited to a quarter of the app DB pool, rounded down, and "
                "never less than 1")
    (doseq [[threads pool-size expected] [[nil 40 4] [nil 16 4] [nil 15 3] [nil 3 1]
                                          [7 40 7] [2 40 2] [7 15 3] [32 40 10] [32 1 1]]]
      (mt/with-temp-env-var-value! [mb-dependency-job-threads                  threads
                                    mb-application-db-max-connection-pool-size pool-size]
        (is (= expected (deps.settings/dependency-job-threads))
            (str (or threads "no") " threads set, a pool of " pool-size))))))
