(ns metabase-enterprise.http-request.usages
  "What the HTTP actions use of the services: how many name each, and which use each name of its secrets and
  variables.")

(defmulti usages
  "What the HTTP actions of the worktree this thread works in, archived ones left out, use of each service, but for the
  actions with `excluded-ids`, which are about to be deleted: `{service-eid {:action-count n :secrets {name [{:id
  :name}]} :variables {name [...]}}}`, how many name the service, and those that use each name of its secrets and
  variables. The API lists from it the names that are used and that no row has, and the actions that use each stored
  row. The http-actions module, which this one can't require, implements it for `:actions`; until then nothing uses
  the services."
  {:arglists '([excluded-ids])}
  (constantly :actions))

(defmethod usages :default
  [_excluded-ids]
  {})
