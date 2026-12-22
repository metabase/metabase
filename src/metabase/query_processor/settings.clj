(ns metabase.query-processor.settings
  (:require
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru]]))

(defsetting enable-pivoted-exports
  (deferred-tru "Enable pivoted exports and pivoted subscriptions")
  :type       :boolean
  :default    true
  :export?    true
  :visibility :authenticated
  :audit      :getter)

(defsetting use-native-pivot-tables
  "When enabled, run pivot queries as a single native GROUPING SETS query on drivers that support it, instead of running one query per breakout combination."
  :type       :boolean
  :default    false
  :export?    false
  :visibility :internal
  ;; Lazy resolve to avoid a load-time cycle: pivot.metrics requires qp.settings.
  :on-change  (fn [_old new]
                (when-let [updater (requiring-resolve 'metabase.query-processor.pivot.metrics/update-setting-gauge!)]
                  (updater (= "true" new)))))

;;; the default values for the next two settings live in [[metabase.query-processor.middleware.constraints]] instead of
;;; as setting `:default`s... there is some sort of reason for this but I don't understand it -- Cam

(defsetting unaggregated-query-row-limit
  (deferred-tru "Maximum number of rows to return specifically on :rows type queries via the API.")
  :visibility     :authenticated
  :export?        true
  :type           :integer
  :database-local :allowed
  :audit          :getter
  :doc            (str "Must be less than 1048575, and less than the number configured in MB_AGGREGATED_QUERY_ROW_LIMIT."
                       " See also MB_AGGREGATED_QUERY_ROW_LIMIT."))

(defsetting aggregated-query-row-limit
  (deferred-tru "Maximum number of rows to return for aggregated queries via the API.")
  :visibility     :authenticated
  :export?        true
  :type           :integer
  :database-local :allowed
  :audit          :getter
  :doc            "Must be less than 1048575. See also MB_UNAGGREGATED_QUERY_ROW_LIMIT.")

(defsetting pivot-max-result-rows
  (deferred-tru (str "Maximum number of rows a pivot query can return. "
                     "Overrides MB_AGGREGATED_QUERY_ROW_LIMIT for pivot queries."))
  :visibility     :authenticated
  :export?        true
  :type           :integer
  :default        200000
  :database-local :allowed
  :audit          :getter
  :doc            (str "Applies to pivot queries only. When MB_USE_NATIVE_PIVOT_TABLES is on and the "
                       "driver supports native pivots, this is a hard cap on the number of rows a "
                       "pivot query returns. Otherwise it only approximates the cap, and larger "
                       "pivots can exceed it. Must be less than 1048575."))

(defsetting product-analysis-max-result-rows
  (deferred-tru (str "Maximum number of rows a product analysis can return. "
                     "Overrides MB_AGGREGATED_QUERY_ROW_LIMIT for product analyses."))
  :visibility     :admin
  :export?        true
  :type           :integer
  :default        200000
  :database-local :allowed
  :audit          :getter
  :doc            (str "Applies to the results of product analyses, such as Cohorts, and not to the lists of people "
                       "that drilling into a result shows. Each row of an analysis's result is one cell, so the "
                       "results need more rows than other aggregated queries. Must be less than 1048575."))

(defsetting attachment-row-limit
  "Row limit in file attachments excluding the header."
  :visibility :internal
  :export?    true
  :type       :positive-integer)

;;; TODO (Cam 8/19/25) -- Make this a function backed by a dynamic variable so we can override it in tests without
;;; `with-redefs` but also let the imported var in the driver API pick up changes.
(def absolute-max-results
  "Maximum number of rows the QP should ever return.

  This is coming directly from the max rows allowed by Excel for now ...
  https://support.office.com/en-nz/article/Excel-specifications-and-limits-1672b34d-7043-467e-8e27-269d656771c3

  This is actually one less than the number of rows allowed by Excel, since we have a header row. See #13585 for more
  details."
  1048575)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^:private *minimum-download-row-limit*
  "Minimum download row limit. Using dynamic so we can rebind in tests"
  absolute-max-results)

(defsetting download-row-limit
  "Row limit in file exports excluding the header. Enforces 1048575 excluding header as minimum. xlsx downloads are inherently limited to 1048575 rows even if this limit is higher."
  :visibility :internal
  :export?    true
  :type       :positive-integer
  :getter     (fn []
                (let [limit (setting/get-value-of-type :positive-integer :download-row-limit)]
                  (if (nil? limit)
                    limit
                    (max limit *minimum-download-row-limit*)))))

(defsetting csv-field-separator
  (deferred-tru "Character to use as field separator in CSV exports. Defaults to comma (,). Common alternatives include semicolon (;) for European locales and tab (\\t).")
  :type       :string
  :default    ","
  :visibility :public
  :export?    true
  :encryption :no
  :audit      :getter)
