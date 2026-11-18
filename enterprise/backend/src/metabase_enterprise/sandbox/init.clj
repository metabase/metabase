(ns metabase-enterprise.sandbox.init
  (:require
   [metabase-enterprise.sandbox.conversion :as conversion]
   [metabase-enterprise.sandbox.models.sandbox]
   [metabase.startup.core :as startup]))

(defmethod startup/def-startup-logic! ::ConvertCardSandboxes [_]
  (conversion/convert-card-sandboxes!))
