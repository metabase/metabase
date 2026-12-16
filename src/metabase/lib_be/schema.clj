(ns metabase.lib-be.schema
  (:refer-clojure :exclude [empty? some])
  (:require
   [metabase.lib-be.models.transforms :as lib-be.transforms]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.info :as lib.schema.info]
   [metabase.lib.schema.middleware-options :as lib.schema.middleware-options]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.performance :refer [empty? some]]))

(set! *warn-on-reflection* true)

(mr/def ::empty-query
  [:= {} {}])

(defn- normalize-query
  [query message]
  (if (map? query)
    (try
      (-> (lib-be.transforms/normalize-query nil query {:strict? true})
          lib/prepare-after-deserialization)
      (catch Exception e
        (throw (ex-info (ex-message e)
                        {:status-code (or (:status-code (ex-data e)) 400)}))))
    (throw (ex-info message {:status-code 400}))))

(mr/def ::maybe-legacy-query
  [:schema
   {:description      (deferred-tru "value must be a valid MBQL query.")
    :decode/normalize #(normalize-query % (tru "value must be a valid MBQL query."))}
   [:ref ::lib.schema/query]])

(mr/def ::internal-query.scope
  "Mirrors `metabase.actions.types/scope.normalized`. Duplicated (rather than referenced) so this namespace does not
  have to depend on the `actions` module."
  [:or
   [:map {:closed true} [:type :keyword] [:dashboard-id ms/PositiveInt]]
   [:map {:closed true} [:type :keyword] [:dashcard-id ms/PositiveInt]]
   [:map {:closed true} [:type :keyword] [:card-id ms/PositiveInt]]
   [:map {:closed true} [:type :keyword] [:model-id ms/PositiveInt]]
   [:map {:closed true} [:type :keyword] [:table-id ms/PositiveInt]]
   [:map {:closed true} [:type :keyword] [:webhook-id ms/PositiveInt]]
   [:map {:closed true} [:type :keyword] [:unknown [:enum :model-action]]]])

(mr/def ::internal-query
  "An internal (audit) query: either the QP's own `:fn`/`:args` invocation shape, or the action-descriptor shape
  stashed on a [[metabase.actions.audit/Base]] row's `:template` for a `:model.row/*` or similar action."
  [:map {:closed true}
   [:type       [:= {:decode/normalize keyword} :internal]]
   [:fn         {:optional true} :string]
   [:args       {:optional true} [:maybe [:sequential [:maybe [:or :string number? :boolean]]]]]
   [:limit      {:optional true} [:maybe :int]]
   [:offset     {:optional true} [:maybe :int]]
   [:middleware {:optional true} [:ref ::lib.schema.middleware-options/middleware-options]]
   [:info       {:optional true} [:maybe [:ref ::lib.schema.info/info]]]
   [:viz-settings {:optional true} [:maybe ::lib.schema.visualization/visualization-settings]]
   [:action     {:optional true} [:or :string :keyword]]
   [:database   {:optional true} [:maybe pos-int?]]
   [:scope      {:optional true} ::internal-query.scope]
   [:action-id  {:optional true} [:maybe pos-int?]]])

(mr/def ::maybe-legacy-or-internal-query
  [:multi {:dispatch    (fn [query] (and (map? query) (contains? #{:internal "internal"} (or (:type query) (get query "type")))))
           :description (deferred-tru "value must be a valid MBQL query, or an internal audit query.")}
   [true  ::internal-query]
   [false ::maybe-legacy-query]])

(mr/def ::maybe-legacy-or-empty-query
  [:multi {:dispatch    (fn [query] (boolean (and (map? query) (empty? query))))
           :description (deferred-tru "value must be a valid MBQL query, or an empty query.")}
   [true  ::empty-query]
   [false ::maybe-legacy-query]])

(defn- legacy-query?
  "Whether `query` is a legacy MBQL query map, normalized or not."
  [query]
  (and (map? query) (contains? #{:query :native} (lib/normalized-query-type query))))

(mr/def ::external-legacy-query
  "A legacy MBQL query as exports before MBQL 5 wrote it, which import converts to MBQL 5 once its references resolve."
  [:ref {:json-schema {:type       "object"
                       :properties {:type {:enum ["query" "native"]}}
                       :required   ["type"]}}
   :metabase.legacy-mbql.schema/Query])

(defn- normalize-external-options
  "[[lib.schema.common/normalize-options-map]] for the options `m` of an exported clause, which can have no `:lib/uuid`."
  [m]
  (let [normalized (lib.schema.common/normalize-options-map m)]
    (cond-> normalized
      (not (some #(get m %) [:lib/uuid "lib/uuid"])) (dissoc :lib/uuid))))

(mr/def ::external-options
  "[[lib.schema.common/external-options]] that normalizes without adding a `:lib/uuid`."
  (assoc-in (mr/schema ::lib.schema.common/external-options) [2 1 :decode/normalize] normalize-external-options))

(mr/def ::external-visualization-settings
  "Visualization settings as serialization writes them, kept as they are: import normalizes them once their references
  resolve."
  [:map {:closed false, :description "visualization settings"}])

(mr/def ::external-parameter-mapping
  "A `:metabase.parameters.schema/parameter-mapping` whose `:card_id` is the portable reference of a Card."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:parameter_id ::lib.schema.parameter/id]
   [:target       ::lib.schema.parameter/target]
   [:card_id      {:optional true} [:maybe ::lib.schema.id/card]]])

(def external-registry
  "[[lib.schema/external-registry]] for an exported query, normalized without the app DB. Older exports can have legacy
  queries, and `[dashboard-entity-id entity-id]` references to DashboardCards and DashboardTabs."
  (assoc lib.schema/external-registry
         ::maybe-legacy-query                 [:multi {:dispatch legacy-query?}
                                               [true [:ref ::external-legacy-query]]
                                               [false [:ref ::lib.schema/query]]]
         ::lib.schema.common/options          ::external-options
         ::lib.schema.id/card                 ms/NanoIdString
         ::lib.schema.id/segment              ms/NanoIdString
         ::lib.schema.id/measure              ms/NanoIdString
         ::lib.schema.id/metric               ms/NanoIdString
         ::lib.schema.id/snippet              ms/NanoIdString
         ::lib.schema.id/dimension            ms/NanoIdString
         ::lib.schema.id/action               ms/NanoIdString
         ::lib.schema.id/dashboard            ms/NanoIdString
         ::lib.schema.id/dashcard             [:or ms/NanoIdString [:tuple ms/NanoIdString ms/NanoIdString]]
         ::lib.schema.id/pulse                ms/NanoIdString
         ::lib.schema.id/native-query-snippet ms/NanoIdString
         ::lib.schema.id/transform            ms/NanoIdString
         ::lib.schema.id/collection           ms/NanoIdString
         ::lib.schema.id/document             ms/NanoIdString
         ::lib.schema.id/dashboard-tab        [:or ms/NanoIdString [:tuple ms/NanoIdString ms/NanoIdString]]
         ::lib.schema.id/transform-tag        ms/NanoIdString
         ::lib.schema.visualization/visualization-settings ::external-visualization-settings
         :metabase.parameters.schema/parameter-mapping     ::external-parameter-mapping
         :metabase.legacy-mbql.schema/SourceTable          [:or ::lib.schema.id/table ::lib.schema.id/card]))
