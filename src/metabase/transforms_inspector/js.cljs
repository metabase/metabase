(ns metabase.transforms-inspector.js
  "Javascript-facing interface for transform inspector. Wraps functions in metabase.transforms-inspector.core"
  (:require
   [metabase.transforms-inspector.core :as inspector]))

(def ^:private empty-triggers #js {:alerts #js [] :drill_lenses #js []})

(defn ^:export evaluateTriggers
  "Evaluate all triggers. Returns {alerts: [...], drill_lenses: [...]}."
  [lens-js card-results-js]
  (if (and (empty? (unchecked-get lens-js "alert_triggers"))
           (empty? (unchecked-get lens-js "drill_lens_triggers")))
    empty-triggers
    (let [lens (-> (js->clj lens-js :keywordize-keys true)
                   (update :alert_triggers #(mapv (fn [t] (update t :condition (fn [c] (update c :name keyword)))) %))
                   (update :drill_lens_triggers #(mapv (fn [t] (update t :condition (fn [c] (update c :name keyword)))) %)))
          card-results (js->clj card-results-js)
          result (inspector/evaluate-triggers lens card-results)]
      (clj->js result))))

(defn ^:export computeCardResult
  "Compute derived fields from first row of query result for a card.
   Returns a JS object with computed fields, or null if no computation needed."
  [lens-id card-js rows-js]
  (let [lens-kw (keyword lens-id)
        card (js->clj card-js :keywordize-keys true)
        row (js->clj (aget rows-js 0))]
    (when-let [result (inspector/compute-card-result lens-kw card row)]
      (clj->js result))))

(defn- keywordize-types
  "`js->clj` leaves the type values as strings such as \"type/PK\", but the scoring
   rules compare them with keywords such as `:type/PK`."
  [field]
  (cond-> field
    (string? (:semantic_type field)) (update :semantic_type keyword)
    (string? (:base_type field))     (update :base_type keyword)))

(defn- qualified-name
  "Keep the namespace of keywords such as `:type/PK` when converting back to JS."
  [k]
  (if-let [ns (namespace k)]
    (str ns "/" (name k))
    (name k)))

(defn ^:export interestingFields
  "Filter and sort fields by interestingness.
   Returns fields with score above threshold, sorted by score descending.
   Options: visited_fields (ignored for now), threshold (default 0.3), limit (default nil = all)."
  [fields-js visited-fields-js threshold limit]
  (let [fields (mapv keywordize-types (js->clj fields-js :keywordize-keys true))
        visited-fields (js->clj visited-fields-js :keywordize-keys true)]
    (clj->js (inspector/interesting-fields fields
                                           {:visited_fields visited-fields
                                            :threshold      (or threshold 0.3)
                                            :limit          limit})
             :keyword-fn qualified-name)))

(defn ^:export isDegenerate
  "Check if a card result is degenerate and shouldn't be displayed.
   Returns {degenerate: bool, reason: string|null}."
  [card-id display-type card-results-js]
  (let [card-results (js->clj card-results-js)
        display-kw (keyword display-type)
        result (inspector/degenerate? card-id display-kw card-results)]
    (clj->js {:degenerate (:degenerate? result)
              :reason (some-> (:reason result) name)})))
