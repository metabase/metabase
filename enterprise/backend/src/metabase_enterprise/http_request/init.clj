(ns metabase-enterprise.http-request.init
  "Load the namespaces that register things as a side effect on system launch."
  (:require
   [metabase-enterprise.http-request.models.env]
   [metabase-enterprise.http-request.models.secret]
   [metabase-enterprise.http-request.settings]))
