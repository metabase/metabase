(ns metabase.settings.models.setting.snapshot
  "The stored values that a grouped read uses on this thread."
  (:require
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]))

(set! *warn-on-reflection* true)

(def ^:private snapshot
  (system/mutable-component-handle ::snapshot (constantly nil)))

(defn current-snapshot
  "The snapshot of this thread's grouped read, or nil outside one. A map of:

  - `:values`, the stored strings by setting name
  - `:from-db?`, whether they were read from the app DB for this grouped read, rather than taken from the cache"
  []
  @snapshot)

(defn do-with-snapshot
  "Calls `thunk` with the stored values read on this thread, and the threads that inherit its bindings, coming from
  `new-snapshot`. See [[current-snapshot]]."
  [new-snapshot thunk]
  ;; Production code, but the binding ends with the grouped read.
  #_{:clj-kondo/ignore [:discouraged-var]}
  (mc/with-bindings* {snapshot new-snapshot} thunk))
