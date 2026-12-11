(ns metabase.api.macros.worktrees
  "The `:default-worktree-only` of `defendpoint` metadata, for an endpoint that changes what every remote sync worktree
  shares: only the default worktree can then make the request."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.util.i18n :refer [tru]]))

(defn enforce-default-only
  "Ring middleware that refuses a request in a remote sync worktree other than the default one with a 400."
  [handler]
  (fn [request respond raise]
    (if-let [refusal (try
                       (mdb/check-default-worktree (tru "This can only be done in the default worktree."))
                       nil
                       (catch clojure.lang.ExceptionInfo e
                         e))]
      (raise refusal)
      (handler request respond raise))))
