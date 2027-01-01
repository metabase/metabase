(ns metabase-enterprise.http-request.schema
  "Malli schemas for the http-request module."
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::origin
  "An origin, `scheme://host[:port]`, with scheme http or https and no path."
  [:re {:error/message "must be an origin, scheme://host[:port], with scheme http or https and no path"}
   #"(?i)\Ahttps?://[^/\s:?#@]+(?::\d{1,5})?\z"])
