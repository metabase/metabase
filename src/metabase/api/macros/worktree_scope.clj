(ns metabase.api.macros.worktree-scope
  "The `:worktree-scope` of `defendpoint` metadata: which remote sync worktrees can make a request. `:main` lets only the
  default worktree, the main app, make it, for an endpoint that changes what every worktree shares. `:any` lets every
  worktree make it."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.util.i18n :refer [tru]]))

(defn enforce-main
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
