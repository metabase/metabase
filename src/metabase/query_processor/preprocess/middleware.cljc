(ns metabase.query-processor.preprocess.middleware
  "The preprocessing middleware of the query processor, in the order it runs: [[middleware]] is all of it, and
  [[portable-middleware]] is the part that ClojureScript has too.

  [[metabase.query-processor.preprocess]] runs the first, and [[metabase.query-processor.lite]] the second."
  (:require
   #?@(:clj
       ([metabase.query-processor.middleware.add-default-temporal-unit :as qp.add-default-temporal-unit]
        [metabase.query-processor.middleware.add-remaps :as qp.add-remaps]
        [metabase.query-processor.middleware.auto-bucket-datetimes :as qp.auto-bucket-datetimes]
        [metabase.query-processor.middleware.binning :as binning]
        [metabase.query-processor.middleware.constraints :as qp.constraints]
        [metabase.query-processor.middleware.cumulative-aggregations :as qp.cumulative-aggregations]
        [metabase.query-processor.middleware.enterprise :as qp.middleware.enterprise]
        [metabase.query-processor.middleware.expand-macros :as expand-macros]
        [metabase.query-processor.middleware.fetch-source-query :as fetch-source-query]
        [metabase.query-processor.middleware.fix-bad-field-id-refs :as fix-bad-field-id-refs]
        [metabase.query-processor.middleware.measures :as measures]
        [metabase.query-processor.middleware.metrics :as metrics]
        [metabase.query-processor.middleware.nest-for-pivot :as nest-for-pivot]
        [metabase.query-processor.middleware.optimize-temporal-filters :as optimize-temporal-clauses]
        [metabase.query-processor.middleware.parameters :as parameters]
        [metabase.query-processor.middleware.permissions.preprocess :as qp.perms.preprocess]
        [metabase.query-processor.middleware.persistence :as qp.persistence]
        [metabase.query-processor.middleware.prefetch-metadata :as prefetch-metadata]
        [metabase.query-processor.middleware.reconcile-breakout-and-order-by-bucketing :as reconcile-bucketing]
        [metabase.query-processor.middleware.remove-inactive-field-refs :as qp.remove-inactive-field-refs]
        [metabase.query-processor.middleware.resolve-fields :as qp.resolve-fields]
        [metabase.query-processor.middleware.resolve-referenced :as qp.resolve-referenced]
        [metabase.query-processor.middleware.validate-temporal-bucketing :as validate-temporal-bucketing]))
   [metabase.query-processor.middleware.add-implicit-clauses :as qp.add-implicit-clauses]
   [metabase.query-processor.middleware.add-implicit-joins :as qp.add-implicit-joins]
   [metabase.query-processor.middleware.auto-parse-filter-values :as auto-parse-filter-values]
   [metabase.query-processor.middleware.check-features :as check-features]
   [metabase.query-processor.middleware.desugar :as desugar]
   [metabase.query-processor.middleware.drop-fields-in-summaries :as drop-fields-in-summaries]
   [metabase.query-processor.middleware.expand-aggregations :as expand-aggregations]
   [metabase.query-processor.middleware.limit :as limit]
   [metabase.query-processor.middleware.normalize-query :as normalize]
   [metabase.query-processor.middleware.resolve-joins :as resolve-joins]
   [metabase.query-processor.middleware.resolve-source-table :as qp.resolve-source-table]
   [metabase.query-processor.middleware.validate :as validate]
   [metabase.query-processor.middleware.wrap-value-literals :as qp.wrap-value-literals]))

(def ^:private middleware-in-order
  "Every preprocessing middleware, in the order it runs. An element is a middleware that both platforms have, or a
  vector of middleware that only the JVM has, which has to be inside a `:clj` reader conditional: ClojureScript cannot
  load the namespaces of that middleware.

  To make a middleware portable, convert its namespace to `.cljc` and take it out of its vector."
  ;; ↓↓↓ PRE-PROCESSING ↓↓↓ happens from TOP TO BOTTOM
  [#'normalize/normalize-preprocessing-middleware
   #?(:clj [#'qp.perms.preprocess/remove-internal-keys
            #'qp.perms.preprocess/record-referenced-card-ids
            #'qp.constraints/maybe-add-default-userland-constraints])
   #'validate/validate-query
   #?(:clj [#'prefetch-metadata/prefetch-metadata
            #'fetch-source-query/resolve-source-cards])
   #'drop-fields-in-summaries/drop-fields-in-summaries
   #'expand-aggregations/expand-aggregations
   #?(:clj [#'metrics/adjust
            #'measures/adjust
            #'expand-macros/expand-macros
            #'nest-for-pivot/nest-for-pivot
            #'qp.resolve-referenced/resolve-referenced-card-resources
            #'parameters/substitute-parameters])
   #'qp.resolve-source-table/resolve-source-tables
   #?(:clj [#'qp.auto-bucket-datetimes/auto-bucket-datetimes
            #'reconcile-bucketing/reconcile-breakout-and-order-by-bucketing
            #'qp.middleware.enterprise/apply-impersonation
            #'qp.middleware.enterprise/attach-destination-db-middleware])
   ;; run before `apply-sandboxing` so its `::original-metadata` snapshot sees the outer stage's `:fields`
   ;; and picks up model-level column overrides (display_name, semantic_type). #79060
   #'qp.add-implicit-clauses/add-implicit-clauses
   ;; the second run is for what sandboxing changed, so it is not needed without sandboxing. #61398
   #?(:clj [#'qp.middleware.enterprise/apply-sandboxing
            #'qp.add-implicit-clauses/add-implicit-clauses])
   ;; this needs to be done twice, once before adding remaps (since we want to add remaps inside joins) and then again
   ;; after adding any implicit joins. Implicit joins do not need to get remaps since we only use them for fetching
   ;; specific columns.
   #'resolve-joins/resolve-joins
   #?(:clj [#'qp.add-remaps/add-remapped-columns
            #'qp.resolve-fields/resolve-fields
            #'binning/update-binning-strategy])
   #'desugar/desugar
   #?(:clj [#'qp.add-default-temporal-unit/add-default-temporal-unit])
   #'qp.add-implicit-joins/add-implicit-joins
   #'resolve-joins/resolve-joins
   ;; rerun add-implicit-clauseds to add implicit fields clauses to implicit joins #67002
   #'qp.add-implicit-clauses/add-implicit-clauses
   #?(:clj [#'fix-bad-field-id-refs/fix-bad-field-id-refs
            #'qp.remove-inactive-field-refs/remove-inactive-field-refs
            ;; yes, this is called a second time, because we need to handle any joins that got added
            #'qp.middleware.enterprise/apply-sandboxing
            #'qp.persistence/substitute-persisted-query
            #'qp.cumulative-aggregations/rewrite-cumulative-aggregations])
   #'qp.wrap-value-literals/wrap-value-literals
   #'auto-parse-filter-values/auto-parse-filter-values
   #?(:clj [#'validate-temporal-bucketing/validate-temporal-bucketing
            #'optimize-temporal-clauses/optimize-temporal-clauses])
   #'limit/add-default-limit
   #?(:clj [#'qp.middleware.enterprise/apply-download-limit
            #'qp.middleware.enterprise/apply-workspace-remapping])
   #'check-features/check-features])

(def middleware
  "Pre-processing middleware, in the order it runs. Has the form

    (f query) -> query

  All of these middlewares assume MBQL 5. On the JVM this is every middleware. In ClojureScript it is
  [[portable-middleware]]."
  (into []
        (mapcat (fn [middleware-or-jvm-only-middleware]
                  (if (vector? middleware-or-jvm-only-middleware)
                    middleware-or-jvm-only-middleware
                    [middleware-or-jvm-only-middleware])))
        middleware-in-order))

(def portable-middleware
  "The middleware of [[middleware]] that ClojureScript has too, in the order it runs. It is the same list on both
  platforms."
  (into [] (remove vector?) middleware-in-order))
