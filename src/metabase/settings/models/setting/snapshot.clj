(ns metabase.settings.models.setting.snapshot
  "The stored values that a grouped read uses on this thread."
  (:require
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]))

(set! *warn-on-reflection* true)

(def ^:private snapshot
  (system/mutable-component-handle ::snapshot (constantly nil)))

(defn current-snapshot
  "Stored strings by setting name for this grouped read, or nil outside one."
  []
  @snapshot)

(defn do-with-snapshot
  "Calls `thunk` with the stored values read on this thread, and the threads that inherit its bindings, coming from
  `new-snapshot`. See [[current-snapshot]]."
  [new-snapshot thunk]
  ;; Only a grouped read binds this, for its own thread and the futures it starts, which keep it until they end.
  #_{:clj-kondo/ignore [:discouraged-var]}
  (mc/with-bindings* {snapshot new-snapshot} thunk))
