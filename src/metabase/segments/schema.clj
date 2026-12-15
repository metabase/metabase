(ns metabase.segments.schema
  (:require
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.users.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema]))

(mr/def ::segment.definition
  "The `:definition` column of a Segment, decoded: a single-stage query with a source table and filters only, converting
  legacy MBQL on decode."
  [:schema
   {:description (deferred-tru "value must be a valid MBQL query with a source table and filters.")}
   [:and
    ::lib-be.schema/maybe-legacy-query
    [:fn
     {:error/fn (fn [_ _] (str (deferred-tru "a segment definition must be a single-stage query with a source table and filters, and without joins, expressions, breakouts, aggregations, fields, order by, or limit")))}
     (fn [query]
       (and (= (lib/stage-count query) 1)
            (some? (lib/primary-source-table-id query))
            (seq (lib/filters query))
            (empty? (lib/joins query))
            (empty? (lib/expressions query))
            (empty? (lib/breakouts query))
            (empty? (lib/aggregations query))
            (empty? (lib/order-bys query))
            (nil? (lib/current-limit query))))]]])

(mr/def ::segment.name
  ms/NonBlankString)

(def ^:private properties
  "The schema of each property of a Segment: its columns, the keys some callers hydrate, and the one serialization adds."
  {:id                      ::lib.schema.id/segment
   :table_id                ::lib.schema.id/table
   :creator_id              ::lib.schema.id/user
   :name                    ::segment.name
   :description             :string
   :archived                [:boolean {:default false}]
   :definition              ::segment.definition
   :created_at              ms/TemporalInstant
   :updated_at              ms/TemporalInstant
   :points_of_interest      :string
   :caveats                 :string
   :show_in_getting_started [:boolean {:default false}]
   :entity_id               ms/NanoIdString
   :creator                 :metabase.users.schema/user
   :table                   :metabase.warehouse-schema.schema/table
   :serdes/meta             ::models.schema/external-meta})

(mr/def ::segment
  "A Segment as selected from the app DB: every column of `:segment`, plus `:creator` and `:table` some callers
  hydrate onto it."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:table_id :creator_id :name :description :archived :definition :created_at :updated_at
               :points_of_interest :caveats :show_in_getting_started :entity_id :creator :table]}))

(mr/def ::segment.create
  "What a caller gives to create a Segment, whose table follows its definition: its name and definition, and the other
  columns but those the product sets."
  (models.schema/map-of
   properties
   {:required [:name :definition]
    :optional [:creator_id :description :archived :points_of_interest :caveats :show_in_getting_started :entity_id]}))

(mr/def ::segment.update
  "What an update of a segment takes: its `:id` and the columns to change, each optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:table_id :creator_id :name :description :archived :definition :created_at :updated_at
               :points_of_interest :caveats :show_in_getting_started :entity_id]}))

(mr/def ::segment.revision
  "A Segment as a Revision stores it: its tracked columns."
  (models.schema/map-of
   properties
   {:optional [:name :description :definition :archived :table_id :caveats :points_of_interest
               :show_in_getting_started]}))

(mr/def ::external-segment
  "A Segment as serialization writes it, with portable references in place of ids, whose definition an import checks
  against [[::segment.definition]] once its references resolve."
  [:schema {:registry (assoc lib-be.schema/external-registry ::segment.definition ::lib-be.schema/maybe-legacy-query)}
   (models.schema/map-of
    properties
    {:required [:name :definition :creator_id :entity_id :archived :show_in_getting_started]
     :optional [:description :points_of_interest :caveats :serdes/meta]})])
