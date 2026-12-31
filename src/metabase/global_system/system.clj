(ns metabase.global-system.system
  "Storage for the global system, with one value per component, addressed by a namespace-qualified keyword.

   A dynamic var has two slots: a root shared by every thread, and a per-thread binding that shadows it.
   This namespace keeps the same two slots for every component.
   All roots live in one atom, so [[snapshot]] reads every root at a single instant.
   Each thread's bindings are an overlay holding only the components bound on that thread, never a copy of the system.
   An unbound component reads through to its root, so binding or changing one component never affects another.

   A component can also be started on first use with [[ensure-started!]], which records how to stop it.
   A halt with [[halt!]] stops components that finished starting before the halt's wait ends.
   It stops each component before the components it uses, and otherwise stops the most recently started ones first.
   A [[suspend!]] stops them in the same order, and [[resume!]] starts them again."
  (:require
   [clojure.pprint :as pprint]
   [metabase.global-system.mutable-component :as mc]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [weavejester.dependency :as dep])
  (:import
   (clojure.lang IDeref)
   (java.io Writer)
   (java.util.concurrent ConcurrentHashMap)))

(set! *warn-on-reflection* true)

(defonce ^{:doc "Component key -> root value, shared by every thread."
           :private true}
  roots
  (atom {}))

;; The dynamic var is the one place thread-local component values live, which is what lets a binding of one component
;; leave every other component reading its root.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^{:doc "Component key -> atom holding that component's bound value, shared with threads that inherit the binding.
             Holds only the components bound here; everything else resolves against [[roots]]."
       :dynamic true
       :private true}
  *bound-boxes*
  {})

(defn snapshot
  "Every component's value as this thread sees it.
   For an installed component, `(get (snapshot) k)` is what dereferencing its handle returns.
   Roots are read in one step, so the components nobody has bound here are consistent with each other.
   Bound components are read one at a time, and a thread that inherited a binding can change one mid-read."
  []
  (merge @roots (update-vals *bound-boxes* deref)))

(defn- root-value
  "The root value of `k` in the roots map `rs`.
   Throws if `k` was never installed with [[mc/alter-root]]."
  [rs k]
  (if-let [entry (find rs k)]
    (val entry)
    (throw (ex-info (str "Component has no value: " k)
                    {:component  k
                     :components (sort (keys rs))}))))

(defonce ^{:doc "Component key -> the lock for that component's root slot."
           :private true}
  root-locks
  (ConcurrentHashMap.))

(defn- root-lock
  "The lock for the root slot of `k`, the same object every time for a given `k`."
  [k]
  (.computeIfAbsent ^ConcurrentHashMap root-locks k (fn [_] (Object.))))

(defmacro ^:private with-root-lock
  "Run `body` holding the lock for the root slot of `k`."
  [k & body]
  `(let [lock# (root-lock ~k)]
     (locking lock#
       ~@body)))

(defn- current-value
  "The value of `k` visible to this thread: the bound one if `k` is bound here, otherwise the root."
  [k]
  (if-let [box (get *bound-boxes* k)]
    @box
    (root-value @roots k)))

;; A deftype, not a record: a record is a map as well as an IDeref, and a handle is neither a value nor a lookup.
(deftype ComponentHandle [k]
  IDeref
  (deref [_] (current-value k))

  mc/MutableComponentHandle
  (call-with-binding [_ new-value thunk]
    (clojure.core/binding [*bound-boxes* (assoc *bound-boxes* k (atom new-value))]
      (thunk)))
  ;; Every write holds its slot's lock, so a [[mc/with-slot-lock]] read-check-write is never interleaved with one.
  ;; The lock keeps out writers of this slot only.
  ;; A write to another component's root makes the swap on `roots` retry, so `f` can run again even under the lock.
  ;; TODO (Chris 2026-11-13) -- Call `f` once, before the swap on `roots`, and retry only the `assoc`.
  ;; No other thread can write this slot while its lock is held, so the value `f` saw stays the current one.
  (swap-vals!* [_ f args]
    (if-let [box (get *bound-boxes* k)]
      (locking box
        (apply swap-vals! box f args))
      (with-root-lock k
        (let [[before after] (swap-vals! roots (fn [rs] (assoc rs k (apply f (root-value rs k) args))))]
          [(get before k) (get after k)]))))
  (alter-root [_ new-value]
    (with-root-lock k
      (let [[before _] (swap-vals! roots assoc k new-value)]
        (get before k))))
  (root-entry [_]
    (find @roots k))
  (remove-root [_]
    (with-root-lock k
      (swap! roots dissoc k))
    nil)
  (without-binding [_ thunk]
    (clojure.core/binding [*bound-boxes* (dissoc *bound-boxes* k)]
      (thunk)))
  (slot-lock [_]
    (or (get *bound-boxes* k)
        (root-lock k)))
  (component-key [_]
    k))

;; Prints the key alone. The IDeref defaults would deref the handle, which throws when the component has no value.
(defmethod print-method ComponentHandle
  [^ComponentHandle handle ^Writer w]
  (.write w (str "#<ComponentHandle " (pr-str (.-k handle)) ">")))

(defmethod pprint/simple-dispatch ComponentHandle
  [handle]
  (print-method handle *out*))

(defn mutable-component-handle
  "Make a handle for the component stored under `k` in the global system.
   With `init-root`, a function of no arguments, also install its result as the root if the component has none.
   So reloading the namespace that makes the handle leaves an installed root alone."
  ([k]
   (ComponentHandle. k))
  ([k init-root]
   (let [handle (ComponentHandle. k)]
     (with-root-lock k
       (when-not (mc/root-entry handle)
         (mc/alter-root handle (init-root))))
     handle)))

;;; ------------------------------------------------ Lifecycle ------------------------------------------------

;; Keyed by component key, not handle, since reloading a namespace makes a new handle for the same key.
(defonce ^{:doc "Component key -> `{:handle h, :start f, :stop f, :opts m}` for each component [[start!]] started that
             is still running."
           :private true}
  started-components
  (atom {}))

;; A component keeps the place of its first start, so one restarted after its dependents still halts after them.
(defonce ^{:doc "Component keys in the order [[start!]] first started them."
           :private true}
  start-order
  (atom []))

(defonce ^{:doc "The keys of the components whose stop function is running."
           :private true}
  stopping
  (atom #{}))

(def ^:private open {:closed nil, :starting {}})

;; One atom, so a start's check that no halt has begun and its mark as in flight are a single step, and a halt that
;; sets `:closed` sees every start that passed the check.
(defonce ^{:doc "A map of `:closed` and `:starting`.
             `:closed` is `:halted` from the start of a [[halt!]] until [[reopen!]], `:suspended` from the start of a
             [[suspend!]] until [[resume!]], and otherwise nil.
             Under `:starting` is each start in flight, as component key -> `{:thread t, :handle h}`, from its check
             until it registers or fails."
           :private true}
  admissions
  (atom open))

(defonce ^{:doc "Under `:entries`, the values of [[started-components]] that [[resume!]] has yet to start, in the order
             they stopped, each with its `:key`, and with the `:value` it was suspended with if it has a `:resume`.
             Under `:graph`, the dependency graph they stopped by."
           :private true}
  suspended
  (atom {:entries []}))

;; Asked of the protocol, not read from a `ComponentHandle` field: reloading this namespace makes a new class of that
;; name, while the registries above and the namespaces that use components keep handles of the old one.
;; Reloading the protocol's namespace still breaks those handles, as it does for any protocol.
(defn- handle-key
  [handle]
  (mc/component-key handle))

(defn- bound-here?
  "Whether this thread has a binding of the component behind `handle`."
  [handle]
  (contains? *bound-boxes* (handle-key handle)))

(defn- admit!
  "Mark the start of `handle` under `k` as in flight on this thread.
   Throws if a halt or a suspend has begun, or if this thread is already starting `k`."
  [k handle]
  (swap! admissions
         (fn [{:keys [closed starting] :as state}]
           (cond
             closed
             (throw (ex-info (str (case closed
                                    :halted    "The system has halted, so a component cannot start until `reopen!`"
                                    :suspended "The system is suspended, so a component cannot start until `resume!`")
                                  " is called: "
                                  k)
                             {:component k}))

             (= (Thread/currentThread) (get-in starting [k :thread]))
             (throw (ex-info (str "Starting component started itself: " k) {:component k}))

             :else
             (assoc-in state [:starting k] {:thread (Thread/currentThread), :handle handle})))))

(defn- run-start
  "Call `start` for the component under `k` and return its value, throwing if that is nil.
   It runs with no component bindings, so a root is built from roots even where the caller binds another component."
  [k start]
  (let [value (clojure.core/binding [*bound-boxes* {}]
                (start))]
    (when (nil? value)
      (throw (ex-info (str "Starting component returned nil: " k) {:component k})))
    value))

(defn start!
  "Like [[ensure-started!]], but returns `[value started?]`, where `started?` says whether this call did the start."
  ([handle start stop]
   (start! handle start stop nil))
  ([handle start stop opts]
   (if (bound-here? handle)
     [@handle false]
     (let [current @handle]
       (if (some? current)
         [current false]
         (mc/with-slot-lock handle
           (let [k       (handle-key handle)
                 current @handle]
             (cond
               (some? current)
               [current false]

               (contains? @stopping k)
               (throw (ex-info (str "Component is stopping: " k) {:component k}))

               :else
               (do
                 (admit! k handle)
                 (try
                   (let [started (run-start k start)]
                     ;; Registered before the root is published, so the root is never visible unregistered, and
                     ;; anything that starts after seeing it, and so may depend on it, comes after it in
                     ;; [[start-order]]. Components `start` itself started come before it, for the same reason.
                     (swap! start-order (fn [ks] (cond-> ks (not (some #{k} ks)) (conj k))))
                     (swap! started-components assoc k {:handle handle, :start start, :stop stop, :opts opts})
                     (mc/reset! handle started)
                     [started true])
                   (finally
                     ;; only once registered, so a halt that finds nothing in flight finds this registered
                     (swap! admissions update :starting dissoc k))))))))))))

;; A long start holds up the threads that need the component, and [[halt!]] waits for it up to its `:start-timeout-ms`,
;; with no limit by default.
;; Without a limit, a start that exits the JVM deadlocks: the shutdown hook's halt waits for the start, and the exit
;; waits for the hook.
(defn ensure-started!
  "The value of the component behind `handle` as this thread sees it, starting the component first if it has none.
   A thread that binds the component gets the bound value, nil included, and starts nothing.
   Starting calls `start` with no arguments and installs the value it returns as the root.
   It also records `stop`, a function of that value, for [[stop!]] and [[halt!]].
   Threads racing to start the component start it once.
   If `start` throws, nothing is installed, and the next call runs `start` again.

   The `start` function runs holding the component's slot lock, with no component bindings in place.
   It keeps the caller's other dynamic bindings, such as the current user or a transaction, but must not rely on them.
   It must not wait for another thread that writes or starts this component, block for long, or exit the JVM.

   Throws if `start` returns nil, if the component is being stopped, if `start` starts the component it is starting,
   or once [[halt!]] or [[suspend!]] has begun, until [[reopen!]] or [[resume!]].
   The component's root must already be installed, usually as nil by [[mutable-component-handle]].

   Options:
   - `:resume` is what [[resume!]] calls in place of `start`, with the stopped value and this component's settings,
     or nil if there are none.
   - `:lazy?` makes [[resume!]] leave the component stopped until its next use.
     It is for a `start` that closes over something a resume can replace, such as the app DB.
   - `:suspend-only?` makes [[halt!]] leave the component running."
  ([handle start stop]
   (ensure-started! handle start stop nil))
  ([handle start stop opts]
   (first (start! handle start stop opts))))

(defn stop!
  "Stop the component behind `handle` if [[start!]] started it, and return true if there was one to stop.
   It is unregistered and its root set back to nil.
   Then the stop function recorded at start is called on the root's last value, which may not be the started one.
   The stop function runs without the component's lock, so it can wait for threads that use the system.
   Any of them that tries to start this component meanwhile gets an exception.
   Leaves alone a component [[start!]] did not start, and any binding of the component on this thread.
   So a call inside a binding still stops the root, which every thread without its own binding uses."
  [handle]
  (let [k       (handle-key handle)
        stopped (mc/without-binding
                 handle
                 (fn []
                   (mc/with-slot-lock handle
                     (when-let [{:keys [stop]} (get @started-components k)]
                       (swap! started-components dissoc k)
                       (swap! stopping conj k)
                       {:stop stop, :value (first (mc/reset-vals! handle nil))}))))]
    (if stopped
      (try
        (when (some? (:value stopped))
          ((:stop stopped) (:value stopped)))
        (some? (:value stopped))
        (finally
          (swap! stopping disj k)))
      false)))

(defn- stop-all!
  "Call [[stop!]] on each of `handles` in order.
   A stop that throws does not prevent the rest.
   Once all have run, throws an ex-info whose `:failures` holds each component key with its exception, and whose
   cause is the first failure, with the others attached to it as suppressed exceptions."
  [handles]
  (let [failures (u/run-each! (map (fn [handle]
                                     (let [k (handle-key handle)]
                                       ;; logged as it happens, so a later stop that outlasts shutdown cannot lose it
                                       [k #(try
                                             (stop! handle)
                                             (catch Throwable e
                                               (log/errorf e "Failed to stop component %s" k)
                                               (throw e)))]))
                                   handles))]
    (when (seq failures)
      (let [cause (second (first failures))]
        ;; so a log of the one exception shows every failure's stack trace; the cause itself is skipped, since two stops
        ;; can throw the same exception and an exception cannot suppress itself
        (doseq [[_ e] (rest failures)
                :when (not (identical? e cause))]
          (.addSuppressed ^Throwable cause e))
        (throw (ex-info "Some components failed to stop"
                        {:failures failures}
                        cause))))))

(defn- dependency-graph
  "The graph of `dependencies`, a map from a component key to the keys of the components it uses.
   Throws if they form a cycle."
  [dependencies]
  (reduce-kv (fn [graph k uses]
               (reduce #(dep/depend %1 k %2) graph uses))
             (dep/graph)
             dependencies))

(defn- stop-order
  "The handles of the components in `running`, which is like [[started-components]], in the order to stop them.
   Each comes before every component it uses in `graph`, directly or through components that are not running.
   Otherwise components come in the reverse of their first-start order, as far as those paths allow."
  [graph running]
  (let [;; where each running component stands in the start order
        position    (zipmap (filter running @start-order) (range))
        ;; the running components and what they use, directly or not; a user that is not running holds nothing back
        relevant    (into (set (keys running)) (dep/transitive-dependencies-set graph (keys running)))
        ;; an object no component key can equal, used by every relevant component, so each is a node even when it
        ;; has no edges
        placeholder (Object.)
        sortable    (reduce (fn [g k]
                              (reduce #(dep/depend %1 k %2)
                                      (dep/depend g k placeholder)
                                      (dep/immediate-dependencies graph k)))
                            (dep/graph)
                            relevant)
        ;; a running component ranks by its start position, standing in for the dependencies nobody declared; anything
        ;; else has nothing to stop, so it ranks above them all and clears as soon as its users have
        rank        #(position % Long/MAX_VALUE)]
    ;; topo-sort lists users after what they use, and among components it is free to order, puts the one with the
    ;; greatest rank last
    (keep #(get-in running [% :handle])
          (reverse (dep/topo-sort #(compare (rank %1) (rank %2)) sortable)))))

(defn- halt-order
  "The handles of the running components [[halt!]] stops, in [[stop-order]]."
  [graph]
  (stop-order graph (into {} (remove (comp :suspend-only? :opts val)) @started-components)))

(defn- check-not-halted [{:keys [closed]}]
  (when (= :halted closed)
    (throw (ex-info "The system has halted, so it cannot be suspended" {}))))

(defn- check-not-in-start [verb]
  (when (some #(= (Thread/currentThread) (:thread %)) (vals (:starting @admissions)))
    (throw (ex-info (format "A component's start cannot %s the system" verb) {}))))

(defn check-can-suspend!
  "Throw if [[suspend!]] would refuse to run: the system has halted, or this is a component's start."
  []
  (check-not-in-start "suspend")
  (check-not-halted @admissions))

(defn suspended?
  "Whether components are refused to start because of a [[suspend!]], from when it begins until a [[resume!]] begins.
  A [[resume!]] that fails suspends the system again."
  []
  (= :suspended (:closed @admissions)))

(defn- close-admission!
  "Refuse every later start, because the system is `reason`, either `:halted` or `:suspended`.
   Throws if it is to be suspended and has halted."
  ([]
   (close-admission! :halted))
  ([reason]
   (swap! admissions (fn [state]
                       (when (= :suspended reason)
                         (check-not-halted state))
                       (assoc state :closed reason)))
   nil))

(defn- starting-keys []
  (set (keys (:starting @admissions))))

(defn- await-starts
  "Wait up to `timeout-ms` for every start in flight to register or fail.
   Returns `:starting`, the keys of those still in flight, and `:interrupted?`, whether an interrupt ended the wait.
   Called after [[close-admission!]], when no more starts can be admitted, so none is missed."
  [timeout-ms]
  ;; polled rather than waited on through each start's slot lock, which has no timed wait
  (try
    (u/poll {:thunk       starting-keys
             :done?       empty?
             :timeout-ms  timeout-ms
             :interval-ms 10})
    {:starting (starting-keys), :interrupted? false}
    (catch InterruptedException _
      {:starting (starting-keys), :interrupted? true})))

(defn- begin-halt!
  "Refuse every later start, then wait up to `start-timeout-ms` for the starts already in flight to register or fail.
   Returns whether an interrupt ended that wait, in which case the interrupt is cleared.
   Throws, before refusing anything, if called from a component's start, whose own start it could not wait for.
   The `reason` for refusing starts is as for [[close-admission!]]."
  ([start-timeout-ms]
   (begin-halt! start-timeout-ms :halted))
  ([start-timeout-ms reason]
   (check-not-in-start (if (= :suspended reason) "suspend" "halt"))
   (close-admission! reason)
   (let [{:keys [starting interrupted?]} (await-starts start-timeout-ms)]
     (when (seq starting)
       (log/warnf "%s while %d components are still starting, which this %s will not stop: %s"
                  (if (= :suspended reason) "Suspending" "Halting")
                  (count starting)
                  (if (= :suspended reason) "suspend" "halt")
                  (pr-str (sort-by str starting))))
     interrupted?)))

(defn- close-and-stop!
  "[[begin-halt!]], then stop the handles `handles-fn` returns."
  [reason start-timeout-ms handles-fn]
  (let [interrupted? (begin-halt! start-timeout-ms reason)
        pending?     (Thread/interrupted)]
    ;; A pending interrupt would make a stop's own waits throw immediately.
    (try
      (stop-all! (handles-fn))
      (finally
        (when (or interrupted? pending?)
          (.interrupt (Thread/currentThread)))))))

(defn halt!
  "Stop every running component [[start!]] started, except the `:suspend-only?` ones.
   The `dependencies` map takes a component key to the keys of the components it uses, and defaults to empty.
   A component stops before everything it uses, directly or through other components, even one that started later.
   Otherwise components stop in the reverse of the order they first started in, as far as the dependencies allow.

   From the moment it begins, every start throws until [[reopen!]], so a stop cannot restart what the halt stopped.
   It first waits up to `:start-timeout-ms` milliseconds, unbounded by default, for the starts already running, holding
   no lock, so it stops those too; one still running after that is logged and left running.
   It does not wait for a stop already running elsewhere, so it can stop what that component uses while that stop runs.
   An interrupt during the wait for starts ends that wait.
   The halt clears any pending interrupt before running stops and restores the interrupt flag afterward.

   Throws before stopping anything if `dependencies` has a cycle, or if called from a component's start.
   Throws after trying every stop if any threw, with each failure under `:failures` of the ex-data."
  ([]
   (halt! {}))
  ([dependencies]
   (halt! dependencies {}))
  ([dependencies {:keys [start-timeout-ms], :or {start-timeout-ms Long/MAX_VALUE}}]
   (let [graph (dependency-graph dependencies)]
     (close-and-stop! :halted start-timeout-ms #(halt-order graph)))))

(defn reopen!
  "Let components start again after [[halt!]], for a REPL that halts the system and starts it again in one JVM.
   After [[suspend!]], call [[resume!]] instead, which this makes throw."
  []
  (swap! admissions assoc :closed nil)
  nil)

(defn- remember-running!
  "Add every running component but the `:lazy?` ones to [[suspended]], and return the handles of all, in [[stop-order]].
   They go after what a failed resume has yet to start, since what it did start came first."
  [graph]
  (let [running @started-components
        handles (stop-order graph running)
        entries (for [handle handles
                      :let   [k                        (handle-key handle)
                              {:keys [opts] :as entry} (get running k)]
                      :when  (not (:lazy? opts))]
                  ;; the value only where a resume reads it, so a stopped component can otherwise be collected
                  (cond-> (assoc entry :key k)
                    (:resume opts) (assoc :value (some-> (mc/root-entry handle) val))))]
    (swap! suspended (fn [{pending :entries}]
                       {:graph   graph
                        :entries (into (vec (remove (comp (set (map :key entries)) :key) pending)) entries)}))
    handles))

(defn- suspend-by! [graph]
  (close-and-stop! :suspended Long/MAX_VALUE #(remember-running! graph)))

(defn suspend!
  "Stop every running component [[start!]] started, until [[resume!]] starts all but the `:lazy?` ones again.
   The `dependencies`, the order, and what happens when a stop throws are as for [[halt!]].
   From the moment it begins, every start throws until [[resume!]].
   It waits for the starts already running, without a limit.
   If a stop throws, the system still counts as suspended.
   Throws before stopping anything if `dependencies` has a cycle, or for what [[check-can-suspend!]] refuses.
   Call this and [[resume!]] from one thread at a time."
  ([]
   (suspend! {}))
  ([dependencies]
   (suspend-by! (dependency-graph dependencies))))

(defn- resume-component!
  [{:keys [handle start stop opts value]} settings]
  (start! handle
          (if-let [resume (:resume opts)]
            #(resume value settings)
            start)
          stop
          opts))

(defn resume!
  "Start what [[suspend!]] stopped, in the reverse of the order it stopped, and let components start again.
   The `settings` map takes a component key to what that component's `:resume` function gets as its settings.
   A component without a `:resume` function starts as it first did, and a `:lazy?` one stays stopped.

   If a start throws, everything running is stopped, so the system is suspended as before and can be resumed again.
   Then throws an ex-info whose `:component` is the key of the one that failed.
   Throws before starting anything if the system is not suspended, or if a key of `settings` is not that of a
   suspended component with a `:resume` function."
  ([]
   (resume! {}))
  ([settings]
   (when-not (suspended?)
     (throw (ex-info "The system is not suspended" {})))
   (when-let [unread (seq (remove (into #{} (comp (filter (comp :resume :opts)) (map :key))
                                        (:entries @suspended))
                                  (keys settings)))]
     (let [ks (vec (sort-by str unread))]
       (throw (ex-info (str "No suspended component takes these settings: " (pr-str ks)) {:components ks}))))
   (reopen!)
   ;; the roots are what was suspended, whatever this thread has bound
   (clojure.core/binding [*bound-boxes* {}]
     (while (seq (:entries @suspended))
       (let [{k :key, :as entry} (peek (:entries @suspended))]
         (try
           (resume-component! entry (get settings k))
           (catch Throwable e
             (let [^Throwable failure (ex-info (str "Failed to resume component: " k) {:component k} e)]
               (try
                 (suspend-by! (:graph @suspended))
                 (catch Throwable stop-e
                   (.addSuppressed failure stop-e)))
               (throw failure))))
         (swap! suspended update :entries pop))))
   nil))
