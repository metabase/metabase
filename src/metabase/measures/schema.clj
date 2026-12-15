(ns metabase.measures.schema
  (:require
   [clojure.string :as str]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.measure :as lib.schema.measure]
   [metabase.models.schema :as models.schema]
   [metabase.users.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli.humanize :as mu.humanize]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema]))

(set! *warn-on-reflection* true)

(mr/def ::measure.definition
  "The `:definition` column of a Measure, decoded: a single-stage query with a source table and exactly one
  aggregation, converting legacy MBQL on decode."
  [:schema
   {:description (deferred-tru "value must be a valid MBQL query with a source table.")}
   [:and
    ::lib-be.schema/maybe-legacy-query
    [:fn
     {:error/fn (fn [_ _] (str (deferred-tru "measure definition must have a source table")))}
     #(some? (lib/primary-source-table-id %))]
    [:fn
     {:error/fn (fn [{:keys [value]} _]
                  (let [error (mu.humanize/humanize (mr/explain ::lib.schema.measure/definition value))]
                    (if (sequential? error) (str/join ", " error) (str error))))}
     #(mr/validate ::lib.schema.measure/definition %)]]])

(mr/def ::measure.dimension
  "One entry of the `:dimensions` column of a Measure, decoded."
  ::lib-metric.schema/persisted-dimension)

(mr/def ::measure.dimension-mapping
  "One entry of the `:dimension_mappings` column of a Measure, decoded."
  ::lib-metric.schema/dimension-mapping)

(mr/def ::measure.name
  ms/NonBlankString)

(def ^:private properties
  "The schema of each property of a Measure, with the keys that hydration and serialization add."
  {:id                 ::lib.schema.id/measure
   :table_id           ::lib.schema.id/table
   :creator_id         ::lib.schema.id/user
   :name               ::measure.name
   :description        :string
   :archived           [:boolean {:default false}]
   :definition         ::measure.definition
   :created_at         ms/TemporalInstant
   :updated_at         [:or ms/TemporalInstant [:= :updated_at]]
   :entity_id          ms/NanoIdString
   :dimensions         [:sequential ::measure.dimension]
   :dimension_mappings [:sequential ::measure.dimension-mapping]
   :creator            :metabase.users.schema/user
   :table              :metabase.warehouse-schema.schema/table
   :serdes/meta        ::models.schema/external-meta})

(mr/def ::measure.update
  "What an update of a measure takes: its `:id` and the columns to change, each optional."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:table_id :creator_id :name :description :archived :definition :created_at :updated_at :entity_id
               :dimensions :dimension_mappings]}))

(mr/def ::measure
  "A Measure as selected from the app DB: every column of `:measure`, plus `:creator` and `:table` some callers
  hydrate onto it."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:table_id :creator_id :name :description :archived :definition :created_at :updated_at :entity_id
               :dimensions :dimension_mappings :creator :table]}))

(mr/def ::measure.revision
  "A Measure as a Revision stores it: its tracked columns."
  (models.schema/map-of
   properties
   {:optional [:table_id :name :description :archived :definition]}))

(mr/def ::measure.create
  "What a caller gives to create a Measure, whose table follows its definition: the columns of an update without the
  `:id` and the columns the product sets, and its name and definition."
  (models.schema/map-of
   properties
   {:required [:name :definition]
    :optional [:creator_id :description :archived :entity_id]}))

(mr/def ::external-measure
  "A Measure as serialization writes it, with portable references in place of ids, whose definition an import checks
  against [[::measure.definition]] once its references resolve."
  [:schema {:registry (assoc lib-be.schema/external-registry ::measure.definition ::lib-be.schema/maybe-legacy-query)}
   (models.schema/map-of
    properties
    {:required [:creator_id :name :archived :definition :entity_id]
     :optional [:description :serdes/meta]})])
