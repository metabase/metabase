(ns metabase-enterprise.sandbox.init
  (:require
   [metabase-enterprise.sandbox.downgrade]
   [metabase-enterprise.sandbox.models.sandbox]
   [metabase-enterprise.sandbox.task.sweep-sandbox-questions]
   [metabase-enterprise.sandbox.upgrade :as sandbox.upgrade]
   [metabase.startup.core :as startup]))

(defmethod startup/def-startup-logic! ::ConvertCardSandboxes [_]
  (sandbox.upgrade/convert-card-sandboxes!))
