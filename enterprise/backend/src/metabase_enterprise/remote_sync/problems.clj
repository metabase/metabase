(ns metabase-enterprise.remote-sync.problems
  "The problems of the files an import refuses, each a map with the `:path` of its file in the repository (see
  [[metabase.serialization.problems]]), carried by the error of the import to the outcome of its task."
  (:require
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn import-failed
  "The error of an import that `problems` stop, with `message` for people, and `cause`."
  ([message problems]
   (import-failed message problems nil))
  ([message problems cause]
   (ex-info message {::problems (vec problems)} cause)))

(defn outcome
  "The outcome of the task that the error `e` stops: `import-failed` with the problems of the [[import-failed]] error
  among its causes, or nil when none is."
  [e]
  (when-let [{::keys [problems]} (u/seek ::problems (map ex-data (take-while some? (iterate ex-cause e))))]
    {:kind "import-failed" :problems problems}))
