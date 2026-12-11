(ns metabase.metabot.self.schema
  "Schema filtering for the properties a tool publishes.

  Walks Malli schemas and removes map entries whose `:feature` property
  indicates a feature that is not available in the current context, and
  entries marked `:metabot/unpublished true`. Malli still checks the
  arguments against the full schema, so an unpublished entry is accepted.

  Also home to [[tool-function]], the provider-neutral half of converting a
  ToolEntry into a provider tool declaration."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.json-schema :as mjs]
   [metabase.metabot.self.features :as features]
   [metabase.metabot.util :as metabot.u]
   [metabase.util.malli.json-schema :as mu.json-schema]))

(defn- filter-map-entries
  "Filter map schema entries, keeping only those that are published and whose :feature is available.

   Each map entry is [key props child-schema]. An entry with `:metabot/unpublished true` is dropped.
   If props contains :feature, check availability. Strip :feature from output props (internal metadata)."
  [schema]
  (let [props    (mc/properties schema)
        children (mc/children schema)]
    (into [:map props]
          (for [[k entry-props child-schema :as entry] children
                :let [feature (:feature entry-props)]
                :when (and (not (:metabot/unpublished entry-props))
                           (or (nil? feature)
                               (features/feature-available? feature)))]
            (if feature
              [k (dissoc entry-props :feature) child-schema]
              entry)))))

(defn filter-schema-by-features
  "Walk a schema and remove any map properties that are unpublished or require unavailable features.

   Uses Malli's schema-walker to recursively process nested schemas.
   Only :map schemas are filtered; other schema types pass through unchanged."
  [schema]
  (mc/walk schema
           (mc/schema-walker
            (fn [s]
              (if (= :map (mc/type s))
                (filter-map-entries s)
                s)))))

(defn- apply-application-name-to-descriptions
  "`json-schema` with the instance's application name in every `:description`."
  [json-schema]
  (cond
    (map? json-schema)        (cond-> (update-vals json-schema apply-application-name-to-descriptions)
                                (string? (:description json-schema))
                                (update :description metabot.u/apply-application-name))
    (sequential? json-schema) (mapv apply-application-name-to-descriptions json-schema)
    :else                     json-schema))

(defn tool-function
  "Converts a ToolEntry map (`:tool-name`, `:doc`, `:schema`) into the provider-neutral parts of a tool declaration:
  `{:name ... :description ... :parameters <JSON Schema>}`. Adapters wrap this in their provider's envelope.

  Filters feature-gated and unpublished properties from the parameter schema (see [[filter-schema-by-features]]),
  publishes it without `oneOf` (see [[mu.json-schema/without-one-of]]), strips the `Inputs: ...` block that
  `mu/defn` appends to the docstring, and names the product by the instance's application name in the description
  and the parameter schema.
  An entry carrying a `:declaration` delay, which the agent creates once per turn, returns its value instead."
  [{:keys [tool-name doc schema declaration]}]
  (if declaration
    @declaration
    (let [[_:=> [_:cat params] _out] schema
          params                     (filter-schema-by-features params)
          doc                        (if (str/starts-with? (or doc "") "Inputs: ")
                                       ;; Strip the text that mu/defn adds.
                                       (second (str/split doc #"\n\n  " 2))
                                       doc)]
      {:name        tool-name
       :description (some-> doc metabot.u/apply-application-name)
       :parameters  (-> (mjs/transform params {:additionalProperties false})
                        apply-application-name-to-descriptions
                        mu.json-schema/without-one-of)})))
