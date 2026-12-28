(ns metabase.global-system.system-test
  (:require
   [clojure.pprint :as pprint]
   [clojure.test :refer :all]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.test :as mt])
  (:import
   (clojure.lang IDeref)
   (java.util.concurrent LinkedBlockingQueue)))

(set! *warn-on-reflection* true)

(def ^:private db-handle (system/mutable-component-handle ::db))
(def ^:private scheduler-handle (system/mutable-component-handle ::scheduler))
(def ^:private other-handle (system/mutable-component-handle ::other))

(defn- scheduler
  "A worker thread that runs thunks handed to it and returns their results.
   Running on a second thread is the only way to tell a root value from a thread-local one, since a thread-local
   binding is invisible from anywhere else."
  []
  (let [requests (LinkedBlockingQueue.)
        fut      (future
                   (loop []
                     (let [request (.take requests)]
                       (if (= request ::stop)
                         ::finished
                         (let [[thunk reply] request]
                           (deliver reply (thunk))
                           (recur))))))]
    {:run!  (fn [thunk]
              (let [reply (promise)]
                (.put requests [thunk reply])
                (deref reply 1000 ::timed-out)))
     :stop! (fn []
              (.put requests ::stop)
              (deref fut 1000 ::timed-out))}))

(defn- scheduler-runs
  [thunk]
  ((:run! @scheduler-handle) thunk))

(defn- scheduler-sees
  []
  (scheduler-runs (fn [] @db-handle)))

(defn- do-with-scheduler
  "Install a running scheduler as the `::scheduler` component for the duration of `thunk`, stopping it after."
  [thunk]
  (let [sched (scheduler)]
    (mc/alter-root scheduler-handle sched)
    (try (thunk)
         (finally ((:stop! sched))))))

(defn- global-setup!
  []
  (mc/alter-root db-handle :uninit-global-db)
  (mc/reset! db-handle :ready-global-db))

;;; ------------------------------------------------- Storage -------------------------------------------------

(deftest ^:synchronized dynamic-binding-test
  (do-with-scheduler
   (fn []
     (global-setup!)
     (is (= :ready-global-db @db-handle))
     (is (= :ready-global-db (scheduler-sees)))
     (testing "a dynamic binding is seen only from its dynamic scope"
       (mc/with-bindings {db-handle :uninit-dynamic-db}
         (is (= :uninit-dynamic-db @db-handle))
         (is (= :ready-global-db (scheduler-sees)))
         (mc/reset! db-handle :ready-dynamic-db)
         (is (= :ready-dynamic-db @db-handle))
         (is (= :ready-global-db (scheduler-sees)))))
     (testing "after the binding scope ends, the global value is restored"
       (is (= :ready-global-db @db-handle))
       (is (= :ready-global-db (scheduler-sees)))))))

(deftest ^:synchronized root-binding-test
  (do-with-scheduler
   (fn []
     (global-setup!)
     (is (= :ready-global-db @db-handle))
     (is (= :ready-global-db (scheduler-sees)))
     (testing "root binding changes are seen on all threads"
       (mc/alter-root db-handle :uninit-global-db)
       (is (= :uninit-global-db @db-handle))
       (is (= :uninit-global-db (scheduler-sees))))
     (testing "atom mutations on the root atom are seen on all threads"
       (mc/reset! db-handle :closed-global-db)
       (is (= :closed-global-db @db-handle))
       (is (= :closed-global-db (scheduler-sees)))))))

;; Holding N components in one var should behave the same as holding each in its own var.
(deftest ^:synchronized components-are-independent-test
  (testing "binding one component neither freezes nor hides any other"
    (do-with-scheduler
     (fn []
       (global-setup!)
       (mc/alter-root other-handle :root-other)
       (mc/with-bindings {db-handle :bound-db}
         (testing "an unbound component still reads its root"
           (is (= :root-other @other-handle)))
         (testing "a mutation to another component made on another thread is visible in here"
           (scheduler-runs (fn [] (mc/reset! other-handle :mutated-elsewhere)))
           (is (= :mutated-elsewhere @other-handle)))
         (testing "a mutation to another component made in here is visible everywhere else"
           (mc/reset! other-handle :mutated-in-here)
           (is (= :mutated-in-here (scheduler-runs (fn [] @other-handle)))))
         (testing "another component's root replaced on another thread is visible in here"
           (scheduler-runs (fn [] (mc/alter-root other-handle :re-rooted-elsewhere)))
           (is (= :re-rooted-elsewhere @other-handle)))
         (testing "the bound component keeps its own value throughout"
           (is (= :bound-db @db-handle))))
       (testing "replacing one component's root leaves the others alone"
         (mc/alter-root other-handle 0)
         (mc/swap! other-handle inc)
         (mc/alter-root db-handle :re-rooted-db)
         (is (= 1 @other-handle))
         (is (= 1 (scheduler-runs (fn [] @other-handle)))))))))

(deftest ^:synchronized snapshot-test
  (mc/alter-root db-handle :root-db)
  (mc/alter-root other-handle :root-other)
  (testing "a snapshot carries every component's root value"
    (let [snap (system/snapshot)]
      (is (= :root-db (::db snap)))
      (is (= :root-other (::other snap)))))
  (testing "a snapshot is a value, so later mutations cannot appear in one already taken"
    (let [snap (system/snapshot)]
      (mc/reset! other-handle :mutated-other)
      (is (= :root-other (::other snap)))
      (is (= :mutated-other (::other (system/snapshot))))))
  (testing "a snapshot agrees with dereferencing each handle, bound components included"
    (mc/with-bindings {db-handle :bound-db}
      (is (= :bound-db @db-handle))
      (is (= :bound-db (::db (system/snapshot)))))))

(deftest ^:synchronized multi-component-write-test
  (do-with-scheduler
   (fn []
     (mc/alter-root db-handle :root-db)
     (mc/alter-root other-handle :root-other)
     (mc/with-bindings {db-handle    :bound-db
                        other-handle 0}
       (mc/reset! db-handle :written-db)
       (mc/swap! other-handle inc)
       (testing "every component written in the scope reads back what this thread wrote"
         (is (= :written-db @db-handle))
         (is (= 1 @other-handle)))
       (testing "and the whole system still reads consistently, with all the writes in it"
         (is (= {::db    :written-db
                 ::other 1}
                (select-keys (system/snapshot) [::db ::other]))))
       (testing "while another thread sees none of the writes"
         (is (= {::db    :root-db
                 ::other :root-other}
                (scheduler-runs (fn [] (select-keys (system/snapshot) [::db ::other])))))))
     (testing "and the roots are untouched once the scope ends"
       (is (= :root-db @db-handle))
       (is (= :root-other @other-handle))))))

(deftest ^:synchronized unknown-component-test
  (let [never-set (system/mutable-component-handle ::never-set)
        no-value  #"Component has no value"]
    (testing "reading a component that was never given a value fails loudly rather than returning nil"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo no-value @never-set)))
    (testing "the error names the component and lists the ones that are installed"
      (mc/alter-root db-handle :root-db)
      (is (=? {:component  ::never-set
               :components #(some #{::db} %)}
              (try @never-set (catch clojure.lang.ExceptionInfo e (ex-data e))))))
    (testing "writes fail too, since only alter-root installs a component"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo no-value (mc/reset! never-set 1)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo no-value (mc/swap! never-set (fnil inc 0)))))
    (testing "the failed writes leave the component uninstalled"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo no-value @never-set)))
    (testing "a binding works without a root, and writes inside it go to the binding"
      (mc/with-bindings {never-set 1}
        (is (= 2 (mc/swap! never-set inc)))
        (is (= 2 @never-set)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo no-value @never-set)))))

(deftest ^:synchronized nil-binding-test
  (testing "binding a component to nil hides a non-nil root"
    (do-with-scheduler
     (fn []
       (mc/alter-root db-handle :root-db)
       (mc/with-bindings {db-handle nil}
         (is (nil? @db-handle))
         (is (= :root-db (scheduler-sees))))
       (is (= :root-db @db-handle))))))

(deftest ^:synchronized alter-root-inside-binding-test
  (do-with-scheduler
   (fn []
     (mc/alter-root db-handle :root-db)
     (mc/with-bindings {db-handle :bound-db}
       (testing "alter-root returns the root it replaced, not the bound value"
         (is (= :root-db (mc/alter-root db-handle :new-root-db))))
       (testing "the binding still hides the new root on this thread"
         (is (= :bound-db @db-handle)))
       (testing "other threads see the new root at once"
         (is (= :new-root-db (scheduler-sees)))))
     (testing "once the binding ends, this thread sees the new root too"
       (is (= :new-root-db @db-handle))))))

(deftest ^:synchronized nested-binding-test
  (mc/alter-root db-handle :root-db)
  (mc/with-bindings {db-handle :outer-db}
    (mc/with-bindings {db-handle :inner-db}
      (mc/reset! db-handle :inner-written-db)
      (is (= :inner-written-db @db-handle)))
    (testing "the outer binding comes back, untouched by the inner write"
      (is (= :outer-db @db-handle)))
    (testing "and comes back when the inner thunk throws"
      (is (thrown? clojure.lang.ExceptionInfo
                   (mc/with-bindings {db-handle :inner-db}
                     (throw (ex-info "boom" {})))))
      (is (= :outer-db @db-handle))))
  (is (= :root-db @db-handle)))

(deftest ^:synchronized binding-several-components-test
  (mc/alter-root db-handle :root-db)
  (mc/alter-root other-handle :root-other)
  (testing "every value is evaluated before any component is bound"
    (is (= [:bound-db :root-db]
           (mc/with-bindings {db-handle    :bound-db
                              other-handle @db-handle}
             [@db-handle @other-handle]))))
  (testing "an empty map just runs the body"
    (is (= :root-db (mc/with-bindings {} @db-handle))))
  (testing "with-bindings* calls the function with the extra args, under the bindings"
    (is (= [:bound-db :root-other 1 2]
           (mc/with-bindings* {db-handle :bound-db}
             (fn [a b] [@db-handle @other-handle a b])
             1 2))))
  (is (= [:root-db :root-other] [@db-handle @other-handle])))

(deftest ^:synchronized writes-to-another-component-test
  (testing "inside a binding of one component, writes to another go where that component lives"
    (do-with-scheduler
     (fn []
       (mc/alter-root db-handle :root-db)
       (mc/alter-root other-handle 41)
       (testing "an unbound component is written at its root, so the write outlives the binding"
         (mc/with-bindings {db-handle :bound-db}
           (is (= 42 (mc/swap! other-handle inc)))
           (is (= 42 (scheduler-runs (fn [] @other-handle)))))
         (is (= 42 @other-handle)))
       (testing "a component bound further out keeps the write after an inner binding ends"
         (mc/with-bindings {other-handle 0}
           (mc/with-bindings {db-handle :bound-db}
             (mc/reset! other-handle 7))
           (is (= 7 @other-handle))
           (is (= 42 (scheduler-runs (fn [] @other-handle))))))
       (is (= 42 @other-handle))))))

(deftest ^:synchronized swap-returns-new-value-test
  (mc/alter-root other-handle {:n 1})
  (testing "at the root"
    (is (= {:n 2} (mc/swap! other-handle update :n inc)))
    (is (= {:n 2} @other-handle)))
  (testing "in a binding"
    (mc/with-bindings {other-handle {:n 10}}
      (is (= {:n 15} (mc/swap! other-handle update :n + 5)))
      (is (= {:n 15} @other-handle))))
  (is (= {:n 2} @other-handle)))

(deftest ^:synchronized binding-is-shared-with-conveyed-threads-test
  (testing "a future started inside a binding sees it, and its writes land in that binding"
    (mc/alter-root db-handle :root-db)
    (mc/with-bindings {db-handle :bound-db}
      (is (= :bound-db @(future @db-handle)))
      @(future (mc/reset! db-handle :written-by-future))
      (is (= :written-by-future @db-handle)))
    (is (= :root-db @db-handle))))

(deftest ^:synchronized without-binding-test
  (mc/alter-root db-handle :root-db)
  (mc/alter-root other-handle :root-other)
  (mc/with-bindings {db-handle    :bound-db
                     other-handle :bound-other}
    (mc/without-binding db-handle
                        (fn []
                          (testing "the component reads its root"
                            (is (= :root-db @db-handle)))
                          (testing "other components keep their bindings"
                            (is (= :bound-other @other-handle)))
                          (mc/reset! db-handle :written-root-db)))
    (testing "the binding is back afterwards, untouched by the write"
      (is (= :bound-db @db-handle))))
  (testing "the write inside went to the root"
    (is (= :written-root-db @db-handle))))

;;; ------------------------------------------------ Printing -------------------------------------------------

(deftest handle-prints-test
  (testing "a handle prints, even when its component was never installed"
    (is (= {:pr     "#<ComponentHandle :metabase.global-system.system-test/never-installed>"
            :pprint "#<ComponentHandle :metabase.global-system.system-test/never-installed>"}
           (let [handle (system/mutable-component-handle ::never-installed)]
             {:pr     (pr-str handle)
              :pprint (pprint/write handle :stream nil)})))))

;;; ---------------------------------------------- Atomic writes ----------------------------------------------

(deftest ^:synchronized swap-vals-test
  (mc/alter-root other-handle 1)
  (testing "swap-vals! and reset-vals! return the value before and after, at the root"
    (is (= [1 2] (mc/swap-vals! other-handle inc)))
    (is (= [2 5] (mc/reset-vals! other-handle 5))))
  (testing "and in a binding, leaving the root alone"
    (mc/with-bindings {other-handle 10}
      (is (= [10 11] (mc/swap-vals! other-handle inc)))
      (is (= [11 0] (mc/reset-vals! other-handle 0)))))
  (is (= 5 @other-handle)))

;;; --------------------------------------- Roots, locks and test roots ---------------------------------------

(deftest ^:synchronized root-entry-test
  (let [handle (system/mutable-component-handle ::root-entry)]
    (testing "a component with no root has no root entry"
      (is (nil? (mc/root-entry handle))))
    (testing "a nil root is still a root"
      (mc/alter-root handle nil)
      (is (= [::root-entry nil] (mc/root-entry handle))))
    (testing "the root entry ignores a binding"
      (mc/with-bindings {handle :bound}
        (is (= [::root-entry nil] (mc/root-entry handle)))))
    (testing "remove-root uninstalls the component, so reads and writes throw again"
      (mc/remove-root handle)
      (is (nil? (mc/root-entry handle)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Component has no value" @handle))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Component has no value" (mc/reset! handle 1))))))

(deftest ^:synchronized slot-lock-test
  (mc/alter-root db-handle :root-db)
  (let [root-lock (mc/slot-lock db-handle)]
    (testing "the root has one lock per component"
      (is (identical? root-lock (mc/slot-lock db-handle)))
      (is (not (identical? root-lock (mc/slot-lock other-handle)))))
    (testing "each binding has its own lock, shared with threads that inherit it"
      (mc/with-bindings {db-handle :bound-db}
        (let [bound-lock (mc/slot-lock db-handle)]
          (is (not (identical? root-lock bound-lock)))
          (is (identical? bound-lock @(future (mc/slot-lock db-handle))))
          (testing "and a nested binding has another"
            (mc/with-bindings {db-handle :inner-db}
              (is (not (identical? bound-lock (mc/slot-lock db-handle))))))
          (testing "without-binding gives the root's lock back"
            (mc/without-binding db-handle
                                (fn []
                                  (is (identical? root-lock (mc/slot-lock db-handle)))))))))
    (testing "with-slot-lock holds that lock for its body"
      (is (true? (mc/with-slot-lock db-handle
                   (Thread/holdsLock root-lock)))))))

(deftest ^:synchronized with-root-test
  (do-with-scheduler
   (fn []
     (testing "with-root installs a root that threads outside any binding see, then restores the one it replaced"
       (mc/alter-root db-handle :root-db)
       (global-system.tu/with-root db-handle :temp-root-db
         (is (= :temp-root-db (scheduler-sees))))
       (is (= :root-db @db-handle)))
     (testing "a component that had no root has none again afterwards"
       (let [handle (system/mutable-component-handle ::with-root-absent)]
         (global-system.tu/with-root handle :temp
           (is (= :temp (scheduler-runs (fn [] @handle)))))
         (is (nil? (mc/root-entry handle))))))))

(deftest ^:synchronized init-root-test
  (testing "init-root runs only when the component has no root"
    (let [calls  (atom 0)
          make   #(system/mutable-component-handle ::init-root (fn [] (swap! calls inc) :initial))
          handle (make)]
      (try
        (is (= :initial @handle))
        (mc/reset! handle :changed)
        (testing "so making the handle again, as a reload does, keeps the current root"
          (make)
          (is (= {:calls 1, :value :changed}
                 {:calls @calls, :value @handle})))
        (finally
          (mc/remove-root handle))))))

(deftest ^:synchronized writes-wait-for-slot-lock-test
  (testing "a write to a slot waits until a with-slot-lock section on that slot ends"
    (let [in-root    (fn [f] (f))
          in-binding (fn [f] (mc/with-bindings* {db-handle :bound-db} f))
          value      #(deref db-handle)
          root-entry #(mc/root-entry db-handle)]
      (doseq [[label run write read-back expected]
              ;; label             slot        write                                    read-back   expected
              [["root reset!"      in-root     #(mc/reset! db-handle :plain-write)      value       :plain-write]
               ["root alter-root"  in-root     #(mc/alter-root db-handle :plain-write)  value       :plain-write]
               ["root remove-root" in-root     #(mc/remove-root db-handle)              root-entry  nil]
               ["binding reset!"   in-binding  #(mc/reset! db-handle :plain-write)      value       :plain-write]]]
        (testing label
          (mc/alter-root db-handle :root-db)
          (run (fn []
                 (let [inside        (promise)
                       leave         (promise)
                       writer-thread (promise)
                       holder        (future (mc/with-slot-lock db-handle
                                               (deliver inside true)
                                               @leave
                                               (mc/reset! db-handle :checked-value)))
                       _             @inside
                       writer        (future (deliver writer-thread (Thread/currentThread))
                                             (write))]
                   (testing "the writer is blocked on the lock, not just slow to start"
                     (is (true? (loop [tries 0]
                                  (cond
                                    (= Thread$State/BLOCKED (.getState ^Thread @writer-thread)) true
                                    (< tries 400)                                              (do (Thread/sleep 5)
                                                                                                   (recur (inc tries)))
                                    :else                                                      false)))))
                   (deliver leave true)
                   @holder
                   @writer
                   (testing "the write lands after the section's own write"
                     (is (= expected (read-back)))))))))
      (mc/alter-root db-handle :root-db))))

;;; ------------------------------------------------ Lifecycle ------------------------------------------------

(defn- cleanup!
  "Stop each of `handles` and remove its root."
  [handles]
  (doseq [handle handles]
    (system/stop! handle)
    (mc/remove-root handle)))

(defn- halt-order
  "The handles [[system/halt!]] would stop, in order, given `dependencies`."
  ([]
   (halt-order {}))
  ([dependencies]
   (#'system/halt-order (#'system/dependency-graph dependencies))))

(deftest ^:synchronized ensure-started-test
  (let [handle  (system/mutable-component-handle ::ensure-started (constantly nil))
        starts  (atom 0)
        stopped (atom [])
        start   (fn [] (swap! starts inc) (Object.))
        stop    #(swap! stopped conj %)]
    (try
      (testing "threads racing to start the component start it once"
        (let [go      (promise)
              racers  (mapv (fn [_] (future @go (system/ensure-started! handle start stop))) (range 16))
              _       (deliver go true)
              results (mapv deref racers)]
          (is (= {:starts 1, :one-value? true}
                 {:starts @starts, :one-value? (every? #(identical? (first results) %) results)}))))
      (testing "a thread that binds the component gets the binding and starts nothing, nil included"
        (mc/with-bindings {handle :bound}
          (is (= :bound (system/ensure-started! handle start stop))))
        (mc/with-bindings {handle nil}
          (is (nil? (system/ensure-started! handle start stop))))
        (is (= 1 @starts)))
      (testing "stop! stops the running value once, and leaves the root nil"
        (let [running @handle]
          (is (true? (system/stop! handle)))
          (is (false? (system/stop! handle)))
          (is (= {:stopped [running], :value nil}
                 {:stopped @stopped, :value @handle}))))
      (testing "after a stop, the next ensure-started! starts it again"
        (is (some? (system/ensure-started! handle start stop)))
        (is (= 2 @starts)))
      (finally
        (cleanup! [handle])))))

;; A handle of a class the system namespace did not define, as every handle kept across a reload of that namespace is.
(deftype ForeignHandle [handle]
  IDeref
  (deref [_] @handle)

  mc/MutableComponentHandle
  (call-with-binding [_ new-value thunk] (mc/call-with-binding handle new-value thunk))
  (swap-vals!* [_ f args] (mc/swap-vals!* handle f args))
  (alter-root [_ new-value] (mc/alter-root handle new-value))
  (root-entry [_] (mc/root-entry handle))
  (remove-root [_] (mc/remove-root handle))
  (without-binding [_ thunk] (mc/without-binding handle thunk))
  (slot-lock [_] (mc/slot-lock handle))
  (component-key [_] (mc/component-key handle)))

(deftest ^:synchronized binding-one-component-twice-test
  (mc/alter-root db-handle :root-db)
  (doseq [[description same-component] [["a second handle for the component" (system/mutable-component-handle ::db)]
                                        ["a handle of another class for it"   (ForeignHandle. db-handle)]]]
    (testing (str description " can't be bound beside the first, and the body doesn't run")
      (let [ran? (atom false)]
        (is (=? {:component ::db}
                (try
                  (mc/with-bindings {db-handle :first, same-component :second}
                    (reset! ran? true))
                  (catch clojure.lang.ExceptionInfo e
                    (ex-data e)))))
        (is (false? @ran?)))))
  (is (= :root-db @db-handle)))

(deftest ^:synchronized lifecycle-takes-a-handle-of-another-class-test
  (testing "a handle whose class the system does not know starts a component, and a halt stops it"
    (let [stopped (atom [])
          handle  (system/mutable-component-handle ::foreign (constantly nil))
          foreign (ForeignHandle. handle)]
      (try
        (let [started (system/start! foreign (constantly :running) #(swap! stopped conj %))
              again   (system/ensure-started! foreign (constantly :other) (constantly nil))]
          (#'system/stop-all! (filter #{foreign} (halt-order)))
          (is (= {:started [:running true]
                  :again   :running
                  :stopped [:running]
                  :value   nil}
                 {:started started
                  :again   again
                  :stopped @stopped
                  :value   @handle})))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized start-reports-whether-it-started-test
  (testing "start! says whether this call did the start, and later calls get the running value"
    (let [handle (system/mutable-component-handle ::start-reports (constantly nil))]
      (try
        (is (= {:first [:running true], :second [:running false]}
               {:first  (system/start! handle (constantly :running) (constantly nil))
                :second (system/start! handle (constantly :other) (constantly nil))}))
        (finally
          (cleanup! [handle]))))))

;; halt! is only called in these tests with dependencies it refuses: a halt stops every component this test JVM has
;; started, such as the test web server, which later tests need. It is only (dependency-graph),
;; (begin-halt! timeout-ms) and (stop-all! (halt-order)), and these tests drive each part on throwaway components,
;; reopening afterwards, so a regression in any of them fails here.
(deftest ^:synchronized halt-order-test
  (testing "halt stops components in reverse start order, and failing stops do not stop the rest and are all reported"
    (let [stopped (atom [])
          stop    (fn [v]
                    (swap! stopped conj v)
                    (when (#{:b :c} v)
                      (throw (ex-info (str "stop " (name v)) {}))))
          handles [(system/mutable-component-handle ::halt-a (constantly nil))
                   (system/mutable-component-handle ::halt-b (constantly nil))
                   (system/mutable-component-handle ::halt-c (constantly nil))]]
      (try
        (doseq [[handle value] (map vector handles [:a :b :c])]
          (system/ensure-started! handle (constantly value) stop))
        (is (= {:failures   [::halt-c ::halt-b]
                :cause      "stop c"
                :suppressed ["stop b"]
                :stopped    [:c :b :a]
                :values     [nil nil nil]}
               (merge (try (#'system/stop-all! (filter (set handles) (halt-order)))
                           {}
                           (catch clojure.lang.ExceptionInfo e
                             {:failures   (mapv first (:failures (ex-data e)))
                              :cause      (ex-message (ex-cause e))
                              :suppressed (mapv ex-message (.getSuppressed (ex-cause e)))}))
                      {:stopped @stopped
                       :values  (mapv deref handles)})))
        (finally
          (cleanup! handles))))))

(deftest ^:synchronized stops-sharing-an-exception-test
  (testing "two stops that throw the same exception are both reported, and the exception is not suppressed by itself"
    (let [shared  (ex-info "shared failure" {})
          a       (system/mutable-component-handle ::shares-a (constantly nil))
          b       (system/mutable-component-handle ::shares-b (constantly nil))
          handles [a b]]
      (try
        (doseq [handle handles]
          (system/ensure-started! handle (constantly :running) (fn [_] (throw shared))))
        (is (= {:failures [::shares-b ::shares-a], :cause "shared failure", :suppressed []}
               (try (#'system/stop-all! (filter (set handles) (halt-order)))
                    {}
                    (catch clojure.lang.ExceptionInfo e
                      {:failures   (mapv first (:failures (ex-data e)))
                       :cause      (ex-message (ex-cause e))
                       :suppressed (vec (.getSuppressed (ex-cause e)))}))))
        (finally
          (cleanup! handles))))))

(deftest ^:synchronized root-published-after-registration-test
  (testing "a started component's root becomes visible only once the component is registered"
    (let [handle     (system/mutable-component-handle ::published-after-registration (constantly nil))
          k          ::published-after-registration
          registered (atom ::never-published)
          roots      @#'system/roots]
      (add-watch roots ::published (fn [_ _ old new]
                                     (when (and (nil? (get old k)) (some? (get new k)))
                                       (reset! registered (contains? @@#'system/started-components k)))))
      (try
        (system/ensure-started! handle (constantly :running) (constantly nil))
        (is (true? @registered))
        (finally
          (remove-watch roots ::published)
          (cleanup! [handle]))))))

(deftest ^:synchronized halted-system-refuses-starts-test
  (testing "once a halt begins no component starts, until the system is reopened"
    (let [handle (system/mutable-component-handle ::after-halt (constantly nil))]
      (try
        (#'system/close-admission!)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The system has halted"
                              (system/ensure-started! handle (constantly :started) (constantly nil))))
        (system/reopen!)
        (is (= :started (system/ensure-started! handle (constantly :started) (constantly nil))))
        (finally
          (system/reopen!)
          (cleanup! [handle]))))))

(defn- do-with-start-held-in-flight!
  "Start the throwaway component `handle` in a future whose start stays running until `leave` is delivered.
   Once the start is running, calls `f` with `:leave` and `:starter`, the future.
   Afterwards it always releases the start, reopens the system and cleans up the component."
  [handle f]
  (let [inside (promise)
        leave  (promise)]
    (try
      (let [starter (future (system/ensure-started! handle
                                                    #(do (deliver inside true) @leave :started)
                                                    (constantly nil)))]
        @inside
        (f {:leave leave, :starter starter}))
      (finally
        (deliver leave true)
        (system/reopen!)
        (cleanup! [handle])))))

(deftest ^:synchronized halt-waits-for-running-starts-test
  (testing "a halt waits for a start already running, so the halt order includes it"
    (let [handle (system/mutable-component-handle ::starting-during-halt (constantly nil))]
      (do-with-start-held-in-flight!
       handle
       (fn [{:keys [leave starter]}]
         (let [closing (future (#'system/begin-halt! Long/MAX_VALUE))]
           (is (= ::still-waiting (deref closing 200 ::still-waiting)))
           (deliver leave true)
           @starter
           @closing
           (is (some #{handle} (halt-order)))))))))

(deftest ^:synchronized halt-stops-waiting-for-starts-after-the-timeout-test
  (testing "a halt given a start timeout stops waiting for a start that outlasts it, and logs which one"
    (mt/with-log-messages-for-level [messages [metabase.global-system.system :warn]]
      (do-with-start-held-in-flight!
       (system/mutable-component-handle ::slow-start-during-halt (constantly nil))
       (fn [_]
         (let [closing (future (#'system/begin-halt! 100))]
           (is (= {:waited-out? true
                   :logged      [{:level   :warn
                                  :message (str "Halting while 1 components are still starting, which this halt will"
                                                " not stop: (" (pr-str ::slow-start-during-halt) ")")}]}
                  {:waited-out? (not= ::still-waiting (deref closing 5000 ::still-waiting))
                   :logged      (mapv #(select-keys % [:level :message]) (messages))}))))))))

(deftest ^:synchronized interrupted-halt-stops-waiting-for-starts-test
  (testing "an interrupt while the halt waits for a start ends the wait, so the halt can go on to stop everything"
    (do-with-start-held-in-flight!
     (system/mutable-component-handle ::start-outlasting-an-interrupt (constantly nil))
     (fn [_]
       (let [result (promise)
             halter (doto (Thread. ^Runnable #(deliver result (#'system/begin-halt! Long/MAX_VALUE)))
                      (.start))]
         (.interrupt halter)
         (is (true? (deref result 5000 ::still-waiting))))))))

(deftest ^:synchronized await-starts-extreme-timeouts-test
  (testing "the wait for starts accepts any timeout, even one whose nanoseconds do not fit in a long"
    (is (= [{:starting #{}, :interrupted? false}
            {:starting #{}, :interrupted? false}]
           (mapv #(#'system/await-starts %) [Long/MIN_VALUE Long/MAX_VALUE])))))

(deftest ^:synchronized halt-restores-a-pending-interrupt-test
  (let [handle (system/mutable-component-handle ::stop-with-pending-interrupt (constantly nil))
        stopped? (promise)]
    (try
      (system/start! handle (constantly :started)
                     (fn [_]
                       (Thread/sleep 1)
                       (deliver stopped? true)))
      (with-redefs-fn {#'system/halt-order (constantly [handle])}
        (fn []
          (.interrupt (Thread/currentThread))
          (try
            (system/halt!)
            (is (Thread/interrupted))
            (is (true? (deref stopped? 1000 false)))
            (finally
              (Thread/interrupted)))))
      (finally
        (system/reopen!)
        (cleanup! [handle])))))

(deftest ^:synchronized stop-failures-are-logged-as-they-happen-test
  (testing "each failed stop is logged before the next stop runs"
    (mt/with-log-messages-for-level [messages [metabase.global-system.system :error]]
      (let [fails   (system/mutable-component-handle ::fails-to-stop (constantly nil))
            after   (system/mutable-component-handle ::stops-after-a-failure (constantly nil))
            logged? (promise)]
        (try
          (system/ensure-started! fails (constantly :running) (fn [_] (throw (ex-info "boom" {}))))
          (system/ensure-started! after (constantly :running) (fn [_] (deliver logged? (boolean (seq (messages))))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Some components failed to stop"
                                (#'system/stop-all! [fails after])))
          (is (= {:logged-before-next-stop? true
                  :messages                 [{:level   :error
                                              :message (str "Failed to stop component "
                                                            ::fails-to-stop)}]}
                 {:logged-before-next-stop? (deref logged? 1000 false)
                  :messages                 (mapv #(select-keys % [:level :message]) (messages))}))
          (finally
            (cleanup! [fails after])))))))

(deftest ^:synchronized halt-waits-without-holding-a-lock-test
  (testing "starts that hold a slot lock while a halt waits are refused at once, so nothing deadlocks"
    (let [a        (system/mutable-component-handle ::waits-a (constantly nil))
          b        (system/mutable-component-handle ::waits-b (constantly nil))
          c        (system/mutable-component-handle ::waits-c (constantly nil))
          go       (promise)
          outcome  (fn [thunk]
                     (try
                       (thunk)
                       :started
                       (catch clojure.lang.ExceptionInfo e
                         (ex-message e))))
          refusal  #(str "The system has halted, so a component cannot start until `reopen!` is called: " %)
          wait-for (fn [ready?]
                     (loop [tries 0]
                       (cond
                         (ready?)      nil
                         (< tries 500) (do (Thread/sleep 10)
                                           (recur (inc tries)))
                         :else         (throw (ex-info "A thread never reached the state the test needs" {})))))
          start-a  (fn []
                     @go
                     (system/ensure-started! b (constantly :b) (constantly nil))
                     :a)
          ;; in flight while the halt begins, then starts b
          starter  (future (outcome #(system/ensure-started! a start-a (constantly nil))))
          halter   (doto (Thread. ^Runnable #(#'system/begin-halt! Long/MAX_VALUE))
                     (.setDaemon true))]
      (try
        (wait-for #(contains? (:starting @@#'system/admissions) ::waits-a))
        (.start halter)
        ;; the halt polls for starts in flight, sleeping between checks
        (wait-for #(#{Thread$State/BLOCKED Thread$State/WAITING Thread$State/TIMED_WAITING} (.getState halter)))
        ;; a start made while holding another component's slot lock
        (let [writer (future (mc/with-slot-lock b
                               (outcome #(system/ensure-started! c (constantly :c) (constantly nil)))))]
          (is (= (refusal ::waits-c)
                 (deref writer 5000 ::deadlocked))))
        (deliver go true)
        (.join halter 5000)
        (is (= {:starter (refusal ::waits-b), :halt-finished? true}
               {:starter        (deref starter 5000 ::deadlocked)
                :halt-finished? (not (.isAlive halter))}))
        (finally
          (deliver go true)
          (system/reopen!)
          (cleanup! [a b c]))))))

(deftest ^:synchronized halt-from-a-start-is-refused-test
  (testing "a halt called from a component's start throws, and leaves starts admitted"
    (let [halter (system/mutable-component-handle ::halts-in-start (constantly nil))
          other  (system/mutable-component-handle ::after-refused-halt (constantly nil))]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A component's start cannot halt the system"
                              (system/ensure-started! halter #(#'system/begin-halt! Long/MAX_VALUE) (constantly nil))))
        (is (= :started (system/ensure-started! other (constantly :started) (constantly nil))))
        (finally
          (system/reopen!)
          (cleanup! [halter other]))))))

(deftest ^:synchronized start-returning-false-test
  (testing "a start that returns false still counts as started, so it runs once"
    (let [handle (system/mutable-component-handle ::starts-false (constantly nil))
          starts (atom 0)]
      (try
        (dotimes [_ 3]
          (system/ensure-started! handle #(do (swap! starts inc) false) (constantly nil)))
        (is (= 1 @starts))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized start-returning-nil-test
  (testing "a start that returns nil throws, and leaves nothing registered"
    (let [handle (system/mutable-component-handle ::starts-nil (constantly nil))]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Starting component returned nil"
                              (system/ensure-started! handle (constantly nil) (constantly nil))))
        (is (false? (system/stop! handle)))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized failed-start-can-be-retried-test
  (testing "a start that throws leaves nothing registered, and the next start succeeds"
    (let [handle (system/mutable-component-handle ::fails-then-starts (constantly nil))
          starts (atom 0)
          start  #(if (= 1 (swap! starts inc))
                    (throw (ex-info "first start fails" {}))
                    :started)]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"first start fails"
                              (system/ensure-started! handle start (constantly nil))))
        (is (= {:after-failure nil, :retry :started, :starts 2}
               {:after-failure @handle
                :retry         (system/ensure-started! handle start (constantly nil))
                :starts        @starts}))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized stop-leaves-unmanaged-roots-test
  (testing "stop! leaves alone a root that ensure-started! did not start"
    (let [handle (system/mutable-component-handle ::unmanaged (constantly :installed))]
      (try
        (is (= {:stopped? false, :value :installed}
               {:stopped? (system/stop! handle), :value @handle}))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized stop-after-reload-test
  (testing "a handle made again for the same key, as a reload does, stops what the old handle started"
    (let [stopped (atom [])
          old     (system/mutable-component-handle ::reloaded (constantly nil))
          _       (system/ensure-started! old (constantly :running) #(swap! stopped conj %))
          new     (system/mutable-component-handle ::reloaded (constantly nil))]
      (try
        (is (= {:stopped? true, :stopped [:running]}
               {:stopped? (system/stop! new), :stopped @stopped}))
        (finally
          (cleanup! [new]))))))

(deftest ^:synchronized restart-keeps-halt-place-test
  (testing "a component restarted after its dependents still halts after them"
    (let [a (system/mutable-component-handle ::restart-a (constantly nil))
          b (system/mutable-component-handle ::restart-b (constantly nil))]
      (try
        (system/ensure-started! a (constantly :a) (constantly nil))
        (system/ensure-started! b (constantly :b) (constantly nil))
        (system/stop! a)
        (system/ensure-started! a (constantly :a-again) (constantly nil))
        (is (= [b a] (filter #{a b} (halt-order))))
        (finally
          (cleanup! [a b]))))))

(deftest ^:synchronized dependency-started-inside-start-halts-after-test
  (testing "a component started inside another's start comes first in the start order, so it halts after"
    (let [dep  (system/mutable-component-handle ::inner-dep (constantly nil))
          user (system/mutable-component-handle ::inner-user (constantly nil))]
      (try
        (system/ensure-started! user
                                #(do (system/ensure-started! dep (constantly :dep) (constantly nil)) :user)
                                (constantly nil))
        (is (= [user dep] (filter #{dep user} (halt-order))))
        (finally
          (cleanup! [user dep]))))))

(deftest ^:synchronized halt-order-follows-dependencies-test
  (testing "a component halts before the components it uses, even ones started after it, and the rest by start order"
    (let [a       (system/mutable-component-handle ::deps-a (constantly nil))
          b       (system/mutable-component-handle ::deps-b (constantly nil))
          c       (system/mutable-component-handle ::deps-c (constantly nil))
          handles [a b c]]
      (try
        (doseq [handle handles]
          (system/ensure-started! handle (constantly :running) (constantly nil)))
        (is (= {:no-dependencies   [c b a]
                :a-uses-c          [b a c]
                :a-uses-c-via-x    [b a c]
                :stopped-user-of-c [c b a]}
               {:no-dependencies   (filterv (set handles) (halt-order))
                :a-uses-c          (filterv (set handles) (halt-order {::deps-a #{::deps-c}}))
                :a-uses-c-via-x    (filterv (set handles) (halt-order {::deps-a        #{::never-started}
                                                                       ::never-started #{::deps-c}}))
                :stopped-user-of-c (filterv (set handles) (halt-order {::never-started #{::deps-c}}))}))
        (finally
          (cleanup! handles))))))

(deftest ^:synchronized halt-order-through-components-that-are-not-running-test
  (testing "paths through components that are not running leave the rest in reverse start order"
    (let [a1      (system/mutable-component-handle ::paths-a1 (constantly nil))
          a2      (system/mutable-component-handle ::paths-a2 (constantly nil))
          b1      (system/mutable-component-handle ::paths-b1 (constantly nil))
          b2      (system/mutable-component-handle ::paths-b2 (constantly nil))
          handles [a1 a2 b1 b2]]
      (try
        ;; each a uses a b that started after it, through a component that is not running
        (doseq [handle handles]
          (system/ensure-started! handle (constantly :running) (constantly nil)))
        ;; both wirings, so the result holds whichever way the two middle components' names or hashes order
        (is (= {:straight [a2 b2 a1 b1]
                :crossed  [a2 b2 a1 b1]}
               {:straight (filterv (set handles) (halt-order {::paths-a1 #{::paths-m1}
                                                              ::paths-a2 #{::paths-m2}
                                                              ::paths-m1 #{::paths-b1}
                                                              ::paths-m2 #{::paths-b2}}))
                :crossed  (filterv (set handles) (halt-order {::paths-a1 #{::paths-m2}
                                                              ::paths-a2 #{::paths-m1}
                                                              ::paths-m2 #{::paths-b1}
                                                              ::paths-m1 #{::paths-b2}}))}))
        (testing "and when one component uses both middle components, which clear at the same moment"
          (is (= {:straight [a2 a1 b2 b1]
                  :crossed  [a2 a1 b2 b1]}
                 {:straight (filterv (set handles) (halt-order {::paths-a1 #{::paths-m1 ::paths-m2}
                                                                ::paths-m1 #{::paths-b1}
                                                                ::paths-m2 #{::paths-b2}}))
                  :crossed  (filterv (set handles) (halt-order {::paths-a1 #{::paths-m1 ::paths-m2}
                                                                ::paths-m2 #{::paths-b1}
                                                                ::paths-m1 #{::paths-b2}}))})))
        (finally
          (cleanup! handles))))))

(deftest ^:synchronized halt-order-after-a-component-stops-test
  (testing "a component that started and then stopped counts as not running, not by where it started"
    (let [m       (system/mutable-component-handle ::stopped-m (constantly nil))
          x       (system/mutable-component-handle ::stopped-x (constantly nil))
          a       (system/mutable-component-handle ::stopped-a (constantly nil))
          b       (system/mutable-component-handle ::stopped-b (constantly nil))
          handles [m x a b]]
      (try
        (doseq [handle handles]
          (system/ensure-started! handle (constantly :running) (constantly nil)))
        (system/stop! m)
        ;; a uses b through m, and b started after x, so b stops before x
        (is (= [a b x]
               (filterv (set handles) (halt-order {::stopped-a #{::stopped-m}
                                                   ::stopped-m #{::stopped-b}}))))
        (finally
          (cleanup! handles))))))

(deftest dependency-cycle-test
  (testing "dependencies that form a cycle are refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Circular dependency"
                          (#'system/dependency-graph {::cycle-a #{::cycle-b}, ::cycle-b #{::cycle-a}})))))

(deftest ^:synchronized halt-refuses-a-cycle-before-closing-admission-test
  (testing "a halt given a cycle throws while starts are still admitted"
    (let [handle (system/mutable-component-handle ::after-cyclic-halt (constantly nil))]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Circular dependency"
                              (system/halt! {::cycle-a #{::cycle-b}, ::cycle-b #{::cycle-a}})))
        (is (= :started (system/ensure-started! handle (constantly :started) (constantly nil))))
        (finally
          (system/reopen!)
          (cleanup! [handle]))))))

(deftest ^:synchronized start-ignores-bindings-test
  (testing "start sees roots, not the bindings of the thread that triggered it"
    (let [handle (system/mutable-component-handle ::start-unbound (constantly nil))]
      (mc/alter-root other-handle :root-other)
      (try
        (mc/with-bindings {other-handle :bound-other}
          (system/ensure-started! handle (fn [] [:made-from @other-handle]) (constantly nil)))
        (is (= [:made-from :root-other] @handle))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized start-during-stop-throws-test
  (testing "a start while the stop function runs throws instead of deadlocking on the component's lock"
    (let [handle  (system/mutable-component-handle ::stopping (constantly nil))
          during  (atom nil)
          restart (fn []
                    (try (system/ensure-started! handle (constantly :again) (constantly nil))
                         (catch clojure.lang.ExceptionInfo e (ex-message e))))]
      (try
        (system/ensure-started! handle (constantly :running)
                                (fn [_] (reset! during (deref (future (restart)) 2000 ::deadlocked))))
        (system/stop! handle)
        (is (re-find #"Component is stopping" (str @during)))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized start-that-starts-itself-throws-test
  (testing "a start that starts its own component throws instead of recursing"
    (let [handle (system/mutable-component-handle ::self-start (constantly nil))
          start  (fn self [] (system/ensure-started! handle self (constantly nil)))]
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Starting component started itself"
                              (system/ensure-started! handle start (constantly nil))))
        (finally
          (cleanup! [handle]))))))

(deftest ^:synchronized stop-uses-current-value-test
  (testing "stop! stops the value the root holds now, which a running component may have replaced"
    (let [handle  (system/mutable-component-handle ::replaced (constantly nil))
          stopped (atom [])]
      (try
        (system/ensure-started! handle (constantly {:pools {}}) #(swap! stopped conj %))
        (mc/swap! handle assoc-in [:pools 1] :open-pool)
        (is (= {:stopped? true, :stopped [{:pools {1 :open-pool}}], :root nil}
               {:stopped? (system/stop! handle), :stopped @stopped, :root @handle}))
        (finally
          (cleanup! [handle]))))))

;;; -------------------------------------------- Suspend and resume --------------------------------------------

(defn- do-with-empty-system!
  "Call `thunk` with none of the components this JVM runs registered, so a suspend inside it leaves them running."
  [thunk]
  ;; the threads the tests start must see the empty registries too
  #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
  (with-redefs [system/started-components (atom {})
                system/start-order        (atom [])
                system/stopping           (atom #{})
                system/admissions         (atom @#'system/open)
                system/suspended          (atom [])]
    (thunk)))

(defn- start-recorded!
  "Start the component `handle`, adding `[:start k]` and `[:stop k]` to the atom `events` as it starts and stops."
  ([events handle]
   (start-recorded! events handle nil))
  ([events handle opts]
   (let [k (mc/component-key handle)]
     (system/start! handle
                    #(do (swap! events conj [:start k]) :running)
                    (fn [_] (swap! events conj [:stop k]))
                    opts))))

(defn- exception
  "The exception `thunk` throws, as its message, data and cause's message, or nil if it throws none."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      {:message (ex-message e), :data (ex-data e), :cause (some-> (ex-cause e) ex-message)})))

(deftest ^:synchronized suspend-and-resume-order-test
  (testing "a suspend stops users before what they use, and a resume starts the same components in the reverse order"
    (let [events  (atom [])
          a       (system/mutable-component-handle ::suspend-a (constantly nil))
          b       (system/mutable-component-handle ::suspend-b (constantly nil))
          c       (system/mutable-component-handle ::suspend-c (constantly nil))
          stopped (system/mutable-component-handle ::suspend-already-stopped (constantly nil))]
      (do-with-empty-system!
       (fn []
         (try
           (run! #(start-recorded! events %) [a b c stopped])
           (system/stop! stopped)
           (reset! events [])
           (system/suspend! {::suspend-a #{::suspend-c}})
           (is (= {:events [[:stop ::suspend-b] [:stop ::suspend-a] [:stop ::suspend-c]]
                   :values [nil nil nil]}
                  {:events @events, :values (mapv deref [a b c])}))
           (reset! events [])
           (system/resume!)
           (is (= {:events [[:start ::suspend-c] [:start ::suspend-a] [:start ::suspend-b]]
                   :values [:running :running :running nil]}
                  {:events @events, :values (mapv deref [a b c stopped])}))
           (testing "and the resumed components can be suspended again"
             (reset! events [])
             (system/suspend! {::suspend-a #{::suspend-c}})
             (is (= [[:stop ::suspend-b] [:stop ::suspend-a] [:stop ::suspend-c]] @events)))
           (finally
             (system/reopen!)
             (cleanup! [a b c stopped]))))))))

(deftest ^:synchronized suspended-system-refuses-starts-test
  (testing "a component cannot start while the system is suspended, and can once it has resumed"
    (let [handle (system/mutable-component-handle ::start-while-suspended (constantly nil))
          start! #(system/ensure-started! handle (constantly :started) (constantly nil))]
      (do-with-empty-system!
       (fn []
         (try
           (system/suspend!)
           (is (= {:message (str "The system is suspended, so a component cannot start until `resume!` is called: "
                                 ::start-while-suspended)
                   :data    {:component ::start-while-suspended}
                   :cause   nil}
                  (exception start!)))
           (system/resume!)
           (is (= :started (start!)))
           (finally
             (system/reopen!)
             (cleanup! [handle]))))))))

(deftest ^:synchronized resume-settings-test
  (testing "a component's resume function gets the value it was suspended with and the settings for its key"
    (let [plain   (system/mutable-component-handle ::resumes-plainly (constantly nil))
          handle  (system/mutable-component-handle ::resumes-with-settings (constantly nil))
          resume! (fn [settings]
                    (system/suspend!)
                    (system/resume! settings)
                    @handle)]
      (do-with-empty-system!
       (fn []
         (try
           (system/start! plain (constantly :plain) (constantly nil))
           (system/start! handle (constantly {:port 1}) (constantly nil)
                          {:resume (fn [suspended settings] {:was suspended, :settings settings})})
           (is (= {:was {:port 1}, :settings {:port 2}}
                  (resume! {::resumes-with-settings {:port 2}})))
           (is (= {:was {:was {:port 1}, :settings {:port 2}}, :settings nil}
                  (resume! {})))
           (testing "settings no component would read are refused before anything starts"
             (system/suspend!)
             (is (=? {:message #"No suspended component takes these settings: .*"
                      :data    {:components [::resumes-plainly ::unknown]}}
                     (exception #(system/resume! {::resumes-plainly {}, ::unknown {}}))))
             (is (nil? @plain))
             (system/resume!)
             (is (= :plain @plain)))
           (finally
             (system/reopen!)
             (cleanup! [plain handle]))))))))

(deftest ^:synchronized suspend-with-a-failing-stop-test
  (testing "a stop that throws fails the suspend after every other stop has run, and a resume starts them all again"
    (let [events (atom [])
          a      (system/mutable-component-handle ::suspend-after-failure (constantly nil))
          fails  (system/mutable-component-handle ::fails-to-suspend (constantly nil))]
      (do-with-empty-system!
       (fn []
         (try
           (start-recorded! events a)
           (system/start! fails (constantly :running) (fn [_] (throw (ex-info "stop failed" {}))))
           (reset! events [])
           (is (=? {:message "Some components failed to stop"
                    :data    {:failures [[::fails-to-suspend some?]]}
                    :cause   "stop failed"}
                   (exception system/suspend!)))
           (is (= [[:stop ::suspend-after-failure]] @events))
           (system/resume!)
           (is (= [:running :running] [@a @fails]))
           (finally
             (system/reopen!)
             (is (thrown? clojure.lang.ExceptionInfo (system/stop! fails)))
             (cleanup! [a fails]))))))))

(deftest ^:synchronized resume-with-a-failing-start-test
  (testing "a start that throws ends the resume and leaves the system suspended, and the next resume goes on from it"
    (let [events  (atom [])
          works?  (atom true)
          a       (system/mutable-component-handle ::resumes-first (constantly nil))
          fails   (system/mutable-component-handle ::fails-to-resume (constantly nil))
          c       (system/mutable-component-handle ::resumes-last (constantly nil))
          other   (system/mutable-component-handle ::starts-after-a-failed-resume (constantly nil))
          values  #(mapv deref [a fails c])]
      (do-with-empty-system!
       (fn []
         (try
           (start-recorded! events a)
           (system/start! fails #(if @works? :running (throw (ex-info "start failed" {}))) (constantly nil))
           (start-recorded! events c)
           (system/suspend!)
           (reset! works? false)
           (is (= {:message (str "Failed to resume component: " ::fails-to-resume)
                   :data    {:component ::fails-to-resume}
                   :cause   "start failed"}
                  (exception system/resume!)))
           (is (= [:running nil nil] (values)))
           (is (=? {:message #"The system is suspended.*"}
                   (exception #(start-recorded! events other))))
           (testing "a suspend then stops what did resume, and forgets nothing"
             (system/suspend!)
             (is (= [nil nil nil] (values))))
           (reset! works? true)
           (reset! events [])
           (system/resume!)
           (is (= {:values [:running :running :running]
                   :events [[:start ::resumes-first] [:start ::resumes-last]]}
                  {:values (values), :events @events}))
           (finally
             (system/reopen!)
             (cleanup! [a fails c other]))))))))

(deftest ^:synchronized suspend-and-halt-test
  (let [suspend-only (system/mutable-component-handle ::suspend-only (constantly nil))
        lazy         (system/mutable-component-handle ::lazy (constantly nil))
        values       #(mapv deref [suspend-only lazy])]
    (do-with-empty-system!
     (fn []
       (try
         (system/start! suspend-only (constantly :running) (constantly nil) {:suspend-only? true})
         (testing "a suspend stops a lazy component, and a resume leaves it for its next use to start"
           (system/start! lazy (constantly :running) (constantly nil) {:lazy? true})
           (system/suspend!)
           (is (= [nil nil] (values)))
           (system/resume!)
           (is (= [:running nil] (values))))
         (testing "only a suspended system resumes"
           (is (= "The system is not suspended" (:message (exception system/resume!)))))
         (testing "a halt leaves a suspend-only component running, and a halted system cannot be suspended"
           (system/halt!)
           (is (= [:running nil] (values)))
           (is (= "The system has halted, so it cannot be suspended" (:message (exception system/suspend!))))
           (is (= [:running nil] (values))))
         (finally
           (system/reopen!)
           (cleanup! [suspend-only lazy])))))))
