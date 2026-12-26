(ns hooks.metabase.toucan.proven-write
  "Report as `:metabase/unproven-write` a `metabase.util.recognitum/with-unproven-write` form whose reason is not a
  literal string, and one in a production namespace outside the config's `:opening-namespaces` set."
  (:require
   [clj-kondo.hooks-api :as hooks]
   [hooks.metabase.toucan.db-ns :as db-ns]))

(defn unproven-write-opening
  "Report a `metabase.util.recognitum/with-unproven-write` form whose reason is not a literal string, and one in
  production code outside the config's `:opening-namespaces`."
  [{:keys [node config ns filename]}]
  (let [[head _models reason] (:children node)]
    (when-not (and reason (string? (hooks/sexpr reason)))
      (hooks/reg-finding!
       (assoc (meta (or reason node))
              :message "`with-unproven-write` takes the reason for the exception as a literal string"
              :type :metabase/unproven-write)))
    (when-not (or (contains? (set (get-in config [:linters :metabase/unproven-write :opening-namespaces])) ns)
                  (db-ns/test-file? filename))
      (hooks/reg-finding!
       (assoc (meta head)
              :message (format "%s may not open proven models with `with-unproven-write`: call a write function of the model with a sealed value, or add the namespace to `:opening-namespaces` of `:metabase/unproven-write` in the linter's config"
                               ns)
              :type :metabase/unproven-write)))))
