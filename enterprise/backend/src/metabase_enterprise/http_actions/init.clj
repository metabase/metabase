(ns metabase-enterprise.http-actions.init
  "Load the namespaces that register things as a side effect on system launch."
  (:require
   [metabase-enterprise.http-actions.cache]
   [metabase-enterprise.http-actions.events]
   [metabase-enterprise.http-actions.resolve]))
