(ns metabase-enterprise.http-request.init
  "Load the namespaces that register things as a side effect on system launch."
  (:require
   [metabase-enterprise.http-request.models :as models]
   [metabase-enterprise.http-request.settings]
   [metabase.startup.core :as startup]))

(defmethod startup/def-startup-logic! ::sync-builtin-services
  [_]
  (models/sync-builtin-services-of-every-worktree!))
