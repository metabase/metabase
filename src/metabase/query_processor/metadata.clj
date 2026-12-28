(ns metabase.query-processor.metadata
  "Code related to calculating result metadata for a query (hopefully) without running it. This can always be done for
  MBQL queries; for native queries we use the driver implementation of
  [[metabase.driver/query-result-metadata]], which hopefully can calculate metadata without running the query. If
  that's not possible, our fallback `:default` implementation adds the equivalent of `LIMIT 1` to query and runs it."
  (:refer-clojure :exclude [mapv not-empty select-keys])
  (:require
   [clojure.set :as set]
   [metabase.analyze.core :as analyze]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.query-processor.util :as qp.util]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf :refer [mapv not-empty select-keys]]))

(mu/defn- metadata-from-preprocessing :- [:maybe [:sequential :map]]
  "For MBQL queries or native queries with result metadata attached to them already we can infer the columns just by
  preprocessing the query/looking at the last stage of the query."
  [query :- ::qp.schema/any-query]
  (not-empty (u/ignore-exceptions (qp.preprocess/query->expected-cols query))))

(mu/defn- query-with-limit-1 :- :map
  [query :- ::qp.schema/any-query]
  ;; for purposes of calculating the actual Fields & types returned by this query we really only need the first
  ;; row in the results
  (let [query (-> query
                  (assoc-in [:constraints :max-results] 1)
                  (assoc-in [:constraints :max-results-bare-rows] 1))]
    ;; need add the constraints above before calculating hash because those affect the hash
    ;;
    ;; (normally middleware takes care of calculating query hashes for 'userland' queries but this is not
    ;; technically a userland query -- we don't want to save a QueryExecution -- so we need to add `executed-by`
    ;; and `query-hash` ourselves so the remark gets added)
    (assoc-in query [:info :query-hash] (qp.util/query-hash query))))

(mu/defn- result-metadata-rff :- ::qp.schema/rff
  [metadata :- ::qp.schema/metadata]
  (let [cols (:cols metadata)]
    (fn rf
      ([]
       (reduced cols))
      ([cols]
       (unreduced cols))
      ;; we should never get to this iteration since we should be quitting right away rather than reducing any rows, but
      ;; it's here just in case to be safe.
      ([cols _row]
       (ensure-reduced cols)))))

(mu/defmethod driver/query-result-metadata :default :- [:sequential :map]
  [_driver :- :keyword
   query   :- ::qp.schema/any-query]
  (let [query' (query-with-limit-1 query)]
    (try
      (qp/process-query query' result-metadata-rff)
      (catch Throwable e
        (if (qp.error-type/missing-required-parameter? e)
          (log/debugf "Not running query to determine Card result metadata: %s" (ex-message e))
          (log/errorf "Error running query to determine Card result metadata: %s" (ex-message e)))
        []))))

(mu/defn- with-replacement-tables :- ::lib.schema/query
  "`query` as a native query of its compiled form that reads the tables which replace others in the current worktree.
  A driver that describes a query without running it would otherwise describe the original tables."
  [query :- ::qp.schema/any-query]
  (let [preprocessed (qp.preprocess/preprocess query)
        stage        (-> (qp.compile/compile-preprocessed preprocessed)
                         (set/rename-keys {:query :native})
                         (update :native #(remote-sync/remap-sql (:database preprocessed) %))
                         (assoc :lib/type :mbql.stage/native))]
    (assoc preprocessed :stages [stage])))

(mu/defn- metadata-from-driver :- [:sequential :map]
  "Get metadata from the driver's implementation of [[metabase.driver/query-result-metadata]]. For JDBC-based drivers
  this returns metadata without actually running queries; the default implementation will run the query with `LIMIT 1`
  to get results."
  [query           :- ::qp.schema/any-query
   current-user-id :- [:maybe ::lib.schema.id/user]]
  (let [query    (cond-> query
                   current-user-id (assoc-in [:info :executed-by] current-user-id))
        driver   (driver.u/database->driver (:database query))
        ;; like a query that fails in the default method of the driver, one that can't be pointed at the replacement
        ;; tables has no metadata
        replaced (try
                   (cond-> query
                     (remote-sync/remapped-tables (:database query)) with-replacement-tables)
                   (catch Throwable e
                     (log/errorf "Error reading the replacement tables to determine Card result metadata: %s"
                                 (ex-message e))
                     nil))]
    (if replaced
      (driver/query-result-metadata driver replaced)
      [])))

(mu/defn- add-extra-column-metadata :- :map
  [col           :- [:or ::lib.schema.metadata/column :metabase.legacy-mbql.schema/legacy-column-metadata]
   legacy-or-lib :- [:enum ::legacy ::lib]]
  (let [display-name-key (case legacy-or-lib
                           ::legacy :display_name
                           ::lib    :display-name)
        semantic-type-key (case legacy-or-lib
                            ::legacy :semantic_type
                            ::lib    :semantic-type)]
    (letfn [(ensure-display-name [col]
              (cond-> col
                ;; I'm trying to disable nice display name humanization because it breads like 100 Cypress tests and I
                ;; can't be bothered to go in and fix all of them even if this is objectively a better display name.
                ;; Seeing if this fixes things. -- Cam
                (not (display-name-key col))
                (assoc display-name-key (:name col) #_(u.humanization/name->human-readable-name :simple (:name col)))))
            (infer-semantic-type-by-name [col]
              (let [legacy-col    (cond-> col
                                    (= legacy-or-lib ::lib)
                                    (perf/update-keys u/->snake_case_en))
                    semantic-type (analyze/infer-semantic-type-by-name (select-keys legacy-col [:name :base_type :semantic_type]))]
                (merge col
                       (when semantic-type
                         {semantic-type-key semantic-type}))))]
      (-> col
          ensure-display-name
          infer-semantic-type-by-name))))

(mu/defn- result-metadata* :- [:sequential :map]
  [query           :- ::qp.schema/any-query
   current-user-id :- [:maybe ::lib.schema.id/user]]
  (or (metadata-from-preprocessing query)
      (metadata-from-driver query current-user-id)))

(mu/defn result-metadata :- [:sequential ::lib.schema.metadata/column]
  "Get result metadata for a query, hopefully without actually having to run the query itself. For MBQL queries we can
  usually calculate result metadata based on what's returned by the final stage of the query. For native queries we
  call [[metabase.driver/native-query-result-metadata]], which defaults to actually running the query with a the
  equivalent of `LIMIT 1`, but some drivers such as `:sql-jdbc` offer optimized implementations that don't actually need
  to run the query. In this case, `current-user-id` is used so we can associate that information with the query that is
  run.

  Returns columns as Lib-style `kebab-case` column metadata; for legacy metadata you can use [[legacy-result-metadata]]
  instead."
  ([query :- ::qp.schema/any-query]
   (result-metadata query nil))

  ([query           :- ::qp.schema/any-query
    current-user-id :- [:maybe ::lib.schema.id/user]]
   (mapv
    (fn [col]
      (-> col
          (lib-be/instance->metadata :metadata/column)
          (add-extra-column-metadata ::lib)))
    (result-metadata* query current-user-id))))

(mu/defn- ensure-legacy :- ::qp.schema/result-metadata.column
  {:deprecated "0.57.0"}
  [col :- ::lib.schema.metadata/lib-or-legacy-column]
  (letfn [(ensure-field-ref [col]
            ;; HACK for backward compatibility with FE stuff -- ideally we would be able to remove this entirely but
            ;; if we do some e2e tests fail that I don't really have the energy to spend all day debugging -- Cam
            (cond-> col
              (not (:field_ref col)) (assoc :field_ref [:field (:name col) {:base-type (or (:base_type col) :type/*)}])))]
    (-> col
        lib/lib-metadata-column->legacy-metadata-column
        (add-extra-column-metadata ::legacy)
        ensure-field-ref
        (->> (lib/normalize ::qp.schema/result-metadata.column)))))

(mu/defn legacy-result-metadata :- [:maybe ::qp.schema/result-metadata.columns]
  "Like [[result-metadata]], but return metadata in legacy format rather than Lib format. This should be considered
  deprecated, as we're working on moving towards using Lib-style metadata everywhere; avoid new usages of this function
  if possible, and prefer [[result-metadata]] instead.

  Note: it is preferable to use [[metabase.lib.core/lib-metadata-column->legacy-metadata-column]] directly if you really
  need to do this sort of conversion."
  {:deprecated "0.51.0"}
  [query           :- ::qp.schema/any-query
   current-user-id :- [:maybe ::lib.schema.id/user]]
  (mapv
   ;; deprecated fn delegating to its deprecated private helper; both leave together
   #_{:clj-kondo/ignore [:deprecated-var]}
   ensure-legacy
   (result-metadata* query current-user-id)))
