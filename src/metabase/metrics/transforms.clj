(ns metabase.metrics.transforms
  "Toucan JSON transforms for the dimension columns of the Card and Measure models.

   Dimensions are kebab-case (`display-name`, `dimension-id`, …) everywhere — in memory,
   on the wire, and in the JSON at rest. See [[metabase.lib-metric.schema/persisted-dimension]]."
  (:require
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.serialization.core :as serialization]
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
    ;; same before and after its list is stored.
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

(mu/defn normalize-curated-dimension :- ::lib-metric.schema/curated-dimension
  "Normalize an entry of a curated dimension list after JSON or YAML parsing, which reads its keyword values back as
  strings."
  [curated-dimension :- [:map
                         [:id                    ::lib-metric.schema/dimension-id]
                         [:default-temporal-unit {:optional true} [:or :string :keyword]]]]
  (cond-> curated-dimension
    (:default-temporal-unit curated-dimension) (update :default-temporal-unit keyword)))

(def transform-curated-dimensions
  "Transform for the `curated_dimensions` column, a JSON array of `:metabase.lib-metric.schema/curated-dimension`.
  Its keys are kebab-case at rest, like those of the other dimension columns."
  {:in  mi/json-in
   :out (fn [curated-dimensions]
          (some->> curated-dimensions
                   mi/json-out-with-keywordization
                   (mapv normalize-curated-dimension)))})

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

;;; ------------------------------------------------- Serialization -------------------------------------------------
;;; An export made before `curated_dimensions` holds the dimension list of a metric in `dimensions` and
;;; `dimension_mappings`, with references in place of the ids of Fields and Tables. An import resolves them to local
;;; ids here, and then converts the list to curated dimensions. Nothing is exported in this format.

(defn- walk-import-dimension
  "Convert the references to Fields embedded in the `:sources` of an exported dimension to the ids `visit` returns."
  [visit dimension]
  (cond-> dimension
    (seq (:sources dimension))
    (update :sources (fn [sources]
                       (mapv (fn [source]
                               (cond-> source
                                 (vector? (:field-id source))
                                 (update :field-id #(serialization/visit-some :model/Field % visit))))
                             sources)))))

(defn walk-import-dimensions
  "Import the `:dimensions` of a Card entity that was exported before `curated_dimensions`: convert the references to
  Fields embedded in each dimension's `:sources` to the ids `visit` returns. `nil` in, `nil` out; an empty vector is
  preserved, so a fully cleared dimension set imports as cleared rather than getting the default list. Normalized
  like [[transform-dimensions]] output, since a file-based import reads keyword values back as strings."
  [visit dimensions]
  (when (some? dimensions)
    (mapv #(cond-> (walk-import-dimension visit %)
             (not (serialization/collecting? visit)) normalize-dimension)
          dimensions)))

(defn walk-import-dimension-mappings
  "Import the `:dimension_mappings` of a Card entity that was exported before `curated_dimensions`: convert
  `:table-id` and the references to Fields inside each mapping's `:target` to the ids `visit` returns. Normalized
  like [[transform-dimension-mappings]] output, for the same reason as [[walk-import-dimensions]]."
  [visit mappings]
  (when (some? mappings)
    (mapv (fn [mapping]
            (cond-> (cond-> mapping
                      (vector? (:table-id mapping)) (update :table-id #(serialization/visit-some :model/Table % visit))
                      (:target mapping)             (update :target (partial serialization/walk-import-clause visit)))
              (not (serialization/collecting? visit)) normalize-dimension-mapping))
          mappings)))
