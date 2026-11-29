(ns metabase-enterprise.conformance-sync.init
  "Loads the namespaces of conformance-aware sync that register `defenterprise` implementations and routes."
  (:require
   [metabase-enterprise.conformance-sync.api]
   [metabase-enterprise.conformance-sync.core]))
