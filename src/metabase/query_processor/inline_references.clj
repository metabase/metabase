(ns metabase.query-processor.inline-references
  "Inlining the cards, metrics, measures, segments and snippets a query references."
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf])
  (:import
   (clojure.lang ExceptionInfo)))

(def ^:private reference-kinds
  [{:kind :metric,  :metadata-type :metadata/card,                 :describe #(tru "Metric {0}" %)}
   {:kind :card,    :metadata-type :metadata/card,                 :describe #(tru "Card {0}" %)}
   {:kind :measure, :metadata-type :metadata/measure,              :describe #(tru "Measure {0}" %)}
   {:kind :segment, :metadata-type :metadata/segment,              :describe #(tru "Segment {0}" %)}
   {:kind :snippet, :metadata-type :metadata/native-query-snippet, :describe #(tru "Snippet {0}" %)}])

(defn- references [referenced-entity-ids]
  (for [{:keys [kind]} reference-kinds
        id             (sort (get referenced-entity-ids kind))]
    {:kind kind, :id id}))

(defn- reference-kind [kind]
  (m/find-first #(= kind (:kind %)) reference-kinds))

(defn- describe [{:keys [kind id]}]
  ((:describe (reference-kind kind)) id))

(defn- refusal
  ([message data]
   (refusal message data nil))
  ([message data cause]
   (ex-info message (merge {:type qp.error-type/invalid-query} data) cause)))

(defn- check-readable! [kind entities]
  (when (and api/*current-user-id* (seq entities))
    (when-let [id (first (sort (query-perms/unreadable-ids (:metadata-type (reference-kind kind)) (vec entities))))]
      (let [reference {:kind kind, :id id}]
        (throw (refusal (tru "You do not have permissions to view {0}." (describe reference))
                        {:type      qp.error-type/missing-required-permissions
                         :reason    :unreadable-reference
                         :reference reference}))))))

(defn- check-references! [query]
  (let [refs           (references (lib/all-referenced-entity-ids-recursive query))
        kind->entities (into {}
                             (map (fn [[kind kind-refs]]
                                    [kind (lib.metadata/bulk-metadata query
                                                                      (:metadata-type (reference-kind kind))
                                                                      (map :id kind-refs))]))
                             (group-by :kind refs))
        existing       (into #{}
                             (mapcat (fn [[kind entities]]
                                       (for [entity entities]
                                         {:kind kind, :id (:id entity)})))
                             kind->entities)]
    (when-let [missing (first (remove existing refs))]
      (throw (refusal (tru "{0} does not exist." (describe missing))
                      {:reason :missing-reference, :reference missing})))
    (doseq [[kind entities] kind->entities]
      (check-readable! kind entities))))

(defn- client-error [e]
  (->> (iterate ex-cause e)
       (take-while some?)
       (filter #(qp.error-type/client-error? (:type (ex-data %))))
       last))

(defn- inline-mbql-stages [query]
  (if (lib/native-only-query? query)
    query
    (try
      (qp.preprocess/inline-mbql-references query)
      (catch ExceptionInfo e
        (if-let [cause (client-error e)]
          (throw (refusal (ex-message cause) {:type (:type (ex-data cause)), :reason :invalid-mbql} e))
          (throw e))))))

(declare inline inline-sql)

(def ^:private reference-tag-types #{:snippet :card})

(defn- resolve-reference
  [query inlining {:keys [kind id], :as reference}]
  (when (contains? inlining reference)
    (throw (refusal (tru "{0} refers to itself." (describe reference))
                    {:type qp.error-type/circular-reference, :reason :circular-reference, :reference reference})))
  (let [entity (or (case kind
                     :card    (lib.metadata/card query id)
                     :snippet (lib.metadata/native-query-snippet query id))
                   (throw (refusal (tru "{0} does not exist." (describe reference))
                                   {:reason :missing-reference, :reference reference})))]
    (check-readable! kind [entity])
    entity))

(defn- native-stage-tags [query]
  (let [tags (volatile! [])]
    (lib.walk/walk-stages query (fn [_query _path stage]
                                  (when (lib/native-stage? stage)
                                    (vswap! tags into (:template-tags stage)))
                                  nil))
    @tags))

(defn- date-filter-default? [{tag-type :type, :keys [widget-type default]}]
  (and (= tag-type :dimension) (some? default) (= "date" (some-> widget-type namespace))))

;; A card's tags take their defaults, so inlining its compiled SQL changes nothing, except that a relative date
;; default ("past30days") becomes fixed dates.
(defn- check-no-date-filter-default! [card-query reference]
  (when (perf/some date-filter-default? (native-stage-tags card-query))
    (throw (refusal (tru "{0} has a date filter with a default." (describe reference))
                    {:reason :card-date-filter-default, :reference reference}))))

(defn- check-no-template-syntax! [sql reference]
  (when (re-find #"\{\{|\[\[|\]\]" sql)
    (throw (refusal (tru "{0} compiles to SQL that contains template syntax." (describe reference))
                    {:reason :template-syntax-in-card-sql, :reference reference}))))

(defn- card-sql [query inlining card-id]
  (let [reference {:kind :card, :id card-id}
        card      (resolve-reference query inlining reference)
        inlined  (inline (lib/card->underlying-query query card) (conj inlining reference))
        _         (check-no-date-filter-default! inlined reference)
        sql       (:query (qp.compile/compile-card-reference inlined {:inline-parameters? true}))]
    (check-no-template-syntax! sql reference)
    (sql.qp/make-nestable-sql sql)))

(defn- parse-sql [sql]
  (try
    (lib/parse-parameters sql)
    (catch ExceptionInfo e
      (throw (refusal (ex-message e) {:reason :malformed-template} e)))))

(defn- snippet-sql [query inlining tag-name->tag snippet-id]
  (let [reference {:kind :snippet, :id snippet-id}
        snippet   (resolve-reference query inlining reference)]
    (inline-sql query (conj inlining reference) tag-name->tag (parse-sql (:content snippet)))))

(defn- tag-sql [query inlining tag-name->tag tag-name]
  (let [{tag-type :type, :keys [snippet-id card-id]} (get tag-name->tag tag-name)]
    (cond
      (and (= tag-type :snippet) snippet-id) (snippet-sql query inlining tag-name->tag snippet-id)
      (and (= tag-type :card) card-id)       (card-sql query inlining card-id)

      (or (reference-tag-types tag-type) (re-find #"^(snippet:|#)" tag-name))
      (throw (refusal (tru "{0} names no snippet or card." (str "{{" tag-name "}}"))
                      {:reason :unresolved-tag, :tag-name tag-name}))

      :else (str "{{" tag-name "}}"))))

(defn- inline-sql [query inlining tag-name->tag parsed]
  (apply str (for [token parsed]
               (cond
                 (string? token)                    token
                 (lib/parsed-param? token)          (tag-sql query inlining tag-name->tag (:k token))
                 (lib/parsed-optional-param? token) (str "[["
                                                         (inline-sql query inlining tag-name->tag (:args token))
                                                         "]]")
                 :else (throw (refusal (tru "Unsupported SQL template {0}." (pr-str token))
                                       {:reason :unsupported-template-token}))))))

;; Native stages have no stage-level Lib accessors, and `lib/with-native-query` would re-extract tags from the SQL.
(defn- inline-native-stage [query inlining {tags :template-tags, :as stage}]
  (let [tag-name->tag (m/index-by :name tags)]
    (assoc stage
           :native        (inline-sql query inlining tag-name->tag (parse-sql (:native stage)))
           :template-tags (into [] (remove (comp reference-tag-types :type)) tags))))

(defn- inline [query inlining]
  (lib.walk/walk-stages (inline-mbql-stages query)
                        (fn [query _path stage]
                          (when (lib/native-stage? stage)
                            (inline-native-stage query inlining stage)))))

(defn- check-no-references! [query]
  (when-let [reference (first (references (lib/all-referenced-entity-ids [query])))]
    (throw (ex-info (tru "Inlining left a reference to {0}." (describe reference))
                    {:type qp.error-type/qp, :reference reference}))))

(mu/defn inline-references :- ::lib.schema/query
  "Return a query equivalent to `query` that references no card, metric, measure, segment or snippet, at any depth. Native
  stages have each snippet or card tag replaced by SQL; other tags stay tags.

  The current user must be able to read everything inlined: a measure or segment by its table's permissions. Nothing
  is checked when no user is bound.

  When a reference cannot be inlined, throws an `ex-info` with a client error `:type`, a `:reason`, and a `:reference`
  `{:kind ..., :id ...}` or `:tag-name` where one applies. Reasons: `:missing-reference`, `:unreadable-reference`,
  `:circular-reference`, `:unresolved-tag`, `:malformed-template`, `:unsupported-template-token`,
  `:template-syntax-in-card-sql`, `:card-date-filter-default`, `:invalid-mbql`.

  Throws a `:qp` error if the result would still reference one."
  [query :- ::lib.schema/query]
  (check-references! query)
  (doto (inline query #{})
    check-no-references!))
