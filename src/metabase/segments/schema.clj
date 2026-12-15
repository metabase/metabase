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

(mr/def ::segment.row
  "Every column of a Segment, with its default if it has one. The schemas of a Segment select theirs from it and say
  which they require."
  [:map {:closed true}
   [:id                      ::lib.schema.id/segment]
   [:table_id                [:maybe ::lib.schema.id/table]]
   [:creator_id              ::lib.schema.id/user]
   [:name                    ::segment.name]
   [:description             [:maybe :string]]
   [:archived                [:boolean {:default false}]]
   [:definition              ::segment.definition]
   [:created_at              [:maybe ms/TemporalInstant]]
   [:updated_at              [:maybe ms/TemporalInstant]]
   [:points_of_interest      [:maybe :string]]
   [:caveats                 [:maybe :string]]
   [:show_in_getting_started [:boolean {:default false}]]
   [:entity_id               ms/NanoIdString]])

(mr/def ::segment
  "A Segment as selected from the app DB: every column of `:segment`, plus `:creator` and `:table` some callers
  hydrate onto it."
  [:merge
   [:require-only ::segment.row [:id :table_id]]
   [:map {:closed true}
    [:creator {:optional true} [:maybe :metabase.users.schema/user]]
    [:table   {:optional true} [:maybe :metabase.warehouse-schema.schema/table]]]])

(mr/def ::segment.update
  "What an update of a segment takes: its `:id` and the columns to change, each optional."
  [:partial
   [:select-keys ::segment.row
    [:id :table_id :creator_id :name :description :archived :definition :created_at :updated_at
     :points_of_interest :caveats :show_in_getting_started :entity_id]]
   [:id]])

(mr/def ::segment.revision
  "A Segment as a Revision stores it: its tracked columns."
  [:partial
   [:select-keys ::segment.row
    [:name :description :definition :archived :table_id :caveats :points_of_interest :show_in_getting_started]]
   []])

(mr/def ::segment.create
  "What a caller gives to create a Segment, whose table follows its definition: the columns of an update without the
  `:id` and the columns the product sets, and its name and definition."
  [:partial
   [:select-keys ::segment.row
    [:creator_id :name :description :archived :definition :points_of_interest :caveats :show_in_getting_started
     :entity_id]]
   [:name :definition]])

(mr/def ::external-segment
  "A Segment as serialization writes it, with portable references in place of ids, whose definition an import checks
  against [[::segment.definition]] once its references resolve."
  [:schema {:registry (assoc lib-be.schema/external-registry ::segment.definition ::lib-be.schema/maybe-legacy-query)}
   [:merge
    [:require-only
     [:select-keys ::segment.row [:name :points_of_interest :archived :caveats :description :entity_id
                                  :show_in_getting_started :creator_id :definition]]
     [:entity_id :name :definition :creator_id :archived :show_in_getting_started]]
    [:map {:closed true}
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])
