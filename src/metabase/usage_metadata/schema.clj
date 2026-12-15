(ns metabase.usage-metadata.schema
  "Shared malli schemas for usage-metadata public API inputs and results.

  These are the shape contracts pinned at the `metabase.usage-metadata.core` boundary and
  enforced inside `metabase.usage-metadata.insights` producers."
  (:require
   [malli.util :as mut]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::source-type [:enum :table :card])

(mr/def ::opts
  [:map {:closed true}
   [:source-type  {:optional true, :description "Restrict to a specific source kind."}
    [:maybe ::source-type]]
   [:source-id    {:optional true, :description "Restrict to a specific source id."}
    [:maybe pos-int?]]
   [:bucket-start {:optional true, :description "Inclusive lower bound on rollup bucket_date."}
    [:maybe :time/local-date]]
   [:bucket-end   {:optional true, :description "Inclusive upper bound on rollup bucket_date."}
    [:maybe :time/local-date]]
   [:limit        {:optional true, :description "Maximum number of results to return."}
    [:maybe pos-int?]]])

(mr/def ::source
  [:map
   [:type         ::source-type]
   [:id           pos-int?]
   [:name         [:maybe :string]]
   [:display-name [:maybe :string]]
   ;; :db-id / :schema are present only on :table sources.
   [:db-id        {:optional true} [:maybe pos-int?]]
   [:schema       {:optional true} [:maybe :string]]])

(mr/def ::field
  [:map
   [:id           pos-int?]
   [:name         [:maybe :string]]
   [:display-name [:maybe :string]]])

(mr/def ::mbql-clause
  [:fn {:error/message "expected an MBQL clause"}
   (fn [x] (and (vector? x) (keyword? (first x))))])

(mr/def ::implicit-segment
  [:map {:closed true}
   [:predicate {:description "The MBQL filter clause as it appeared in queries, decoded from canonical storage."}
    [:maybe ::mbql-clause]]
   [:source    {:description "The table or card the predicate was applied to."}
    ::source]
   [:fields    {:description "Field metadata for every field referenced inside the predicate. Rows with no resolvable fields are dropped upstream."}
    [:sequential {:min 1} ::field]]
   [:count     {:description "Number of query executions in the window whose stage used this exact predicate."}
    pos-int?]])

(mr/def ::implicit-metric
  [:map {:closed true}
   [:source      {:description "The table or card the aggregation was applied to."}
    ::source]
   [:aggregation [:map {:closed true}
                  [:type           {:description "Primitive op (`:sum`, `:count`, `:avg`, …). Composite aggregations and saved-metric refs are excluded upstream."}
                   :keyword]
                  [:field          {:description "The aggregated column's metadata (nil for `:count`)."}
                   [:maybe ::field]]
                  [:temporal-field {:description "The temporal breakout column joined to this aggregation, if any. nil means an untimed aggregation."}
                   [:maybe ::field]]
                  [:temporal-unit  {:description "Bucket of the temporal breakout (`:day`, `:month`, …)."}
                   [:maybe :keyword]]]]
   [:count       {:description "Number of executions whose stage used this aggregation shape."}
    pos-int?]])

(mr/def ::implicit-dimension
  [:map {:closed true}
   [:source    {:description "The table or card the breakout was applied to."}
    ::source]
   [:dimension [:map {:closed true}
                [:field         {:description "The broken-out column's metadata."}
                 ::field]
                [:temporal-unit {:description "Temporal bucket (`:day`, `:month`, …) if the breakout was temporally bucketed; nil otherwise."}
                 [:maybe :keyword]]
                [:binning       {:description "Decoded binning spec (`:num-bins`, `:bin-width`, `:strategy`) if the breakout was binned; nil otherwise."}
                 [:maybe :map]]]]
   [:count     {:description "Number of executions whose stage broke out by this exact shape."}
    pos-int?]])

(mr/def ::suggested-segment
  [:map {:closed true}
   [:clause        {:description "Reconstructed `[:and ...]` MBQL clause built from the itemset's atoms — what a caller would offer the user to save as a new Segment."}
    ::mbql-clause]
   [:itemset-size  {:description "Number of atomic predicates the suggestion combines (`k` in FIM terms; 2..5 bounded by `fim-k-min`/`fim-k-max`). NOT the size of the source baskets the itemset was mined from — those can be larger."}
    pos-int?]
   [:source        {:description "The table or card the suggestion is attributed to. Suggestions live within a single source; cross-source composites are not mined."}
    ::source]
   [:support       {:description "Weighted count of baskets containing ALL the itemset's atoms (basket weight is the rollup row's execution count). Primary ranking key."}
    pos-int?]
   [:support-ratio {:description "Fraction of baskets-touching-any-atom that also contain the full itemset. Guards against an individually popular atom dragging a co-occurrence that doesn't actually travel together. Floored by `fim-relative-support-floor`."}
    number?]])

(mr/def ::profile-observation
  [:map {:closed true}
   [:source      {:description "The table or card the field lives on."}
    ::source]
   [:field       {:description "Field metadata for the column the observation is about."}
    ::field]
   [:basis       {:description "Where the observation came from (e.g. `:fingerprint`)."}
    :keyword]
   [:observation [:map {:closed true}
                  [:type  {:description "Observation kind (`:single-value`, `:all-null`, `:low-cardinality`)."}
                   :keyword]
                  [:value {:description "Kind-specific detail (e.g. the distinct count for `:low-cardinality`)."}
                   :any]]]
   [:count       {:description "Number of executions in the window that surfaced this observation for this field."}
    pos-int?]])

(def ^:private source-dimension-daily-properties
  "The schema of each property of a SourceDimensionDaily."
  {:id             ms/PositiveInt
   :source_type    [:or :keyword :string]
   :source_id      ms/PositiveInt
   :ownership_mode [:or :keyword :string]
   :field_id       ::lib.schema.id/field
   :temporal_unit  [:or :keyword :string]
   :binning        :string
   :bucket_date    ms/TemporalInstant
   :count          :int})

(mr/def ::source-dimension-daily
  "A SourceDimensionDaily as selected from the app DB: every column of `:source_dimension_daily`."
  (models.schema/map-of
   source-dimension-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :field_id :temporal_unit :binning :bucket_date :count]}))

(mr/def ::source-dimension-daily.update
  "What an update of a SourceDimensionDaily takes: its `:id` and the columns of `:source_dimension_daily` to change,
  each optional."
  (models.schema/map-of
   source-dimension-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :field_id :temporal_unit :binning :bucket_date :count]}))

(mr/def ::source-dimension-daily.create
  "What creating a SourceDimensionDaily takes: the columns of an update without the `:id`, every one of them given."
  (models.schema/map-of
   source-dimension-daily-properties
   {:optional [:source_type :source_id :ownership_mode :field_id :temporal_unit :binning :bucket_date :count]}))

(def ^:private source-dimension-profile-daily-properties
  "The schema of each property of a SourceDimensionProfileDaily."
  {:id                ms/PositiveInt
   :source_type       [:or :keyword :string]
   :source_id         ms/PositiveInt
   :field_id          ::lib.schema.id/field
   :source_basis      [:or :keyword :string]
   :observation_type  [:or :keyword :string]
   :observation_value :string
   :bucket_date       ms/TemporalInstant
   :count             :int})

(mr/def ::source-dimension-profile-daily
  "A SourceDimensionProfileDaily as selected from the app DB: every column of `:source_dimension_profile_daily`."
  (models.schema/map-of
   source-dimension-profile-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :field_id :source_basis :observation_type :observation_value :bucket_date
               :count]}))

(mr/def ::source-dimension-profile-daily.update
  "What an update of a SourceDimensionProfileDaily takes: its `:id` and the columns of `:source_dimension_profile_daily`
  to change, each optional."
  (models.schema/map-of
   source-dimension-profile-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :field_id :source_basis :observation_type :observation_value :bucket_date
               :count]}))

(mr/def ::source-dimension-profile-daily.create
  "What creating a SourceDimensionProfileDaily takes: the columns of an update without the `:id`, every one of them
  given."
  (models.schema/map-of
   source-dimension-profile-daily-properties
   {:optional [:source_type :source_id :field_id :source_basis :observation_type :observation_value :bucket_date
               :count]}))

(def ^:private source-metric-daily-properties
  "The schema of each property of a SourceMetricDaily."
  {:id                ms/PositiveInt
   :source_type       [:or :keyword :string]
   :source_id         ms/PositiveInt
   :ownership_mode    [:or :keyword :string]
   :agg_type          [:or :keyword :string]
   :agg_field_id      ::lib.schema.id/field
   :temporal_field_id ::lib.schema.id/field
   :temporal_unit     [:or :keyword :string]
   :bucket_date       ms/TemporalInstant
   :count             :int})

(mr/def ::source-metric-daily
  "A SourceMetricDaily as selected from the app DB: every column of `:source_metric_daily`."
  (models.schema/map-of
   source-metric-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :agg_type :agg_field_id :temporal_field_id :temporal_unit
               :bucket_date :count]}))

(mr/def ::source-metric-daily.update
  "What an update of a SourceMetricDaily takes: its `:id` and the columns of `:source_metric_daily` to change, each
  optional."
  (models.schema/map-of
   source-metric-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :agg_type :agg_field_id :temporal_field_id :temporal_unit
               :bucket_date :count]}))

(mr/def ::source-metric-daily.create
  "What creating a SourceMetricDaily takes: the columns of an update without the `:id`, every one of them given."
  (models.schema/map-of
   source-metric-daily-properties
   {:optional [:source_type :source_id :ownership_mode :agg_type :agg_field_id :temporal_field_id :temporal_unit
               :bucket_date :count]}))

(def ^:private source-segment-composite-daily-properties
  "The schema of each property of a SourceSegmentCompositeDaily."
  {:id                ms/PositiveInt
   :source_type       [:or :keyword :string]
   :source_id         ms/PositiveInt
   :ownership_mode    [:or :keyword :string]
   :clause            :string
   :atom_fingerprints :string
   :atom_count        :int
   :bucket_date       ms/TemporalInstant
   :count             :int})

(mr/def ::source-segment-composite-daily
  "A SourceSegmentCompositeDaily as selected from the app DB: every column of `:source_segment_composite_daily`."
  (models.schema/map-of
   source-segment-composite-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :clause :atom_fingerprints :atom_count :bucket_date :count]}))

(mr/def ::source-segment-composite-daily.update
  "What an update of a SourceSegmentCompositeDaily takes: its `:id` and the columns of `:source_segment_composite_daily`
  to change, each optional."
  (models.schema/map-of
   source-segment-composite-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :clause :atom_fingerprints :atom_count :bucket_date :count]}))

(mr/def ::source-segment-composite-daily.create
  "What creating a SourceSegmentCompositeDaily takes: the columns of an update without the `:id`, every one of them
  given."
  (models.schema/map-of
   source-segment-composite-daily-properties
   {:optional [:source_type :source_id :ownership_mode :clause :atom_fingerprints :atom_count :bucket_date :count]}))

(def ^:private source-segment-daily-properties
  "The schema of each property of a SourceSegmentDaily."
  {:id             ms/PositiveInt
   :source_type    [:or :keyword :string]
   :source_id      ms/PositiveInt
   :ownership_mode [:or :keyword :string]
   :field_id       ::lib.schema.id/field
   :predicate      :string
   :bucket_date    ms/TemporalInstant
   :count          :int})

(mr/def ::source-segment-daily
  "A SourceSegmentDaily as selected from the app DB: every column of `:source_segment_daily`."
  (models.schema/map-of
   source-segment-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :field_id :predicate :bucket_date :count]}))

(mr/def ::source-segment-daily.update
  "What an update of a SourceSegmentDaily takes: its `:id` and the columns of `:source_segment_daily` to change, each
  optional."
  (models.schema/map-of
   source-segment-daily-properties
   {:required [:id]
    :optional [:source_type :source_id :ownership_mode :field_id :predicate :bucket_date :count]}))

(mr/def ::source-segment-daily.create
  "What creating a SourceSegmentDaily takes: the columns of an update without the `:id`, every one of them given."
  (models.schema/map-of
   source-segment-daily-properties
   {:optional [:source_type :source_id :ownership_mode :field_id :predicate :bucket_date :count]}))
