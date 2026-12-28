(ns metabase.lib-be.models.transforms
  (:refer-clojure :exclude [empty?])
  (:require
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.legacy-mbql.normalize :as mbql.normalize]
   [metabase.lib-be.metadata.bootstrap :as lib-be.bootstrap]
   [metabase.lib-be.metadata.jvm :as lib.metadata.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.lib.util :as lib.util]
   [metabase.models.interface :as mi]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [empty?]]))

(set! *warn-on-reflection* true)

(defn- normalize-mbql
  [query]
  (case (when (map? query) (lib/normalized-query-type query))
    :mbql/query      (lib.schema.common/normalize-map-no-kebab-case query)
    (:query :native) (mbql.normalize/normalize query)
    (lib.schema.common/normalize-map-no-kebab-case query)))

(mu/defn normalize-query :- [:maybe
                             [:multi {:dispatch (comp boolean empty?)}
                              [true  [:= {:description "empty map"} {}]]
                              [false ::lib.schema/query]]]
  "Normalize an MBQL `query` to MBQL 5 and attach a metadata provider."
  ([query :- [:maybe :metabase.lib.util/query-like]]
   (normalize-query nil query))

  ([metadata-providerable :- [:maybe ::lib.metadata.protocols/metadata-providerable]
    query                 :- [:maybe :metabase.lib.util/query-like]]
   (normalize-query metadata-providerable query nil))

  ([metadata-providerable :- [:maybe ::lib.metadata.protocols/metadata-providerable]
    query                 :- [:maybe :metabase.lib.util/query-like]
    {:keys [strict?]}     :- [:maybe
                              [:map
                               {:closed true}
                               [:strict? {:optional true, :default false} [:maybe :boolean]]]]]
   (lib.util/recover
    (fn []
      (let [metadata-providerable (or metadata-providerable
                                      (when-let [mp (:lib/metadata query)]
                                        (when (lib/metadata-provider? mp)
                                          mp))
                                      lib.metadata.jvm/application-database-metadata-provider)]
        (cond
          (empty? query)
          {}

          (and (:lib/type query)
               (or (:type query) (:query query) (:native query)))
          (throw (ex-info "MBQL 4 keys like :type, :query, or :native are not allowed in MBQL 5 queries with :lib/type"
                          {:query query}))

          (and (:type query) (:stages query))
          (throw (ex-info "MBQL 5 :stages is not allowed in an MBQL 4 query with :type" {:query query}))

          :else
          (let [query (normalize-mbql query)]
            (cond
              (not (or (:lib/type query) (:type query)))
              (throw (ex-info "Query must include :lib/type or :type" {:query query}))

              (not (:database query))
              (throw (ex-info "Query must include :database" {:query query}))

              (lib/cached-metadata-provider-with-cache? (:lib/metadata query))
              (lib/normalize ::lib.schema/query query)

              :else
              (->> query
                   (lib-be.bootstrap/resolve-database (when (lib/metadata-provider? metadata-providerable)
                                                        metadata-providerable))
                   (lib/query metadata-providerable)))))))
    ;; Normalization failed. Degrade to {} so bad stored data can't break callers,
    ;; but in strict mode (saving) rethrow rather than persist a query we couldn't parse.
    (fn [e]
      (when strict?
        (throw e))
      (log/errorf "Error normalizing query: %s" (ex-message e))
      {}))))

(defn- stored-query->mbql5
  "`query`, a query in MBQL 5 or legacy form, as MBQL 5, read without a metadata provider or the app DB; nil for an
  empty query."
  [query]
  (when (and (map? query) (seq query))
    (let [query (normalize-mbql query)]
      (cond-> query
        (= :mbql-version/legacy (lib/normalized-mbql-version query)) lib/->mbql5))))

(defn query-first-stage
  "The first stage of `query`, a query in MBQL 5 or legacy form, read without a metadata provider or the app DB; nil for
  an empty query."
  [query]
  (-> query stored-query->mbql5 :stages first))

(defn query-primary-source-stage
  "The [[lib/primary-source-stage]] of `query`, a query in MBQL 5 or legacy form, read without a metadata provider or the
  app DB; nil for an empty query."
  [query]
  (some-> query stored-query->mbql5 lib/primary-source-stage))

(defn- transform-query-in [query]
  (when-not (map? query)
    (throw (ex-info (format "Query must be a map, got ^%s %s" (.getCanonicalName (class query)) (pr-str query))
                    {:query query, :status-code 400})))
  (-> query
      (as-> $query (normalize-query nil $query {:strict? true}))
      lib/prepare-for-serialization
      mi/json-in))

(defn- transform-query-out [s]
  (when (some? s)
    (lib.util/recover
     (fn []
       (let [query (mi/json-out-without-keywordization s)]
         (when-not (map? query)
           (throw (ex-info (format "Expected deserialized query to be a map, got ^%s %s"
                                   (.getCanonicalName (class query)) (pr-str query))
                           {:query query})))
         (-> query
             normalize-query
             lib/prepare-after-deserialization)))
     (fn [e]
       (log/errorf "Error deserializing dataset_query from app DB: %s" (ex-message e))
       {}))))

(def transform-query
  "Toucan 2 transform spec for Card `dataset_query` and other columns that store MBQL."
  {:in transform-query-in, :out transform-query-out})

(def transform-visualization-settings
  "Toucan 2 transform spec for the `visualization_settings` of Cards and DashboardCards, normalized both ways."
  (let [normalize #(lib/normalize ::lib.schema.visualization/visualization-settings %)]
    {:in  (comp mi/json-in normalize)
     :out (comp normalize mi/json-out-without-keywordization)}))
