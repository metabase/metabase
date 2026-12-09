(ns metabase.mq.quartz-affinity-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.quartz :as mdb.quartz]
   [metabase.classloader.core :as classloader]
   [metabase.mq.listener :as listener]
   [metabase.mq.quartz-affinity :as affinity]
   [metabase.mq.queue.concurrency :as q.concurrency]
   [metabase.mq.queue.quartz :as q.quartz]
   [metabase.mq.queue.registry :as q.registry]
   [metabase.task.secure-delegate.core :as secure-delegate]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.deserialization-allowlist :as dal]
   [toucan2.core :as t2])
  (:import
   (java.io ByteArrayInputStream ByteArrayOutputStream ObjectOutputStream)
   (java.lang.reflect InvocationTargetException Method)
   (java.sql Blob ResultSet SQLException)
   (java.time Instant)
   (org.quartz JobKey TriggerKey)
   (org.quartz.impl.jdbcjobstore DriverDelegate Util)))

(set! *warn-on-reflection* true)

;; The integration test below reads/writes the QRTZ_* tables directly, so the app-db must be migrated.
(use-fixtures :once (fixtures/initialize :db))

;; The exact Quartz 2.3.2 selectTriggerToAcquire SQL (SCHED_NAME + table prefix already substituted).
(def ^:private acquire-sql
  (str "SELECT TRIGGER_NAME, TRIGGER_GROUP, NEXT_FIRE_TIME, PRIORITY FROM QRTZ_TRIGGERS"
       " WHERE SCHED_NAME = 'MetabaseScheduler' AND TRIGGER_STATE = ? AND NEXT_FIRE_TIME <= ?"
       " AND (MISFIRE_INSTR = -1 OR (MISFIRE_INSTR != -1 AND NEXT_FIRE_TIME >= ?))"
       " ORDER BY NEXT_FIRE_TIME ASC, PRIORITY DESC"))

(deftest rewrite-acquisition-sql-test
  (testing ":all disables filtering — sql unchanged"
    (is (= acquire-sql (affinity/rewrite-acquisition-sql acquire-sql :all))))
  (testing "empty capability set excludes ALL queue jobs, leaves other jobs"
    (let [out (affinity/rewrite-acquisition-sql acquire-sql #{})]
      (is (re-find #"AND \(job_group <> 'metabase\.mq\.queue'\) ORDER BY" out))
      (is (not (re-find #"job_name IN" out)))))
  (testing "a capability set gates the queue group by job_name IN (...)"
    (let [out (affinity/rewrite-acquisition-sql acquire-sql #{"alpha" "beta"})]
      (is (re-find #"AND \(job_group <> 'metabase\.mq\.queue' OR job_name IN \(" out))
      (is (re-find #"'alpha'" out))
      (is (re-find #"'beta'" out))
      (is (str/ends-with? out "ORDER BY NEXT_FIRE_TIME ASC, PRIORITY DESC"))))
  (testing "single-quotes in a queue name are escaped (no SQL injection / breakage)"
    (is (re-find #"'o''brien'" (affinity/rewrite-acquisition-sql acquire-sql #{"o'brien"})))))

(deftest queue-job-group-matches-quartz-backend-test
  (testing "the group we gate on is exactly the group the Quartz backend puts queue jobs in"
    (is (= @#'q.quartz/job-group affinity/queue-job-group))))

(deftest ensure-delegate-loadable!-produces-a-driver-delegate-subclass-test
  (testing "each app-db's affinity delegate loads (AOT in uberjar / runtime-compiled in dev), extends the right base, and overrides selectTriggerToAcquire"
    (doseq [[db-type base] {:h2       org.quartz.impl.jdbcjobstore.StdJDBCDelegate
                            :mysql    org.quartz.impl.jdbcjobstore.StdJDBCDelegate
                            :postgres org.quartz.impl.jdbcjobstore.PostgreSQLDelegate}]
      (let [class-name (affinity/ensure-delegate-loadable! db-type)
            k          (Class/forName class-name true (classloader/the-classloader))]
        (is (.isAssignableFrom ^Class base k)
            (str db-type " delegate extends " (.getSimpleName ^Class base)))
        (is (.isAssignableFrom org.quartz.impl.jdbcjobstore.DriverDelegate k)
            "is a DriverDelegate")
        (is (some (fn [^Method m] (and (= "selectTriggerToAcquire" (.getName m))
                                       (= 4 (count (.getParameterTypes m)))))
                  (.getDeclaredMethods k))
            "overrides the 4-arg selectTriggerToAcquire")))))

(deftest ensure-delegate-loadable!-throws-when-the-compiled-class-will-not-load-test
  (testing "a compile that leaves the class unloadable throws"
    (mt/with-dynamic-fn-redefs [affinity/class-loadable?   (constantly false)
                                affinity/compile-delegate! (fn [_ns-sym])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"QueueAffinityPostgresDelegate still cannot be loaded"
                            (affinity/ensure-delegate-loadable! :postgres))))))

(deftest install-delegate!-falls-back-when-the-compiled-class-will-not-load-test
  (testing "install-delegate! catches that throw and leaves the delegate already set in place"
    (let [property secure-delegate/driver-delegate-property
          saved    (System/getProperty property)]
      (try
        (System/setProperty property "metabase.task.secure_delegate.SecurePostgresDelegate")
        (mt/with-dynamic-fn-redefs [affinity/class-loadable?   (constantly false)
                                    affinity/compile-delegate! (fn [_ns-sym])]
          (is (= {:installed "metabase.task.secure_delegate.SecurePostgresDelegate"
                  :property  "metabase.task.secure_delegate.SecurePostgresDelegate"}
                 {:installed (affinity/install-delegate! :postgres)
                  :property  (System/getProperty property)})))
        (finally
          (if saved
            (System/setProperty property saved)
            (System/clearProperty property)))))))

;;; Integration: run the real `selectTriggerToAcquire` re-implementation against the app DB (whatever
;;; type CI uses), proving the affinity predicate actually filters rows — and never touches non-queue
;;; jobs. Rows are isolated under a random sched_name so concurrent tests / the real scheduler are
;;; unaffected. Each row's trigger_name == its job_name, so the acquired TriggerKey names read back as
;;; the job names we assert on.

(def ^:private mq-group affinity/queue-job-group)

(defn- epoch-ms ^long [] (.toEpochMilli (Instant/now)))

(defn- seed! [sched rows]
  (let [now (epoch-ms)]
    (doseq [[jn jg] rows]
      (t2/query {:insert-into (mdb/quartz-table :QRTZ_JOB_DETAILS)
                 :values      [{:sched_name sched :job_name jn :job_group jg :job_class_name "x.Job"
                                :is_durable true :is_nonconcurrent false :is_update_data false :requests_recovery false}]})
      (t2/query {:insert-into (mdb/quartz-table :QRTZ_TRIGGERS)
                 :values      [{:sched_name sched :trigger_name jn :trigger_group jg :job_name jn :job_group jg
                                :next_fire_time (- now 60000) :priority 5 :trigger_state "WAITING" :trigger_type "SIMPLE"
                                :start_time (- now 120000) :misfire_instr -1}]}))))

(defn- cleanup! [sched]
  (t2/query {:delete-from (mdb/quartz-table :QRTZ_TRIGGERS) :where [:= :sched_name sched]})
  (t2/query {:delete-from (mdb/quartz-table :QRTZ_JOB_DETAILS) :where [:= :sched_name sched]}))

;; Stand in for the delegate's protected `rtp`: substitute {0}=table prefix, {1}=sched-name literal for
;; this test's isolated sched, using Quartz's own (MessageFormat-based) helper — so the query is exactly
;; what a real delegate would run, scoped to our rows.
(defn- test-rtp [sched]
  (fn [sql] (Util/rtp sql "QRTZ_" (str "'" sched "'"))))

(defn- acquire! [sched capability]
  (let [the-atom @#'affinity/capability-fn*   ; deref the var -> the atom
        prev     @the-atom                     ; deref the atom -> the current fn
        now      (epoch-ms)]
    (affinity/set-capability-fn! (constantly capability))
    (try
      (t2/with-connection [conn]
        (->> (affinity/select-trigger-to-acquire conn (+ now 3600000) (- now 3600000) 100 (test-rtp sched))
             (map (fn [^TriggerKey k] (.getName k)))
             set))
      (finally (reset! the-atom prev)))))

(deftest select-trigger-to-acquire-filters-by-capability-against-appdb-test
  (testing "select-trigger-to-acquire filters the acquisition query by capability, on the real app DB"
    (let [sched (str "AFFINITY_TEST_" (random-uuid))]
      (cleanup! sched)
      (seed! sched [["aff-queue-a" mq-group] ["aff-queue-b" mq-group] ["aff-sync" "DEFAULT"]])
      (try
        (is (= #{"aff-queue-a" "aff-queue-b" "aff-sync"} (acquire! sched :all))
            ":all acquires everything")
        (is (= #{"aff-queue-a" "aff-sync"} (acquire! sched #{"aff-queue-a"}))
            "capable of only queue-a acquires it + the non-queue job, not queue-b")
        (is (= #{"aff-sync"} (acquire! sched #{}))
            "no queue listeners → acquires no queue jobs, but the non-queue job still runs")
        (is (= #{"aff-sync"} (acquire! sched #{"nonexistent"}))
            "capable of an unrelated queue → only the non-queue job")
        (finally (cleanup! sched))))))

;;; The test above pins the filter against a hand-supplied capability set. This one wires up the *real*
;;; capability fn (`q.quartz/capable-queue-names`) and proves the thing the concurrency cap actually
;;; depends on: a node at its `:max-concurrent-batches` stops acquiring that queue's triggers from the
;;; shared store — the same way it stops acquiring a queue it has no listener for.

(defn- acquire-with-real-capability-fn! [sched]
  (let [the-atom @#'affinity/capability-fn*
        prev     @the-atom
        now      (epoch-ms)]
    (affinity/set-capability-fn! q.quartz/capable-queue-names)
    (try
      (t2/with-connection [conn]
        (->> (affinity/select-trigger-to-acquire conn (+ now 3600000) (- now 3600000) 100 (test-rtp sched))
             (map (fn [^TriggerKey k] (.getName k)))
             set))
      (finally (reset! the-atom prev)))))

(deftest at-capacity-queue-is-not-acquired-against-appdb-test
  (testing "a node at a queue's :max-concurrent-batches stops acquiring its triggers, so they stay
            WAITING in the shared store for a node with a free slot"
    (let [sched    (str "AFFINITY_CAP_TEST_" (random-uuid))
          capped   (keyword "queue" (str "affcap-capped-" (random-uuid)))
          uncapped (keyword "queue" (str "affcap-uncapped-" (random-uuid)))]
      (q.registry/register-queue! capped {:transactional :try :max-concurrent-batches 1})
      (q.registry/register-queue! uncapped {:transactional :try})
      (listener/batch-listen! capped (fn [_] nil))
      (listener/batch-listen! uncapped (fn [_] nil))
      (cleanup! sched)
      (seed! sched [[(name capped) mq-group] [(name uncapped) mq-group] ["affcap-sync" "DEFAULT"]])
      (try
        (testing "with a free slot, the capped queue's trigger is acquirable"
          (is (= #{(name capped) (name uncapped) "affcap-sync"}
                 (acquire-with-real-capability-fn! sched))))
        (q.concurrency/with-slot capped
          (testing "at capacity, its trigger is not selected by the acquire query at all"
            (is (= #{(name uncapped) "affcap-sync"}
                   (acquire-with-real-capability-fn! sched))
                "the node at its cap leaves the capped queue's work in the store — and an uncapped
                 queue and non-queue jobs (sync, pulses) are untouched, so a saturated queue can't
                 starve them")))
        (testing "once the slot is released, its trigger is acquirable again"
          (is (= #{(name capped) (name uncapped) "affcap-sync"}
                 (acquire-with-real-capability-fn! sched))))
        (finally
          (cleanup! sched)
          (listener/unlisten! capped)
          (listener/unlisten! uncapped)
          (swap! q.registry/*queues* dissoc capped)
          (swap! q.registry/*queues* dissoc uncapped))))))

;;; The delegate Quartz ends up with, once every registered setter has run, must read job data through the
;;; allow-list. These tests read a blob through whichever class the property names at that point.

(defn- do-with-saved-delegate-property!
  "Call `thunk`, then put the delegate property back as it was. Each test sets the property itself."
  [thunk]
  (mt/with-temp-system-property! [secure-delegate/driver-delegate-property "unset"]
    (thunk)))

(defn- serialize-bytes ^bytes [obj]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [oos (ObjectOutputStream. baos)]
      (.writeObject oos obj))
    (.toByteArray baos)))

(defn- blob-result-set
  "A `ResultSet` holding `bs` in the shape each delegate reads: `getBlob` for H2 and MySQL, `getBytes` for Postgres."
  ^ResultSet [^bytes bs]
  (reify ResultSet
    (^Blob getBlob [_ ^String _col]
      (reify Blob
        (length [_] (alength bs))
        (getBinaryStream [_] (ByteArrayInputStream. bs))
        (getBytes [_ pos len] (java.util.Arrays/copyOfRange bs (int (dec pos)) (int (+ (dec pos) len))))))
    (^bytes getBytes [_ ^String _col] bs)))

(defn- installed-delegate-reads!
  "Run `set-jdbc-backend-properties!` for `db-type`, then read a blob holding `obj` through the delegate it leaves.
  Returns the class name and `:read`, or `:refused` when the allow-list refuses a class in it."
  [db-type obj]
  (mdb.quartz/set-jdbc-backend-properties! db-type)
  (let [class-name (System/getProperty secure-delegate/driver-delegate-property)
        klass      (Class/forName class-name true (classloader/the-classloader))
        delegate   (.newInstance (.getDeclaredConstructor klass (into-array Class [])) (object-array 0))
        ;; Metabase's overrides are public; Quartz's own method is protected, so a delegate that kept it throws here.
        method     (.getMethod klass "getObjectFromBlob" (into-array Class [ResultSet String]))]
    {:class  class-name
     :result (try
               (.invoke method delegate (object-array [(blob-result-set (serialize-bytes obj)) "data"]))
               :read
               (catch InvocationTargetException e
                 (let [cause (ex-cause e)]
                   ;; only the allow-list's own refusal counts, not a JVM-wide filter's
                   (if (dal/refusal? cause) :refused (throw cause)))))}))

(defn- unlisted-object [] (com.mchange.v2.c3p0.PoolBackedDataSource.))

(deftest installed-delegate-reads-job-data-through-the-allow-list-test
  (testing "with the affinity setter registered, Quartz gets the affinity delegate, and it refuses an unlisted class"
    (do-with-saved-delegate-property!
     (fn []
       (is (= {:h2       {:class "metabase.mq.QueueAffinityStdDelegate",      :result :refused}
               :postgres {:class "metabase.mq.QueueAffinityPostgresDelegate", :result :refused}}
              {:h2       (installed-delegate-reads! :h2 (unlisted-object))
               :postgres (installed-delegate-reads! :postgres (unlisted-object))}))))))

(defn- delegate-checks-delete-guard? []
  (let [class-name (System/getProperty secure-delegate/driver-delegate-property)
        klass      (Class/forName class-name true (classloader/the-classloader))
        delegate   ^DriverDelegate (.newInstance (.getDeclaredConstructor klass (into-array Class [])) (object-array 0))]
    (try
      (secure-delegate/with-delete-guard (constantly false)
        #(.selectTriggerKeysForJob delegate nil (JobKey. "job")))
      false
      (catch SQLException _ true))))

(deftest installed-delegates-support-guarded-deletion-test
  (do-with-saved-delegate-property!
   (fn []
     (doseq [db-type [:h2 :postgres]]
       (secure-delegate/install! db-type)
       (is (true? (secure-delegate/guarded-deletion-supported?)))
       (is (true? (delegate-checks-delete-guard?)))
       (affinity/install-delegate! db-type)
       (is (true? (secure-delegate/guarded-deletion-supported?)))
       (is (true? (delegate-checks-delete-guard?))))
     (System/setProperty secure-delegate/driver-delegate-property "org.quartz.impl.jdbcjobstore.StdJDBCDelegate")
     (is (false? (boolean (secure-delegate/guarded-deletion-supported?)))))))

(deftest installed-delegate-still-reads-allowed-job-data-test
  (do-with-saved-delegate-property!
   (fn []
     (is (= {:class "metabase.mq.QueueAffinityStdDelegate", :result :read}
            (installed-delegate-reads! :h2 {:queue "q", :attempt 1}))))))

(deftest installed-delegate-when-the-affinity-class-will-not-load-test
  (testing "when the affinity delegate can't load, Quartz keeps the secure delegate, not Quartz's own"
    (do-with-saved-delegate-property!
     (fn []
       (mt/with-dynamic-fn-redefs [affinity/class-loadable?   (constantly false)
                                   affinity/compile-delegate! (fn [_ns-sym])]
         (is (= {:h2       {:class "metabase.task.secure_delegate.SecureStdDelegate",      :result :refused}
                 :postgres {:class "metabase.task.secure_delegate.SecurePostgresDelegate", :result :refused}}
                {:h2       (installed-delegate-reads! :h2 (unlisted-object))
                 :postgres (installed-delegate-reads! :postgres (unlisted-object))})))))))

(deftest installed-delegate-replaces-a-setter-that-drops-the-allow-list-test
  (testing "a registered setter that installs Quartz's own delegate is overridden by the secure delegate"
    (let [setters @#'mdb.quartz/jdbc-property-setters
          saved   @setters]
      (do-with-saved-delegate-property!
       (fn []
         (try
           (swap! setters conj (fn [_db-type]
                                 (System/setProperty secure-delegate/driver-delegate-property
                                                     "org.quartz.impl.jdbcjobstore.StdJDBCDelegate")))
           (is (= {:class "metabase.task.secure_delegate.SecureStdDelegate", :result :refused}
                  (installed-delegate-reads! :h2 (unlisted-object))))
           (finally
             (reset! setters saved))))))))

(deftest installed-delegate-replaces-a-delegate-that-cannot-link-test
  (let [setters      @#'mdb.quartz/jdbc-property-setters
        saved        @setters
        broken-class "metabase.test.BrokenDelegate"
        find-class   (mt/original-fn #'secure-delegate/find-class)]
    (do-with-saved-delegate-property!
     (fn []
       (try
         (mdb.quartz/register-jdbc-property-setter!
          (fn [_db-type]
            (System/setProperty secure-delegate/driver-delegate-property broken-class)))
         (mt/with-dynamic-fn-redefs [secure-delegate/find-class
                                     (fn [class-name]
                                       (if (= class-name broken-class)
                                         (throw (NoClassDefFoundError. "metabase/test/MissingSuperclass"))
                                         (find-class class-name)))]
           (is (= {:class "metabase.task.secure_delegate.SecureStdDelegate", :result :refused}
                  (installed-delegate-reads! :h2 (unlisted-object)))))
         (finally
           (reset! setters saved)))))))

(deftest installed-delegate-replaces-a-setter-that-drops-the-allow-list-with-error-logging-off-test
  (testing "the secure delegate goes back in even when the log call that reports it is not evaluated"
    (let [setters @#'mdb.quartz/jdbc-property-setters
          saved   @setters]
      (do-with-saved-delegate-property!
       (fn []
         (try
           (swap! setters conj (fn [_db-type]
                                 (System/setProperty secure-delegate/driver-delegate-property
                                                     "org.quartz.impl.jdbcjobstore.StdJDBCDelegate")))
           (mt/with-log-level [metabase.app-db.quartz :fatal]
             (is (= {:class "metabase.task.secure_delegate.SecureStdDelegate", :result :refused}
                    (installed-delegate-reads! :h2 (unlisted-object)))))
           (finally
             (reset! setters saved))))))))
