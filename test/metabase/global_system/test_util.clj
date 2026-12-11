(ns metabase.global-system.test-util
  (:require
   [mb.hawk.parallel]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defonce ^:private root-lock (Object.))

(defn- at-root-locked
  "Call `f` with this thread's binding of the component removed and its root slot locked."
  [handle f]
  (mc/without-binding handle (fn [] (mc/with-slot-lock handle (f)))))

;; Calls are serialized because two overlapping save/restore pairs would leave the second caller's value installed as
;; the "original" root once both finish. The save and the restore each hold the component's slot lock, so neither
;; lands inside a [[mc/with-slot-lock]] section, but the body does not, since its worker threads may write the root.
(defn do-with-root
  "Install `value` as the root of the component behind `handle` for the extent of `thunk`, then restore the root it
  replaced, or remove the root if there was none.
  Restore its lifecycle registration too, if the test starts or stops this component.
  Unlike a binding, the root is seen by threads that do not inherit this thread's bindings, such as Quartz workers
  and the threads serving `mt/client`, so this fails a `^:parallel` test.
  A thread that binds the component keeps reading its binding.
  Calls are serialized against each other."
  [handle value thunk]
  (mb.hawk.parallel/assert-test-is-not-parallel "with-root")
  (locking root-lock
    (let [k         (mc/component-key handle)
          started   @#'system/started-components
          [before registration] (at-root-locked handle
                                                #(u/prog1 [(mc/root-entry handle) (get @started k)]
                                                   (mc/alter-root handle value)))]
      (try
        (thunk)
        (finally
          (at-root-locked handle
                          #(do
                             (if registration
                               (swap! started assoc k registration)
                               (swap! started dissoc k))
                             (if before
                               (mc/alter-root handle (val before))
                               (mc/remove-root handle)))))))))

(defmacro with-root
  "Run `body` with `value` installed as the root of the component behind `handle`. See [[do-with-root]]."
  {:style/indent [:defn]}
  [handle value & body]
  `(do-with-root ~handle ~value (^:once fn* [] ~@body)))

(defn halt-order
  "The handles of the running components, in the order a halt with no dependencies would stop them."
  []
  (#'system/halt-order (#'system/dependency-graph {})))

(defn halts?
  "Whether a halt of the global system would stop the component behind `handle` now."
  [handle]
  ;; by key, since a namespace reload makes a new handle for a component the system registered under the old one
  (boolean (some #{(mc/component-key handle)} (map mc/component-key (halt-order)))))
