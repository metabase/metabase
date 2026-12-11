(ns metabase.agent-lib.representations
  "Boundary helpers for the canonical MBQL 5 portable representations form.

  Two layers live here:

    * **External form** — the wire / LLM-facing shape: a keyword-keyed Clojure map matching
      [[metabase.lib.schema/external-query]]. Identical to internal `::lib.schema/query` except
      the ID types are portable: `::id/database`, `::id/card`, `::id/segment`, `::id/measure`,
      `::id/snippet` are strings; `::id/table` is `[db schema table]` and `::id/field` is
      `[db schema table field …]`.
    * **Portable form** — the same shape with all keys and enum values stringified. This is the
      lingua franca of the repair pipeline ([[metabase.agent-lib.representations.repair]]) and the
      output of [[metabase.agent-lib.representations.resolve/export-query]]. Repair operates on
      string-keyed data because every clause head, options key, and `lib/`-prefixed marker is
      authored as a string by the LLM and only keywordized after FK resolution.

  This namespace owns the conversion between those two layers and the up-front structural check
  that guards the entry to the repair pipeline.

  Phase 1 MVP scope (see `repr-plan.md`):

    * `source-table` and `source-card` (the latter as a portable entity_id string);
    * single-stage queries (no multi-stage);
    * top-level stage operations: `filters`, `aggregation`, `breakout`, `order-by`, `limit`,
      `fields`;
    * explicit joins supported; implicit joins are filled in by the repair pass."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.humanize :as mu.humanize]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]))

(set! *warn-on-reflection* true)

;;; ============================================================
;;; External (keyword-keyed) ↔ portable (string-keyed) conversion
;;; ============================================================

(defn- keyword->repr-string
  "Stringify a keyword preserving its namespace, e.g. `:lib/type` → `\"lib/type\"`.
  `clojure.core/name` would drop the namespace; `clojure.walk/stringify-keys` likewise."
  [k]
  (if-let [ns (namespace k)]
    (str ns "/" (name k))
    (name k)))

(defn external-query->portable
  "Convert a keyword-keyed external-query map (as produced by the JSON middleware's keywordizing
  decoder, or by [[validate-external-query]]'s string-transformer decode) into the string-keyed
  portable form expected by the repair pipeline.

  Walks the structure once. Map keys are stringified preserving their namespace. Keyword values
  (notably the `:lib/type` enum stamps `:mbql/query` / `:mbql.stage/mbql`) are also stringified
  so the post-decode shape matches the all-strings invariant the repair pipeline relies on. FK
  path segments and option values that already arrive as strings pass through unchanged."
  [x]
  (match/replace-all x
    #'keyword? (keyword->repr-string &match)))

;;; ============================================================
;;; Up-front validation against ::lib.schema/external-query
;;; ============================================================

(defn validate-external-query
  "Decode and validate `external-query` (keyword-keyed, JSON-decoded) against
  [[metabase.lib.schema/external-query]], returning the decoded query.

  The string-transformer keywordizes enum values (`\"mbql/query\"` → `:mbql/query`,
  `\"mbql.stage/mbql\"` → `:mbql.stage/mbql`, etc.) so the schema's keyword-typed enum slots
  accept the JSON shape directly. Throws with `:error :invalid-external-query` and a humanized
  explanation when the input shape is structurally invalid even after decoding.

  NOTE: kept as a building block; the agent boundary uses [[normalize-stage-keys]] instead
  because the lib schema's stage shape is not a closed map (typo'd stage keys would silently
  pass) and the humanized output here references function predicates in a form that isn't
  LLM-actionable."
  [external-query]
  (let [schema  (mr/schema ::lib.schema/external-query)
        decoded (mc/decode schema external-query mtx/string-transformer)]
    (when-let [error (mr/explain ::lib.schema/external-query decoded)]
      (throw (ex-info (tru "External query has an invalid structure.")
                      {:status-code   400
                       :error         :invalid-external-query
                       :humanized     (mu.humanize/humanize error)
                       :details       (pr-str (mu.humanize/humanize error))
                       :schema        ::lib.schema/external-query
                       :response/keys #{:humanized :details}})))
    decoded))

(def ^:private known-stage-keys
  "The complete set of top-level keys a `mbql.stage/mbql` stage may carry on the
  LLM-facing surface. Sourced from `metabase.lib.schema.mbql-stage` and pruned to the
  keys the `construct_query` / `query` contract advertises (see
  `resources/metabot/prompts/tools/construct_notebook_query.md`)."
  #{"lib/type"
    "source-table" "source-card"
    "filters" "aggregation" "breakout" "expressions" "fields" "joins"
    "order-by" "limit"})

(defn- normalize-stage-key [stage-key]
  (let [trimmed (when (string? stage-key) (str/trim stage-key))]
    (if (contains? known-stage-keys trimmed) trimmed stage-key)))

(defn- normalize-stage [stage-idx stage]
  (let [originals (group-by normalize-stage-key (keys stage))]
    ;; The MBQL stage schema admits extra keys that query normalization can drop silently.
    (when-let [unknown (seq (remove known-stage-keys (keys originals)))]
      (throw (ex-info (tru "Stage {0} has unknown key(s): {1}. Valid stage keys are: {2}."
                           stage-idx
                           (pr-str (vec unknown))
                           (pr-str (vec (sort known-stage-keys))))
                      {:status-code   400
                       :error         :unknown-stage-key
                       :agent-error?  true
                       :stage-index   stage-idx
                       :unknown-keys  (vec unknown)
                       :response/keys #{:unknown-keys}})))
    (reduce-kv (fn [stage canonical original-keys]
                 (when (next original-keys)
                   (throw (ex-info (tru "Stage {0} has conflicting keys {1}. Keep only {2} with the intended value."
                                        stage-idx (pr-str original-keys) (pr-str canonical))
                                   {:status-code      400
                                    :error            :conflicting-stage-keys
                                    :agent-error?     true
                                    :stage-index      stage-idx
                                    :conflicting-keys original-keys
                                    :response/keys    #{:conflicting-keys}})))
                 (let [original (first original-keys)]
                   (if (= canonical original)
                     stage
                     (-> stage (assoc canonical (get stage original)) (dissoc original)))))
               stage
               originals)))

(defn normalize-stage-keys
  "Trim whitespace around known top-level stage keys in a string-keyed portable query.
  Throw an agent input error for unknown keys or keys that resolve to the same name."
  [portable-query]
  (if (and (map? portable-query) (vector? (get portable-query "stages")))
    (update portable-query "stages"
            (fn [stages]
              (mapv (fn [stage-idx stage]
                      (if (map? stage) (normalize-stage stage-idx stage) stage))
                    (range) stages)))
    portable-query))

;;; ============================================================
;;; Repair-pipeline schema (string-keyed portable form)
;;;
;;; The schema below is intentionally narrower than `::lib.schema/external-query`: it asserts the
;;; portable-form invariants the repair pass relies on (FK shape, always-present `{}` options
;;; map, allowed top-level keys) and ignores per-operator term shapes — those are the lib-schema's
;;; responsibility after FK resolution. This is what `validate-query` checks between repair and
;;; resolve.
;;; ============================================================

(defn- non-blank-string?
  [x]
  (and (string? x) (not= "" x)))

(defn- table-fk?
  "Portable table FK: [db-name, schema-or-null, table-name]."
  [x]
  (match/matches? x [#'non-blank-string? (s :guard (or (nil? s) (string? s))) #'non-blank-string?]))

(defn- field-fk?
  "Portable field FK: [db-name, schema-or-null, table-name, field-name, ...json-path-segments]."
  [x]
  (match/matches? x
                  [#'non-blank-string?
                   (s :guard (or (nil? s) (string? s)))
                   #'non-blank-string?
                   & (args :guard (every? non-blank-string? args))]))

(defn- clause-shape?
  [x]
  (match/matches? x [#'non-blank-string? #'map? & _]))

(defn- numeric-id-when-allowed?
  "A numeric id in a source slot, valid only on a surface that accepts numeric ids (checked at
  validation time via [[repr.resolve/*numeric-ids-allowed?*]], so the
  same schema serves both surfaces)."
  [x]
  (and (pos-int? x) repr.resolve/*numeric-ids-allowed?*))

(def ^:private registry
  {::table-fk [:and vector?
               [:fn {:error/message (str "table FK must be [db-name, schema, table-name], "
                                         "with null as the schema only in a database without schemas")}
                table-fk?]]
   ::field-fk [:and vector?
               [:fn {:error/message (str "field FK must be [db-name, schema, table-name, field-name, …], "
                                         "with null as the schema only in a database without schemas")}
                field-fk?]]
   ::options  [:and map?
               [:fn {:error/message "options must always be a map (use `{}` if empty)"}
                map?]]
   ::clause   [:and vector?
               [:fn {:error/message "clause must be [operator-string, options-map, …args]"}
                clause-shape?]]
   ::join     [:map
               {:closed false}
               ["lib/type"   [:= "mbql/join"]]
               ["stages"     [:sequential {:min 1} [:ref ::stage]]]
               ["conditions" [:sequential {:min 1} [:ref ::clause]]]
               ["alias"      :string]
               ["strategy"   {:optional true}
                [:enum "left-join" "right-join" "inner-join" "full-join"]]
               ["fields"     {:optional true}
                [:or
                 [:enum "all" "none"]
                 [:sequential [:ref ::clause]]]]]
   ::stage    [:map
               {:closed false}
               ["lib/type"     [:= "mbql.stage/mbql"]]
               ["source-table" {:optional true}
                [:or [:ref ::table-fk]
                 [:fn {:error/message "numeric table ids are accepted on numeric-id surfaces only"}
                  numeric-id-when-allowed?]]]
               ["source-card"  {:optional true}
                [:or :string
                 [:fn {:error/message "numeric card ids are accepted on numeric-id surfaces only"}
                  numeric-id-when-allowed?]]]
               ["joins"        {:optional true} [:sequential [:ref ::join]]]
               ["filters"      {:optional true} [:sequential [:ref ::clause]]]
               ["aggregation"  {:optional true} [:sequential [:ref ::clause]]]
               ["breakout"     {:optional true} [:sequential [:ref ::clause]]]
               ["order-by"     {:optional true} [:sequential [:ref ::clause]]]
               ["limit"        {:optional true} [:maybe :int]]
               ["fields"       {:optional true} [:sequential [:ref ::clause]]]
               ["expressions"  {:optional true} [:sequential [:ref ::clause]]]]
   ::query    [:map
               {:closed false}
               ["lib/type" [:= "mbql/query"]]
               ["database" {:optional true} :string]
               ["stages"   [:sequential {:min 1} [:ref ::stage]]]]})

(def query-schema
  "Malli schema for a Phase-1 portable representations query (string-keyed)."
  [:schema {:registry registry} [:ref ::query]])

(def stage-schema
  "Malli schema for a single MBQL stage in the portable representations form."
  [:schema {:registry registry} [:ref ::stage]])

(defn original-stage-index
  "Return the original index of a repaired stage, or `stage-idx` if repair metadata is missing."
  [query stage-idx]
  (get (::original-stage-indexes (meta query)) stage-idx stage-idx))

(defn original-query-path
  "Translate a repaired query path to the stage indexes in the original input."
  [query path]
  (let [[stage-key stage-idx] path]
    (cond-> path
      (and (#{:stages "stages"} stage-key) (integer? stage-idx))
      (assoc 1 (original-stage-index query stage-idx)))))

(defn validate-query
  "Validate a portable representations query against [[query-schema]] and return it unchanged.

  `parsed` must have string keys. Error paths use the original stage indexes from `repaired-query`,
  which defaults to `parsed`."
  ([parsed] (validate-query parsed parsed))
  ([parsed repaired-query]
   (when-let [error (mr/explain query-schema parsed)]
     (let [humanized (mu.humanize/humanize
                      (update error :errors (fn [errors]
                                              (mapv #(update % :in (partial original-query-path repaired-query))
                                                    errors))))]
       (throw (ex-info (tru "Representations query has an invalid structure.")
                       {:status-code   400
                        :error         :invalid-representations-query
                        :error-code    :invalid-representations-query
                        :humanized     humanized
                        :details       (pr-str humanized)
                        :schema        ::query
                        :response/keys #{:humanized :details}}))))
   parsed))

(defn query-path
  "Format a query location as a dotted path with bracketed indices, or `(root)` for an empty path."
  [path]
  (if (seq path)
    (reduce (fn [s part]
              (if (integer? part)
                (str s "[" part "]")
                (str s (when (seq s) ".") (if (keyword? part) (keyword->repr-string part) part))))
            "" path)
    "(root)"))

(defn- humanized-locations
  [path errors]
  (cond
    (nil? errors) nil
    (map? errors) (mapcat (fn [[k v]] (humanized-locations (conj path k) v)) errors)
    (seq? errors) (mapcat #(humanized-locations path %) errors)
    (vector? errors)
    (mapcat (fn [[i v]] (humanized-locations (conj path i) v)) (map-indexed vector errors))
    :else [[path (str errors)]]))

(def ^:private max-humanized-paths-length
  "Character budget for structural validation paths, including the truncation marker."
  500)

(defn humanized->paths
  "Flatten humanized validation errors into readable paths, capped at [[max-humanized-paths-length]] with an ellipsis."
  [humanized]
  (let [locations (humanized-locations [] humanized)
        by-path   (group-by first locations)
        text      (->> (distinct (map first locations))
                       (map (fn [path]
                              (str (query-path path) ": "
                                   (str/join ", " (distinct (map second (get by-path path)))))))
                       (interpose "; ")
                       (mapcat seq)
                       (take (inc max-humanized-paths-length))
                       (apply str))]
    (if (> (count text) max-humanized-paths-length)
      (str (subs text 0 (dec max-humanized-paths-length)) "\u2026")
      text)))
