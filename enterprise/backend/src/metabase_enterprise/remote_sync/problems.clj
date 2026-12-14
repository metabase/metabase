(ns metabase-enterprise.remote-sync.problems
  "The problems of the files an import refuses, and the keys of the files it ignores, each a map with the `:path` of
  its file in the repository (see [[metabase.serialization.problems]]), carried by the error of the import to the
  outcome of its task."
  (:require
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn import-failed
  "The error of an import that `problems` stop, with `message` for people, the `ignored-keys` of the files it read,
  and `cause`."
  ([message problems ignored-keys]
   (import-failed message problems ignored-keys nil))
  ([message problems ignored-keys cause]
   (ex-info message {::problems (vec problems) ::ignored-keys (vec ignored-keys)} cause)))

(defn outcome
  "The outcome of the task that the error `e` stops: `import-failed` with the problems and ignored keys of the
  [[import-failed]] error among its causes, or nil when none is."
  [e]
  (when-let [{::keys [problems ignored-keys]} (u/seek ::problems (map ex-data (take-while some? (iterate ex-cause e))))]
    (cond-> {:kind "import-failed" :problems problems}
      (seq ignored-keys) (assoc :ignored_keys ignored-keys))))
