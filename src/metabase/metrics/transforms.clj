(ns metabase.metrics.transforms
  "Toucan JSON transforms for dimension and dimension-mapping columns
   used by both Card and Measure models.

   Dimensions are kebab-case (`display-name`, `dimension-id`, …) everywhere — in memory,
   on the wire, and in the JSON at rest. See [[metabase.lib-metric.schema/persisted-dimension]]."
  (:require
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]))

(mu/defn normalize-dimension :- ::lib-metric.schema/persisted-dimension
  "Normalize a dimension after JSON parsing. Keys are kebab-case and type values are keywords.
  See [[lib-metric.schema/persisted-dimension]]."
  [dim :- [:map {:closed true}
           [:id                    [:maybe ::lib-metric.schema/dimension-id]]
           [:lib/source            {:optional true} [:maybe [:or :keyword :string]]]
           [:name                  {:optional true} [:maybe :string]]
           [:display-name          {:optional true} [:maybe :string]]
           [:description           {:optional true} [:maybe :string]]
           [:effective-type        {:optional true} [:maybe [:or :string :keyword]]]
           [:semantic-type         {:optional true} [:maybe [:or :string :keyword]]]
           [:has-field-values      {:optional true} [:maybe [:or :string :keyword]]]
           [:status                {:optional true} [:maybe [:or :string :keyword]]]
           [:status-message        {:optional true} [:maybe :string]]
           [:sources               {:optional true} [:maybe [:sequential
                                                             [:map {:closed true}
                                                              [:type     [:or :string :keyword]]
                                                              [:field-id {:optional true} [:maybe :int]]
                                                              [:binning  {:optional true} [:maybe :boolean]]]]]]
           [:group                 {:optional true} [:maybe ::lib-metric.schema/dimension-group]]
           [:default-temporal-unit {:optional true} [:or :string :keyword]]
           [:default               {:optional true} [:maybe :boolean]]]]
  (cond-> dim
    ;; `:lib/source` arrives as a keyword on a computed dimension and as a string once it has been through the
    ;; JSON column. Keywordizing it here, like every other enum below, is what keeps a metric's serialization the
    ;; same before and after the backfill is persisted.
    (:lib/source dim)            (update :lib/source keyword)
    (:status dim)                (update :status keyword)
    (:effective-type dim)        (update :effective-type keyword)
    (:semantic-type dim)         (update :semantic-type keyword)
    (:has-field-values dim)      (update :has-field-values keyword)
    (:default-temporal-unit dim) (update :default-temporal-unit keyword)
    (:sources dim)               (update :sources (fn [srcs] (mapv #(update % :type keyword) srcs)))))

(defn normalize-target-ref
  "Normalize a target ref after JSON parsing, e.g. [\"field\" {...} id] to a well-formed
   MBQL 5 [:field {...} id] ref, via the ref schema."
  [target]
  (lib/normalize :metabase.lib.schema.ref/ref target))

(defn normalize-dimension-mapping
  "Normalize a dimension mapping after JSON parsing, converting string values to keywords."
  [mapping]
  (-> mapping
      (update :type keyword)
      (update :target normalize-target-ref)))

(def transform-dimensions
  "Transform for dimensions column. Handles JSON serialization/deserialization."
  {:in mi/json-in
   :out (fn [dims]
          (some->> dims
                   mi/json-out-with-keywordization
                   (remove nil?)
                   (mapv normalize-dimension)))})

(def transform-dimension-mappings
  "Transform for dimension_mappings column. Handles JSON serialization/deserialization."
  {:in mi/json-in
   :out (fn [mappings]
          (some->> mappings
                   mi/json-out-with-keywordization
                   (mapv normalize-dimension-mapping)))})
