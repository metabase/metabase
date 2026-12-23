(ns metabase.xrays.core
  "API namespace for X-Ray related stuff."
  (:require
   [medley.core :as m]
   [metabase.models.interface :as mi]
   [metabase.warehouse-schema.table :as schema.table]
   [metabase.xrays.api.automagic-dashboards]
   [metabase.xrays.automagic-dashboards.populate]
   [metabase.xrays.automagic-dashboards.util]
   [metabase.xrays.related :as xrays.related]
   [potemkin :as p]))

(comment
  metabase.xrays.api.automagic-dashboards/keep-me
  metabase.xrays.automagic-dashboards.populate/keep-me
  metabase.xrays.automagic-dashboards.util/keep-me
  metabase.xrays.related/keep-me)

(p/import-vars
 [metabase.xrays.api.automagic-dashboards
  adhoc-query-read-check]
 [metabase.xrays.automagic-dashboards.populate
  get-or-create-container-collection]
 [metabase.xrays.automagic-dashboards.util
  encode-base64-json])

(defn- redact-related-tables
  "Redact required-filter fields on every `:model/Table` in a `related` response map in one batched pass."
  [related-map]
  (let [table? #(mi/instance-of? :model/Table %)
        tables (into []
                     (mapcat (fn [v]
                               (cond
                                 (table? v)      [v]
                                 (sequential? v) (filter table? v))))
                     (vals related-map))]
    (if (empty? tables)
      related-map
      (let [by-id (m/index-by :id (schema.table/redact-required-filters (vals (m/index-by :id tables))))]
        (update-vals related-map
                     (fn [v]
                       (cond
                         (table? v)      (get by-id (:id v) v)
                         (sequential? v) (mapv #(if (table? %) (get by-id (:id %) %) %) v)
                         :else           v)))))))

(defn related
  "The related entities of `entity`, with hidden or sandboxed required filters redacted on returned Tables."
  [entity]
  (redact-related-tables (xrays.related/related entity)))
