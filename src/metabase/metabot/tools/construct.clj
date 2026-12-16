(ns metabase.metabot.tools.construct
  "Notebook query construction tool wrappers."
  (:require
   [clojure.string :as str]
   [clojure.walk :as walk]
   [malli.error :as me]
   [metabase.agent-lib.representations :as repr]
   [metabase.agent-lib.representations.repair :as repr.repair]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.api.common :as api]
   [metabase.appearance.core :as appearance]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.metabot.agent.links :as links]
   [metabase.metabot.agent.streaming :as streaming]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.tools.charts.create :as create-chart-tools]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details]
   [metabase.metabot.tools.run-query :as tools.run-query]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.tools.shared.instructions :as instructions]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.util :as tools.u]
   [metabase.models.interface :as mi]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.protocol.mp :as serialization.protocol.mp]
   [metabase.serialization.resolve :as serialization.resolve]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.quoting :as quoting]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Schema ------------------------------------------------

(def ^:private source-table-description
  "How [[construct-notebook-query-json-schema]] describes a stage's `source-table`."
  (str "Portable FK `[<db-name>, <schema>, <table-name>]`. "
       "Use `null` as the schema only in a database without schemas."))

(def ^:private construct-notebook-query-json-schema
  "Hand-authored JSON Schema for the `:query` argument, attached to the deliberately open,
  property-less malli `:map` via a `:json-schema` override. It does not participate in validation —
  it only replaces the schema we hand the LLM. Malli would otherwise emit an empty-`properties`
  object, which weaker models (e.g. gpt-4.1-mini) read as \"this object has no fields\" and answer
  with `{}`; the structured `:required`/`:properties` here stop that, and the prose carries the
  per-clause shape JSON Schema can't express well."
  {:type        "object"
   :description (str "An MBQL 5 query as a JSON **object** (never a quoted string) matching "
                     "`metabase.lib.schema/external-query`. The FIRST stage MUST contain exactly one of `source-table` "
                     "(a portable FK `[\"<db-name>\", \"<schema>\", \"<table-name>\"]`, with `null` as the schema "
                     "only in a database without schemas) or `source-card` "
                     "(an entity_id string) — the target database is inferred from it; there is no top-level "
                     "`database` field. Every clause is `[\"<op>\", {<options>}, ...args]` with a mandatory "
                     "(possibly empty) options map at position 1, and every field reference is `[\"field\", {}, "
                     "[\"<db>\", \"<schema>\", \"<table>\", \"<field>\"]]`. Minimal example — count of orders by "
                     "month: `{\"lib/type\": \"mbql/query\", \"stages\": [{\"lib/type\": \"mbql.stage/mbql\", "
                     "\"source-table\": [\"Sample Database\", null, \"ORDERS\"], \"aggregation\": "
                     "[[\"count\", {}]], \"breakout\": [[\"field\", {\"temporal-unit\": \"month\"}, "
                     "[\"Sample Database\", null, \"ORDERS\", \"CREATED_AT\"]]]}]}`. Load the "
                     "`construct-notebook-query-*` skills for the full operator catalog, joins, expressions, "
                     "and multi-stage rules.")
   :required    ["lib/type" "stages"]
   :properties  {"lib/type" {:type        "string"
                             :const       "mbql/query"
                             :description "Must be the literal string `mbql/query`."}
                 "stages"   {:type        "array"
                             :minItems    1
                             :description (str "Non-empty array of query stages. The FIRST stage must carry the "
                                               "source (`source-table` or `source-card`); later stages read from "
                                               "the previous one.")
                             :items
                             {:type       "object"
                              :properties {"lib/type"     {:type "string" :const "mbql.stage/mbql"}
                                           "source-table" {:type        "array"
                                                           :minItems    3
                                                           :maxItems    3
                                                           :items       {}
                                                           :description source-table-description}
                                           "source-card"  {:type        "string"
                                                           :description "entity_id of a saved question/model used as the source."}
                                           ;; Each clause is itself a `["<op>", {opts}, ...args]` array; the inner
                                           ;; `items {}` (any) keeps the shape open while satisfying the API's
                                           ;; requirement that every `array` schema declare `items`.
                                           "aggregation"  {:type "array" :items {:type "array" :items {}}}
                                           "breakout"     {:type "array" :items {:type "array" :items {}}}
                                           "filters"      {:type "array" :items {:type "array" :items {}}}
                                           "fields"       {:type "array" :items {:type "array" :items {}}}
                                           "order-by"     {:type "array" :items {:type "array" :items {}}}
                                           "joins"        {:type "array" :items {:type "object"}}
                                           "expressions"  {:type "object"}}}}}})

(def LLMExternalQuery
  "An MBQL 5 external query as the LLM wrote it, before [[execute-representations-query]] repairs and validates it: its
  keys are the LLM's until then."
  [:map {:closed                false
         :description           "An LLM-authored MBQL 5 query, structurally unvalidated here; real validation happens at the entry-point boundaries."}])

(def LLMQueryArgument
  "Schema for the `:query` argument of `construct_notebook_query` and the tools that reuse it.

  Validation stays a fully open, property-less `:map` (the repair layer fixes LLM shortcuts); the `:json-schema`
  override only changes what the LLM sees. See [[construct-notebook-query-json-schema]]."
  (mu/with LLMExternalQuery {:json-schema construct-notebook-query-json-schema}))

(def ^:private construct-notebook-query-args-schema
  "Args schema for `construct_notebook_query`.

  `:query` is a JSON object matching the canonical portable MBQL 5 wire format
  ([[metabase.lib.schema/external-query]]). The structural shape (stages, clauses, portable
  FKs, etc.) is documented for the LLM at
  `resources/metabot/prompts/tools/construct_notebook_query.md`.

  Validation against `::external-query` happens at the entry-point boundaries (HTTP defendpoint
  via the string-transformer, `execute-representations-query` post-repair via
  `lib.normalize/normalize ::lib.schema/query`); the args schema here only asserts `:query`
  is map-shaped so the LLM-input forgiveness layer in repair has a chance to fix common
  shortcuts (missing `{}` options, etc.). Per `repr-plan.md` step 13, this schema deliberately
  omits `:source_entity` and `:referenced_entities` — the query body is self-describing.

  `:reasoning` is not published, and no code reads it. The schema still accepts it, so stored and new calls that send
  it pass the closed-map check."
  [:map {:closed true}
   [:reasoning {:optional true :metabot/unpublished true} :string]
   [:query LLMQueryArgument]
   shared/visualization-arg
   shared/show-chart-arg
   [:title :string]
   [:description :string]])

;;; ---------------------------------------- Source resolution ----------------------------------------

(defn- portable-table-fk
  [x]
  (when (and (vector? x) (= 3 (count x)) (string? (nth x 0)))
    x))

(defn- first-stage-source-table-fk
  "Pull the portable `[db schema table]` FK out of `stages[0].source-table`, or `nil`
  if not present / wrong shape."
  [parsed-query]
  (portable-table-fk (get-in parsed-query ["stages" 0 "source-table"])))

(defn- first-stage-numeric-source-table
  "Pull the numeric table id out of `stages[0].source-table`, or `nil` if not numeric."
  [parsed-query]
  (let [st (get-in parsed-query ["stages" 0 "source-table"])]
    (when (pos-int? st) st)))

(defn- first-stage-numeric-source-card
  "Pull the numeric card id out of `stages[0].source-card`, or `nil` if not numeric."
  [parsed-query]
  (let [sc (get-in parsed-query ["stages" 0 "source-card"])]
    (when (pos-int? sc) sc)))

(def ^:private metabase-uri-source-table-pattern
  "Matches values the LLM sometimes writes into `source-table:` by confusing the Metabase
  `metabase://<entity-type>/<id>` URIs (which appear in prompts as a way to read entities)
  with a query source handle. Examples we've observed: `metabase://metric/76`,
  `metabase://table/123`, `metabase://model/42`, `metabase://question/9`.

  The regex is deliberately permissive — we catch anything starting with `metabase://` so
  the error message is always the directive one instead of falling through to the generic
  `:missing-source-in-first-stage` message."
  #"^metabase://([^/]+)/(\d+)")

(defn- detect-metabase-uri-source-table!
  "If `stages[0].source-table` is a `metabase://<type>/<id>` URI string, throw a targeted
  agent-error explaining how to use the referenced entity correctly (typically: the LLM
  meant to reference a metric — metrics are aggregations, not sources — but wrote the URI
  as a source). No-op on well-formed sources."
  [parsed-query]
  (let [raw (get-in parsed-query ["stages" 0 "source-table"])]
    (when (string? raw)
      (when-let [[_ entity-type entity-id] (re-find metabase-uri-source-table-pattern raw)]
        (throw (ex-info (format "`source-table:` does not accept URIs like `%s`." raw)
                        {:agent-error? true
                         :status-code  400
                         :error        :uri-in-source-table
                         :source-table raw
                         :entity-type  entity-type
                         :entity-id    entity-id}))))))

(defn- first-stage-source-card-eid
  "Pull the `source-card:` entity_id string from `stages[0]`, or `nil` if not present."
  [parsed-query]
  (let [eid (get-in parsed-query ["stages" 0 "source-card"])]
    (when (string? eid) eid)))

(def ^:private permission-aware-content-store
  "ContentStore for agent query construction. Alias for
  [[shared.content-store/default-store]], which permission-checks every lookup whenever
  `api/*current-user-id*` is bound; see that namespace for the audited/unaudited split between the
  two lookup directions. The unchecked underlying store rejects non-NanoID entity-id values."
  shared.content-store/default-store)

(defn- portable-field-fk-table
  [x]
  (when (and (vector? x)
             (>= (count x) 4)
             (string? (nth x 0))
             (let [schema (nth x 1)] (or (nil? schema) (string? schema)))
             (string? (nth x 2)))
    (subvec x 0 3)))

(defn- numeric-table-id
  "A bare numeric `source-table`, which only the numeric-id surface may author. Off that surface it
  is not a table reference at all, so it must not be collected — and on it, it still has to be
  permission-checked like any portable FK."
  [x]
  (when (and repr.resolve/*numeric-ids-allowed?* (pos-int? x))
    x))

(defn- numeric-field-id-ref
  "A bare numeric field id — the numeric-id surface's form of `[db schema table field]`. Its own
  table is not the source table (the field may live on an FK-related table reached by an implicit
  join), so it must be permission-checked like a portable field FK. A portable field FK contributes
  its `[db schema table]` prefix via [[portable-field-fk-table]]; the numeric form carries no name,
  so we tag the raw id and resolve it to a table id in [[resolve-table-fk]]. Off the numeric-id
  surface a bare number is not a field reference at all, so it must not be collected."
  [x]
  (when (and repr.resolve/*numeric-ids-allowed?* (pos-int? x))
    [::field-id x]))

(defn- numeric-scoped-content-ref
  "A bare numeric measure / segment id, tagged with the model it names so
  [[resolve-table-fk]] can resolve it to the table it is scoped to.

  Measures and segments live on a table, and that table is the thing a query permission is
  about — but a `[\"measure\" {} 44]` clause names neither a table nor a field, so without this
  the sweep never sees it and `api/query-check` never runs for it. They do get `api/read-check`
  through the content store, but `mi/can-read?` on both models delegates to the Table's
  `can-read?`, which is strictly weaker than `can-query?` (only `can-read?` has the
  `manage-table-metadata` disjunct). Metric refs are Cards and are deliberately not covered:
  a card pulls in whatever tables its own query names, which this pre-flight sweep cannot see,
  and the QP re-checks them at execution."
  [model x]
  (when (and repr.resolve/*numeric-ids-allowed?* (pos-int? x))
    [::scoped-content model x]))

(defn- node-scoped-content-ref
  "The tagged ref for a `[\"measure\" {} 44]` / `[\"segment\" {} 43]` clause, or nil."
  [node]
  (when (and (vector? node) (not (map-entry? node)))
    (let [op (nth node 0 nil)]
      (when-let [model (case op
                         ("measure" :measure) :model/Measure
                         ("segment" :segment) :model/Segment
                         nil)]
        ;; the id sits in slot 2 (`[op {} id]`) or slot 1 (`[op id]`, pre-repair)
        (or (numeric-scoped-content-ref model (nth node 2 nil))
            (numeric-scoped-content-ref model (nth node 1 nil)))))))

(defn- field-ref?
  [x]
  (and (vector? x)
       (not (map-entry? x))
       (= "field" (nth x 0 nil))))

(defn- node-table-fks
  [node]
  (cond
    (map? node)
    (keep identity [(portable-table-fk (get node "source-table"))
                    (numeric-table-id (get node "source-table"))
                    (portable-field-fk-table (get node "source-field"))
                    (numeric-field-id-ref (get node "source-field"))])

    (node-scoped-content-ref node)
    [(node-scoped-content-ref node)]

    (field-ref? node)
    ;; Both slots, for both forms. Repair inserts the options map later, so an LLM-authored
    ;; `["field", 42]` still carries its target in slot 1 when this pass runs — checking the
    ;; numeric form in slot 2 only (as this did) let that shape through uncollected, and so
    ;; unchecked. The portable form already looked at both slots; the numeric one has to match.
    (keep identity [(or (portable-field-fk-table (nth node 2 nil))
                        (portable-field-fk-table (nth node 1 nil))
                        (numeric-field-id-ref (nth node 2 nil))
                        (numeric-field-id-ref (nth node 1 nil)))])))

(defn- referenced-table-fks
  "Every table reference in the query: portable `[db schema table]` FKs, plus bare table ids on the
  numeric-id surface."
  [parsed-query]
  (into []
        (comp (mapcat node-table-fks) (distinct))
        (tree-seq coll? seq parsed-query)))

(defn- fk-slots
  "The keys or indexes of `node` that can hold a portable table or field FK: `source-table` and `source-field` in a
  map, and slots 1 and 2 of a field ref."
  [node]
  (cond
    (map? node)       (filter #(contains? node %) ["source-table" "source-field"])
    ;; Repair inserts the options map later, so an LLM-authored ref can still carry its FK in slot 1.
    (field-ref? node) (filter #(< % (count node)) [1 2])
    :else             nil))

(defn- fk-slot-values
  "Every value in an FK slot of `parsed-query`, as [[fk-slots]] defines them."
  [parsed-query]
  (for [node (tree-seq coll? seq parsed-query)
        k    (fk-slots node)]
    (get node k)))

(defn- fk-schema-and-table
  "The `[schema table-name]` of `x` when it is a portable table or field FK into the database named `db-name`, or nil.
  Surrounding double quotes on each segment are ignored."
  [db-name x]
  (when (vector? x)
    ;; Repair strips these quotes from field targets later, after the permission sweep this has to run before.
    (let [[db schema table-name & more] (mapv repr.repair/dequote-identifier x)]
      (when (and (= db-name db)
                 (or (nil? schema) (string? schema))
                 (string? table-name)
                 (every? string? more))
        [schema table-name]))))

(defn- inferred-schema
  "The schema to fill in for a null-schema reference to one of `tables`, which share a name, or nil to keep the null.

  A lone table decides it, and among several the one in `default-schema` does.
  The schemas the query gives that name elsewhere, `named`, can only overrule the pick: when one names another table,
  the reference could mean either, so the null stays.
  When a table without a schema is among them, the null already matches it exactly, so the null stays."
  [named default-schema tables]
  (let [schemas (map :schema tables)
        pick    (if (next schemas)
                  ;; An unqualified name in SQL resolves to the default schema too.
                  (some #{default-schema} schemas)
                  (first schemas))]
    (when (and (every? some? schemas)
               (every? #{pick} named))
      pick)))

(defn- inferred-schemas
  "A map from table name to the schema [[inferred-schema]] picks for it, for each table name that `refs` give a null
  schema.
  The `refs` are `[schema table-name]` pairs naming tables in the database with `database-id`, and the candidates are
  the tables there that the current user can query. Under [[shared/curated-only?]], a name with a curated candidate
  resolves among its curated candidates only."
  [database-id default-schema refs]
  (let [table-names (into #{} (keep (fn [[schema table-name]] (when (nil? schema) table-name))) refs)
        named       (reduce (fn [m [schema table-name]]
                              (cond-> m schema (update table-name (fnil conj #{}) schema)))
                            {}
                            refs)
        tables      (when (seq table-names)
                      (->> (metabot.db/active-visible-tables-named database-id (vec table-names))
                           ;; A MySQL app DB compares names without case.
                           (filter #(contains? table-names (:name %)))))
        ;; Only tables the user can query count, so a filled-in schema never names a table the permission sweep would
        ;; reject, and whether a name gets one says nothing about tables the user cannot use.
        queryable   (when (seq tables)
                      (metabot.perms/queryable-table-ids (map :id tables)))
        tables      (filter #(contains? queryable (:id %)) tables)
        ;; A curated-only Metabot refuses an uncurated source, so a name with a curated table resolves among those.
        ;; A name without one keeps every candidate: a table can be usable through curated content that covers it.
        curated     (when (and (seq tables) (shared/curated-only?))
                      (into #{}
                            (map second)
                            (curation/curated-ids (map (fn [{:keys [id]}] ["table" id]) tables))))]
    (u/for-map [[table-name same-name] (group-by :name tables)
                :let  [same-name (or (not-empty (filter #(contains? curated (:id %)) same-name))
                                     same-name)
                       schema    (inferred-schema (get named table-name) default-schema same-name)]
                :when schema]
      [table-name schema])))

(defn- fill-in-null-schemas
  "`parsed-query` with a schema in place of the null in each portable table or field FK that [[inferred-schemas]]
  picks one for."
  [metadata-provider parsed-query]
  (let [{database-id :id, db-name :name, :keys [default-schema]} (lib.metadata/database metadata-provider)
        refs    (keep #(fk-schema-and-table db-name %) (fk-slot-values parsed-query))
        schemas (inferred-schemas database-id default-schema refs)
        fill-in (fn [x]
                  (if-let [schema (when-let [[current table-name] (fk-schema-and-table db-name x)]
                                    (when (nil? current)
                                      (get schemas table-name)))]
                    (assoc x 1 schema)
                    x))]
    (if (empty? schemas)
      parsed-query
      (walk/postwalk (fn [node]
                       (reduce #(update %1 %2 fill-in) node (fk-slots node)))
                     parsed-query))))

(def ^:private unresolved-table-fk-errors
  #{:unknown-table :ambiguous-table :unknown-database :cross-database-table})

;;; ----- the numeric-id boundary contract -------------------------------------------------
;;;
;;; A portable reference names a table or column, and resolution answers "is there something
;;; with this name, in this database, that the caller may use?" — so being in the query's
;;; database, and being a column the warehouse actually exposes, both fall out of resolving the
;;; name. A bare numeric id skips all of that: it is an LLM-authored integer pointing at a row.
;;;
;;; These two helpers put that contract back. Everything the numeric dialect accepts goes
;;; through the query's own metadata provider, which is scoped to the query's database — so a
;;; table in another database simply is not there. On top of that we re-apply the visibility
;;; rules, because `metadata-spec->honey-sql` deliberately drops its active/visibility filter
;;; for by-id lookups (`active-only?` is `(not (or id-set name-set))`): asking for a specific
;;; id is normally a deliberate act by trusted code, which is exactly the assumption an
;;; agent-authored id breaks.

(defn- visible-table
  "The table `table-id` names, as seen from `metadata-provider`, or nil when it is not a table
  this query may reference: a table in another database (the provider is database-scoped, so it
  is simply absent), an inactive one, or one the warehouse hides."
  [metadata-provider table-id]
  ;; Any lookup failure — not just a miss — is treated as "not referenceable". This pass decides
  ;; only what a numeric id is allowed to name; it is deliberately not the place a provider
  ;; outage is diagnosed, and failing closed here is the safe direction.
  (when-let [table (try
                     (lib.metadata.protocols/table metadata-provider table-id)
                     (catch Exception _ nil))]
    (when (and (not (false? (:active table)))
               (not (contains? #{:hidden "hidden"} (:data-layer table))))
      table)))

(def ^:private hidden-field-visibility-types
  "Field visibility types the warehouse marks as not for querying."
  #{:sensitive :retired})

(defn- field-itself-visible?
  "The per-field half of [[visible-field]]: active, and not marked unqueryable. Says nothing
  about the field's table or its ancestors."
  [field]
  (and (some? field)
       (not (false? (:active field)))
       (not (contains? hidden-field-visibility-types (:visibility-type field)))))

(defn- fetch-field
  "`field-id` from `metadata-provider`, or nil. Catch-all for the same reason as
  [[visible-table]]: fail closed, diagnose elsewhere."
  [metadata-provider field-id]
  (try
    (lib.metadata.protocols/field metadata-provider field-id)
    (catch Exception _ nil)))

(def ^:private max-parent-chain-depth
  "Depth bound for the `:parent-id` walk. JSON-unfolded columns nest a handful deep at most; the
  bound is here so a cyclic or corrupt chain cannot spin, not because real data approaches it."
  50)

(defn- visible-field
  "The field `field-id` names, as seen from `metadata-provider`, or nil when it is not a field
  this query may reference — same rules as [[visible-table]], plus the field-level visibility
  types. `:sensitive` and `:retired` columns are excluded: the warehouse marks them as not for
  querying, and the portable dialect cannot name them because they are absent from the by-name
  fetch.

  Walks the whole `:parent-id` chain, not just the named field. A JSON column unfolds into child
  fields that carry their own visibility, so a perfectly ordinary-looking child of a `:sensitive`
  parent would otherwise be referenceable by id — reaching inside a column the warehouse marked
  unqueryable. Hiding a parent has to hide everything under it.

  The walk checks each ancestor's own visibility, not its `:table-id`. Sync is the only writer
  of `parent_id` and always threads a field's table and parent together; there is no API that
  sets it, so a cross-table chain would take direct app-DB manipulation. The leaf's table is
  checked, which is the reference the query actually names."
  [metadata-provider field-id]
  (when-let [field (fetch-field metadata-provider field-id)]
    (when (and (field-itself-visible? field)
               ;; the field's own table has to be referenceable too
               (visible-table metadata-provider (:table-id field))
               ;; …as does every ancestor, for its own sake
               (loop [parent-id (:parent-id field)
                      depth     0]
                 (cond
                   (nil? parent-id)                 true
                   (>= depth max-parent-chain-depth) false
                   :else (when-let [parent (fetch-field metadata-provider parent-id)]
                           (when (field-itself-visible? parent)
                             (recur (:parent-id parent) (inc depth)))))))
      field)))

(defn- resolve-field-id->table-id
  "The table a numeric field id lives on, via the metadata provider, or nil when the field is not
  one this query may reference (see [[visible-field]]).

  Returning nil leaves the table out of the permission sweep, which is safe precisely because
  the same predicate gates the id downstream: a field that fails here never resolves either, so
  there is no table to check. `assert-numeric-ids-are-referenceable!` raises the agent-facing
  error; this pass only decides what to permission-check."
  [metadata-provider field-id]
  (:table-id (visible-field metadata-provider field-id)))

(defn- resolve-table-fk
  [metadata-provider store table-fk]
  (cond
    (pos-int? table-fk)
    ;; Already a table id, but not necessarily one this query may reference. Resolve it through
    ;; the (database-scoped) provider rather than trusting the integer: a table in another
    ;; database is absent there, and `api/query-check` would not catch that on its own — it asks
    ;; whether the caller can query *that* table, never whether it belongs to this query's
    ;; database. nil here leaves it unchecked, which is safe because
    ;; `assert-numeric-ids-are-referenceable!` has already rejected the query.
    (:id (visible-table metadata-provider table-fk))

    ;; A numeric field id: check the table the field lives on, not the id itself.
    (and (vector? table-fk) (= ::field-id (nth table-fk 0 nil)))
    (resolve-field-id->table-id metadata-provider (nth table-fk 1))

    ;; A numeric measure / segment id: same idea, via the table it is scoped to. The lookup goes
    ;; through the read-checked store, so an unreadable one resolves to nil and is skipped —
    ;; `assert-numeric-ids-are-referenceable!` is what turns that into the caller-facing error.
    (and (vector? table-fk) (= ::scoped-content (nth table-fk 0 nil)))
    (let [[_ model id] table-fk
          row (try
                (case model
                  :model/Measure (serialization.protocol.mp/measure-by-id permission-aware-content-store id)
                  :model/Segment (serialization.protocol.mp/segment-by-id permission-aware-content-store id)
                  nil)
                (catch Exception _ nil))]
      (when-let [table-id (or (:table-id row) (:table_id row))]
        (:id (visible-table metadata-provider table-id))))

    :else
    (try
      (get (serialization.resolve/table-ids store #{table-fk} (repr.resolve/import-opts)) table-fk)
      (catch clojure.lang.ExceptionInfo e
        (when-not (contains? unresolved-table-fk-errors (:error (ex-data e)))
          (throw e))
        nil))))

(defn- assert-numeric-ids-are-referenceable!
  "Reject every numeric table / field id in `parsed-query` that this query may not reference,
  before anything looks the ids up for real.

  This is the numeric dialect's equivalent of name resolution failing on the portable path. It
  runs ahead of the permission sweep on purpose: `api/query-check` asks whether the caller may
  query a given table, not whether that table belongs to *this* query's database, so an id from
  another database would otherwise pass the check and travel on into repair. Errors are phrased
  as plain not-found — an id being absent, hidden, or in the wrong database are all the same
  answer to the agent, and distinguishing them would report on rows it cannot otherwise see."
  [metadata-provider parsed-query]
  (when repr.resolve/*numeric-ids-allowed?*
    (doseq [ref (referenced-table-fks parsed-query)]
      (cond
        (pos-int? ref)
        (when-not (visible-table metadata-provider ref)
          (throw (ex-info (format "No table found with id %s." (str ref))
                          {:agent-error? true
                           :status-code  400
                           :error        :unknown-table-id
                           :table-id     ref})))

        (and (vector? ref) (= ::field-id (nth ref 0 nil)))
        (let [field-id (nth ref 1)]
          (when-not (visible-field metadata-provider field-id)
            (throw (ex-info (format "No field found with id %s." (str field-id))
                            {:agent-error? true
                             :status-code  400
                             :error        :unknown-field-id
                             :field-id     field-id}))))

        (and (vector? ref) (= ::scoped-content (nth ref 0 nil)))
        (let [[_ model id] ref]
          (when-not (resolve-table-fk metadata-provider nil ref)
            (throw (ex-info (if (= model :model/Measure)
                              (format "No measure found with id %s." (str id))
                              (format "No segment found with id %s." (str id)))
                            {:agent-error? true
                             :status-code  400
                             :error        (if (= model :model/Measure)
                                             :unknown-measure-id
                                             :unknown-segment-id)
                             :content-id   id}))))

        :else nil))))

(defn- numeric-ref?
  "Was this collected reference authored as a bare id rather than a portable one? Numeric refs
  are the raw table id, or the `[::field-id n]` tag [[numeric-field-id-ref]] produces."
  [table-fk]
  (or (pos-int? table-fk)
      (and (vector? table-fk)
           (contains? #{::field-id ::scoped-content} (nth table-fk 0 nil)))))

(defn- query-check-table!
  "`api/query-check` the table, translating a denial on a *numeric* reference into the same
  not-found error an absent id produces.

  `mi/can-read?` (which gates [[visible-table]] and the first-stage lookup) is strictly weaker
  than `mi/can-query?`: only `can-read?` has the `manage-table-metadata :yes` disjunct. So a
  metadata-only user passes every earlier gate and lands here, and a bare 403 would confirm the
  table exists, is active, and is in this database — the oracle the numeric path exists to
  close, one step further along than the first-stage lookup that already closes it.

  The portable path keeps its 403: its references are unguessable names, so there is nothing to
  enumerate, and callers there benefit from the accurate status."
  [table-fk table-id]
  (if (numeric-ref? table-fk)
    (try
      (api/query-check :model/Table table-id)
      (catch clojure.lang.ExceptionInfo e
        (if (= 403 (:status-code (ex-data e)))
          (throw (ex-info (format "No table found with id %s." (str table-id))
                          {:agent-error? true
                           :status-code  400
                           :error        :unknown-table-id
                           :table-id     table-id}))
          (throw e))))
    (api/query-check :model/Table table-id)))

(defn- check-source-table-query-permissions!
  ([metadata-provider portable-query]
   (check-source-table-query-permissions! metadata-provider portable-query #{}))

  ([metadata-provider portable-query already-checked]
   (if-let [table-fks (not-empty (referenced-table-fks portable-query))]
     (let [store (serialization.protocol.mp/import-store metadata-provider permission-aware-content-store)]
       (reduce (fn [checked table-fk]
                 (if-let [table-id (resolve-table-fk metadata-provider store table-fk)]
                   (if (contains? checked table-id)
                     checked
                     (do (query-check-table! table-fk table-id)
                         (conj checked table-id)))
                   checked))
               already-checked
               table-fks))
     already-checked)))

(defn- uncurated-source!
  "Reject the query: a curated-only Metabot may not read `uncurated`, the `[kind id]` pairs it names."
  [uncurated]
  (throw (ex-info (str "This Metabot only uses curated content, "
                       "and the query reads a table, model, or metric that is not curated.")
                  {:agent-error? true
                   :status-code  400
                   :error        :uncurated-source
                   :uncurated    (vec uncurated)})))

(defn- portable-metric-refs
  "The ids the metric references in `parsed-query` carry: `[\"metric\" opts id]` or `[\"metric\" id]`, with `id` an
  entity id or, on the numeric-id surface, a card id."
  [parsed-query]
  (into []
        (comp (filter #(and (vector? %) (not (map-entry? %)) (= "metric" (nth % 0 nil))))
              (keep #(let [id (if (map? (nth % 1 nil)) (nth % 2 nil) (nth % 1 nil))]
                       (when (or (string? id) (pos-int? id)) id)))
              (distinct))
        (tree-seq coll? seq parsed-query)))

(defn- source-card-refs
  "Every `source-card:` in `parsed-query`, first stage, later stages, and joins: entity ids, or card ids on the
  numeric-id surface."
  [parsed-query]
  (into []
        (comp (filter map?)
              (keep #(get % "source-card"))
              (filter #(or (string? %) (pos-int? %)))
              (distinct))
        (tree-seq coll? seq parsed-query)))

(defn- readable-cards-by-ref
  "A function from each of `refs` to the Card it names, when that Card exists and the current user can read it; nil
  otherwise, which leaves a missing or unreadable Card to resolve's own answer."
  [refs]
  (let [by-eid    (metabot.db/cards-with-entity-ids (into [] (comp (filter string?) (distinct)) refs))
        by-id     (if repr.resolve/*numeric-ids-allowed?*
                    (metabot.db/cards-with-ids (into [] (comp (filter pos-int?) (distinct)) refs))
                    [])
        readable  (into #{} (map :id) (mi/readable (into by-eid by-id)))
        eid->card (into {} (comp (filter (comp readable :id)) (map (juxt :entity_id identity))) by-eid)
        id->card  (into {} (comp (filter (comp readable :id)) (map (juxt :id identity))) by-id)]
    (fn [ref]
      (if (string? ref) (eid->card ref) (id->card ref)))))

(defn- check-curated-portable-sources!
  "Under [[shared/curated-only?]], before repair reads the query: reject it when its first-stage source, a Card it
  reads, or a table it references is neither curated nor reachable from curated content it references. Repair's
  errors name the columns of the tables and cards they touch, so an uncurated source has to be refused before it
  runs. This is the coarse gate: it judges the ids the portable query names by the rule of
  [[curation/uncurated-sources]], the tables every field reference names included and measures and segments
  excluded; [[check-curated-query-sources!]] judges the resolved query by the same rule. `table-ids` are the tables
  [[check-source-table-query-permissions!]] resolved."
  [metadata-provider parsed-query table-ids]
  (when (shared/curated-only?)
    (let [source-ref   (or (first-stage-source-card-eid parsed-query)
                           (when repr.resolve/*numeric-ids-allowed?*
                             (first-stage-numeric-source-card parsed-query)))
          card-refs    (source-card-refs parsed-query)
          metric-refs  (portable-metric-refs parsed-query)
          card-by-ref  (readable-cards-by-ref (cond-> (into card-refs metric-refs) source-ref (conj source-ref)))
          cards        (into [] (keep card-by-ref) card-refs)
          metric-ids   (into #{} (comp (keep card-by-ref) (map :id)) metric-refs)
          ;; a metric Card used as a source is judged as a metric, as the full rule judges it
          metric-ids   (into metric-ids (comp (filter #(= :metric (:type %))) (map :id)) cards)
          card-ids     (into #{} (comp (remove #(= :metric (:type %))) (map :id)) cards)
          source-card  (some-> source-ref card-by-ref :id)
          source-table (when-let [fk (or (first-stage-source-table-fk parsed-query)
                                         (when repr.resolve/*numeric-ids-allowed?*
                                           (first-stage-numeric-source-table parsed-query)))]
                         (resolve-table-fk metadata-provider
                                           (serialization.protocol.mp/import-store metadata-provider
                                                                                   permission-aware-content-store)
                                           fk))
          uncurated    (curation/uncurated-sources metadata-provider
                                                   {:source-table source-table
                                                    :source-card  source-card
                                                    :table        (set table-ids)
                                                    :card         card-ids
                                                    :metric       metric-ids})]
      (when (seq uncurated)
        (uncurated-source! uncurated)))))

(defn- check-curated-query-sources!
  "Under [[shared/curated-only?]], reject `pmbql-query` unless everything it reads is curated, or covered by curated
  content it reads (see [[curation/uncurated-query-sources]] for the rule)."
  [metadata-provider pmbql-query]
  (when (shared/curated-only?)
    (let [uncurated (curation/uncurated-query-sources (lib/query metadata-provider pmbql-query))]
      (when (seq uncurated)
        (uncurated-source! uncurated)))))

(defn resolve-database-id-from-first-stage
  "Resolve the application database id from the first stage's source.

  Public only so tests can stub it. Strategy:

    * If `stages[0].source-table` is a portable FK `[db schema table]`, look up the database
      by that `db` name. Unknown / ambiguous names surface `:unknown-database` / `:ambiguous-database-name`
      agent-errors.
    * On a surface that accepts numeric ids, a numeric `stages[0].source-table` resolves through
      the table row's `:db_id`. Unknown / inactive / unreadable ids surface `:unknown-table-id`.
    * Otherwise, if `stages[0].source-card` is an entity_id string, look up the card by entity_id
      and use its `:database_id`. Unknown entity_id surfaces `:unknown-card`. On a numeric-id
      surface a numeric `source-card` resolves the same way, behind a read check.
    * Otherwise, surface `:missing-source-in-first-stage`.

  All error paths are raised with `:agent-error? true` so the tool wrapper can relay a clean
  message to the LLM instead of a stack trace.

  Note: the `database:` field at the top level of the query is intentionally NOT consulted.
  It's a spec-mandated but redundant field (the source already identifies the database); a
  repair pass stamps it after we've resolved the id via this function. See `repr-plan.md`
  step 14 follow-up."
  [parsed-query]
  (detect-metabase-uri-source-table! parsed-query)
  (let [source-table-fk     (first-stage-source-table-fk parsed-query)
        numeric-table       (when repr.resolve/*numeric-ids-allowed?*
                              (first-stage-numeric-source-table parsed-query))
        source-card-eid     (first-stage-source-card-eid parsed-query)
        numeric-card        (when repr.resolve/*numeric-ids-allowed?*
                              (first-stage-numeric-source-card parsed-query))]
    (cond
      source-table-fk
      (let [db-name (nth source-table-fk 0)
            ids     (metabot.db/database-ids-by-name db-name)]
        (case (count ids)
          0 (throw (ex-info (format "Unknown database: `%s`." db-name)
                            {:agent-error? true
                             :status-code  400
                             :error        :unknown-database
                             :database     db-name}))
          1 (first ids)
          (throw (ex-info (format "Multiple databases share the name `%s` (ids: %s)."
                                  db-name (pr-str (vec (sort ids))))
                          {:agent-error? true
                           :status-code  400
                           :error        :ambiguous-database-name
                           :database     db-name
                           :database-ids (vec (sort ids))}))))

      numeric-table
      ;; Read-checked, and reporting a table the caller may not see exactly as it reports one
      ;; that does not exist: this lookup runs before the metadata provider exists (it is what
      ;; decides which provider to build), so an unchecked existence answer here would let the
      ;; id argument enumerate table ids across databases the caller cannot otherwise see.
      (or (metabot.db/readable-active-table-database-id numeric-table)
          ;; `:unknown-table-id`, not `:unknown-table`: a portable-FK miss (`:unknown-table`)
          ;; recovers by naming a portable FK, which is wrong advice for a numeric-id caller.
          (throw (ex-info (format "No table found with id %s."
                                  (str numeric-table))
                          {:agent-error? true
                           :status-code  400
                           :error        :unknown-table-id
                           :table-id     numeric-table})))

      source-card-eid
      (if-let [card (tools.u/get-card-by-entity-id source-card-eid)]
        (:database_id card)
        (throw (ex-info (format "No saved question or model found with entity_id %s." (pr-str source-card-eid))
                        {:agent-error? true
                         :status-code  400
                         :error        :unknown-card
                         :entity-id    source-card-eid})))

      numeric-card
      (let [card-id  numeric-card
            card     (metabot.db/card card-id)
            ;; Read-check here rather than let the 403 escape: an unreadable card and an absent
            ;; one must be reported identically, or the status code tells a caller whether a
            ;; hidden card exists. Same collapse the read-checked content store applies to every
            ;; other content lookup, and the same one the numeric table branch already had.
            readable (when card
                       (try
                         (api/read-check card)
                         true
                         (catch clojure.lang.ExceptionInfo e
                           (if (= 403 (:status-code (ex-data e)))
                             false
                             (throw e)))))]
        (when-not readable
          (throw (ex-info (format "No saved question or model found with id %s."
                                  (str card-id))
                          {:agent-error? true
                           :status-code  400
                           ;; the numeric-specific key, matching `export-card-by-id` — a numeric
                           ;; miss and a portable-entity_id miss want different recovery advice
                           :error        :unknown-card-id
                           :card-id      card-id})))
        (:database_id card))

      :else
      (throw (ex-info "First stage must have either `source-table:` or `source-card:`; neither was found in `stages[0]`."
                      {:agent-error? true
                       :status-code  400
                       :error        :missing-source-in-first-stage})))))

;;; ---------------------------------------- Implicit joins ----------------------------------------

(defn- field-ref-for-error
  "Return `field-ref` with Field references unless the caller accepts numeric IDs."
  [metadata-provider field-ref]
  (if repr.resolve/*numeric-ids-allowed?*
    field-ref
    (first (serialization/export-in-bulk (serialization.protocol.mp/export-store metadata-provider
                                                                                 permission-aware-content-store)
                                         [field-ref]
                                         serialization/walk-export-refs))))

(defn- foreign-key-target-table-id
  [metadata-provider field]
  (some->> (:fk-target-field-id field) (lib.metadata/field metadata-provider) :table-id))

(defn- direct-source-field-hint
  [metadata-provider columns table-id table-name]
  (when-let [field-ids (seq (distinct (keep (fn [column]
                                              (when (and (= table-id (:table-id column))
                                                         (nil? (:fk-join-alias column)))
                                                (:fk-field-id column)))
                                            columns)))]
    (let [fields          (lib.metadata/bulk-metadata metadata-provider :metadata/column field-ids)
          queryable-tables (metabot.perms/queryable-table-ids (into #{} (keep :table-id) fields))
          fields          (->> fields
                               (filter #(contains? queryable-tables (:table-id %)))
                               (filter #(visible-field metadata-provider (:id %)))
                               entity-details/permission-filter-columns
                               (filter #(= table-id (foreign-key-target-table-id metadata-provider %))))]
      (when (seq fields)
        (format "Use `source-field` %s to reach %s directly."
                (str/join " or " (map #(pr-str (nth (field-ref-for-error metadata-provider [:field {} (:id %)]) 2)) fields))
                table-name)))))

(defn- intermediate-source-field
  [metadata-provider from-table-id to-table-id]
  (let [fields (->> (serialization.protocol.mp/outbound-fks-from-table metadata-provider from-table-id)
                    (map :source-field)
                    (filter #(visible-field metadata-provider (:id %)))
                    entity-details/permission-filter-columns
                    (filter #(= to-table-id (foreign-key-target-table-id metadata-provider %))))]
    (when (= 1 (count fields))
      (first fields))))

(defn- wrong-source-field-error
  "Return an agent error for a field reached through an invalid foreign key."
  [metadata-provider [_ {:keys [source-field source-field-join-alias]} target] table-id fk-table-id columns]
  (let [table-name    (pr-str (:name (lib.metadata.protocols/table metadata-provider table-id)))
        ;; The metadata provider skips permission checks, so name the key's table only if the user may query it
        fk-table-name (when (and fk-table-id (contains? (metabot.perms/queryable-table-ids #{fk-table-id}) fk-table-id))
                        (pr-str (:name (lib.metadata.protocols/table metadata-provider fk-table-id))))]
    (ex-info (str (if fk-table-name
                    (format "Field %s is on table %s, but its `source-field` %s is a foreign key to table %s, so the field cannot be reached through it."
                            (pr-str target) table-name (pr-str source-field) fk-table-name)
                    (format "Field %s is on table %s, but its `source-field` %s is not a foreign key to that table, so the field cannot be reached through it."
                            (pr-str target) table-name (pr-str source-field)))
                  " "
                  (or (direct-source-field-hint metadata-provider columns table-id table-name)
                      (when fk-table-name
                        (when-let [field (intermediate-source-field metadata-provider fk-table-id table-id)]
                          (format "%s has a foreign key to %s: join %s explicitly on %s%s, then reference the field with `source-field` %s and `source-field-join-alias` set to the new join's alias."
                                  fk-table-name table-name fk-table-name (pr-str source-field)
                                  (if source-field-join-alias
                                    (format " (set `join-alias` %s on this source key)" (pr-str source-field-join-alias))
                                    "")
                                  (pr-str (nth (field-ref-for-error metadata-provider [:field {} (:id field)]) 2)))))
                      (format "Use a `source-field` that is a foreign key to %s, or join %s explicitly and reference the field with its `join-alias`."
                              table-name table-name)))
             {:agent-error? true
              :status-code  400
              :error        :wrong-source-field})))

(defn- source-field-contexts
  [query]
  (let [contexts (volatile! [])]
    (lib.walk/walk-clauses
     (qp/drop-fields-in-summaries query)
     (fn [query path-type path clause]
       (when (and (lib.util/clause? clause)
                  (= :field (first clause))
                  (:source-field (second clause))
                  (nil? (:join-alias (second clause))))
         (let [stage-path (if (= path-type :lib.walk/join) (lib.walk/join-parent-stage-path path) path)]
           (vswap! contexts conj
                   (lib.walk/apply-f-for-stage-at-path
                    (fn [query stage-number]
                      {:query query :stage-number stage-number :field-ref clause})
                    query stage-path))))
       nil))
    @contexts))

(defn- wrong-source-field?
  [metadata-provider [_ {:keys [source-field]} target]]
  (when (and (pos-int? source-field) (pos-int? target))
    (let [field       (lib.metadata/field metadata-provider target)
          key-field   (lib.metadata/field metadata-provider source-field)
          fk-table-id (foreign-key-target-table-id metadata-provider key-field)]
      (and (:table-id field)
           key-field
           (if (:fk-target-field-id key-field)
             (and fk-table-id (not= (:table-id field) fk-table-id))
             true)))))

(defn- assert-source-fields-reach-their-tables!
  "Reject implicit field references whose source field is not a foreign key to the field's table."
  [pmbql-query]
  (doseq [{:keys [query stage-number field-ref]} (source-field-contexts pmbql-query)
          :let [mp (lib.metadata/->metadata-provider query)]
          :when (wrong-source-field? mp field-ref)]
    (let [[_ {:keys [source-field]} target] field-ref
          field-ids   (set [source-field target])
          fields      (->> (lib.metadata/bulk-metadata mp :metadata/column field-ids)
                           entity-details/permission-filter-columns
                           (u/index-by :id))
          _visible    (when-not (every? fields field-ids)
                        (throw (ex-info "The implicit field reference cannot be resolved with the fields available to you. Use a visible foreign key or an explicit join."
                                        {:agent-error? true :status-code 400 :error :wrong-source-field})))
          table-id    (:table-id (get fields target))
          fk-field    (get fields source-field)
          fk-table-id (foreign-key-target-table-id mp fk-field)
          field-ref   (field-ref-for-error mp field-ref)]
      (throw (wrong-source-field-error mp field-ref table-id fk-table-id (lib/visible-columns query stage-number))))))

;;; ---------------------------------------- Result columns ----------------------------------------

(defn- result-columns-for-query
  "Generate result columns from a MBQL 5 query for LLM consumption, without the columns that the current user may not
  see, such as the columns that a sandbox hides ([[entity-details/permission-filter-columns]])."
  [mbql5-query metadata-provider]
  (let [query (lib/query metadata-provider mbql5-query)
        cols  (entity-details/permission-filter-columns (lib/returned-columns query))]
    (tools.u/->result-columns query cols)))

;;; ---------------------------------------- Query execution ----------------------------------------

(defn- input-error-data?
  [{:keys [status-code agent-error? error]}]
  (or (and status-code (<= 400 status-code 499))
      (and (nil? status-code) (or agent-error? (tools/pipeline-error-code error)))))

(defn database-error?
  "Returns true for database failures that must not be relayed as input errors.
  With `:ignore-status?`, inspect database causes even when an exception carries an explicit client status."
  ([e]
   (database-error? e {}))
  ([e {:keys [ignore-status?]}]
   (let [{:keys [status-code] :as data} (ex-data e)
         causes (u/full-exception-chain e)
         client-error? (and status-code (<= 400 status-code 499))]
     (boolean
      (and (or ignore-status? (not client-error?))
           (or (some #(instance? SQLException %) causes)
               (if ignore-status?
                 (some (fn [cause]
                         (let [data (ex-data cause)]
                           (and (contains? data :toucan2/context-trace)
                                (not (input-error-data? data)))))
                       causes)
                 (and (not (input-error-data? data))
                      (some #(contains? (ex-data %) :toucan2/context-trace) causes)))))))))

(def ^:private preprocessing-message-limit 300)

(defn- preprocessing-rejection-message
  [cause]
  (if (contains? #{:invalid-query :unsupported-feature} (:type (ex-data cause)))
    (quoting/quoted (u/truncate (or (ex-message cause) "Invalid query.") preprocessing-message-limit))
    (when (instance? clojure.lang.ExceptionInfo cause)
      (case (ex-message cause)
        "Incompatible metric"
        (str "A metric is incompatible with this query stage. Use a metric that applies to the stage's "
             "source table and columns.")

        "Failed to replace metric"
        (str (appearance/application-name) " could not expand a metric reference. Check that it is in an "
             "aggregation and applies to this stage's source.")

        nil))))

(defn- preprocessing-rejection
  "The sentence that says why the query processor rejects a query, when `e` is that rejection, or nil.

  A rejection is a known error of one preprocessing middleware. A permission, app-DB or warehouse failure is not one,
  and nor is an error that the query processor does not know, such as a full connection pool."
  [e]
  (when (and (= :qp (:type (ex-data e)))
             (:fn (ex-data e))
             (not-any? #(or (= 403 (:status-code (ex-data %)))
                            (instance? SQLException %)
                            (contains? (ex-data %) :toucan2/context-trace))
                       (u/full-exception-chain e)))
    (preprocessing-rejection-message (ex-cause e))))

;;; ----- a saved question, model or metric that the user cannot run ----------------------------

(defn- card-source-not-runnable!
  "Reject the query: the current user can read `card`, but not the data or the saved questions under it."
  [card]
  (throw (ex-info (format (str "You can open %s, but you do not have access to the data or the saved questions "
                               "under it, so no query on it can run.")
                          (quoting/quoted (:name card)))
                  {:agent-error? true
                   :status-code  403
                   :error        :card-source-not-runnable})))

(defn- card-preprocessing-failed!
  "Reject the query: the query processor cannot prepare the query of `card`, so no query on it can run.

  `cause` stays out of the message. It can name a table that the current user cannot view."
  [card cause]
  (throw (ex-info (format "%s cannot prepare the query of %s, so no query on it can run."
                          (appearance/application-name)
                          (quoting/quoted (:name card)))
                  {:agent-error? true
                   :status-code  400
                   :error        :card-source-preprocessing-failed}
                  cause)))

(defn- card-source-nested-queries-disabled!
  "Reject the query: nested queries are disabled, so the query processor runs no query on `card`."
  [card cause]
  (throw (ex-info (format "Nested queries are disabled, so no query on %s can run." (quoting/quoted (:name card)))
                  {:agent-error? true
                   :status-code  400
                   :error        :card-source-nested-queries-disabled}
                  cause)))

(defn- nested-queries-refusal?
  "Whether `e` is the query processor's refusal of a card source while nested queries are disabled."
  [e]
  (and (not (lib-be/enable-nested-queries))
       ;; preprocessing wraps the refusal in a `:qp` error. The audit refusal has the same `:type`, so the setting is
       ;; what tells the two apart.
       (some #(= :disabled-feature (:type (ex-data %))) (u/full-exception-chain e))))

(def ^:private permanent-failure-throwers
  "The functions that throw a bare `Exception` for a failure that a retry does not change: a table under the card is
  inactive, the card was deleted after the read, and the driver of its database cannot load or does not register."
  '#{metabase.query-processor.middleware.permissions/throw-inactive-table-error
     metabase.query-permissions.impl/found-card
     metabase.driver.impl/require-driver-ns
     metabase.driver.impl/load-driver-namespace-if-needed!})

(defn- function-class-pattern
  "A regex that matches the JVM class names of the code in the body of the function `fn-symbol`."
  [fn-symbol]
  (let [quoted (fn [s] (Pattern/quote (munge s)))]
    (re-pattern
     (str (quoted (namespace fn-symbol)) "\\$"
          ;; a `defn` compiles to `<ns>$<name>`. A `mu/defn` compiles to the same class in production, but with
          ;; instrumentation, in dev and test, to `<ns>$fn__<n>$<name>&__<n>`.
          "(?:" (quoted (name fn-symbol))
          "|fn__\\d+\\$" (quoted (str (name fn-symbol) "&")) "__\\d+)"
          ;; a closure in the function body has a class name of its own, `<function class>$fn__<n>`
          "(?:\\$.*)?"))))

(def ^:private permanent-failure-class-patterns
  "The class name patterns of [[permanent-failure-throwers]]."
  (mapv function-class-pattern permanent-failure-throwers))

(defn- permanent-bare-exception?
  "Whether `e` is a bare `Exception` that one of [[permanent-failure-throwers]] threw.

  These exceptions carry no `ex-data`, and their messages are translated, so the function that made `e`, the first
  frame of its stack trace, is what tells them apart from an unknown failure."
  [^Throwable e]
  (boolean
   (when (= Exception (class e))
     (when-let [^StackTraceElement frame (first (.getStackTrace e))]
       (let [class-name (.getClassName frame)]
         (some #(re-matches % class-name) permanent-failure-class-patterns))))))

(defn- without-pivot
  "`card` metadata whose saved query has no `:pivot` on any stage."
  [card]
  (cond-> card
    (get-in card [:dataset-query :stages])
    (update-in [:dataset-query :stages] (partial mapv #(dissoc % :pivot)))))

(defn- card-check-metadata-provider
  "The application database metadata provider of `database-id`, which reads each card's saved query without `:pivot`.

    (lib.metadata/card (card-check-metadata-provider db-id) pivot-card-id) ;=> no `:pivot` in its `:dataset-query`"
  [database-id]
  ;; A card keeps `:pivot` on its last stage, and the query processor allows it only on a query's last stage, so a
  ;; stage on that card does not preprocess. `:pivot` is layout and reads no data, and these checks are about the data
  ;; that the user may read.
  (lib.metadata/transforming-metadata-provider
   (fn [{metadata-type :lib/type} results]
     (cond->> results
       (= :metadata/card metadata-type) (mapv without-pivot)))
   (lib-be/application-database-metadata-provider database-id)))

(defn- card-query
  "The query that uses `card` in `role`, `:source` or `:metric`.

  `:source` reads `card` as the `source-card` of its stage, and `:metric` runs `card` alone. For a metric, `lib/query`
  on the card gives the second shape: the metric's own query on its table. The query processor can refuse that shape
  to a user that it lets run a stage on the metric, which the card read authorizes."
  [mp card role]
  (case role
    :source (lib/query mp {:lib/type :mbql.stage/mbql :source-card (:id card)})
    :metric (lib/query mp (lib.metadata/card mp (:id card)))))

(defn- card-runnable?
  "Whether the query processor lets the current user run the query that uses `card` in `role`.

  [[card-query]] builds that query. Throws [[card-source-nested-queries-disabled!]] when nested queries are disabled,
  and [[card-preprocessing-failed!]] when the query processor rejects the query of `card`. Rethrows a failure that is
  none of these and not a permission refusal."
  [card role]
  (let [mp (card-check-metadata-provider (:database_id card))]
    (try
      (shared.content-store/card-sources-accessible? (card-query mp card role))
      (catch Exception e
        ;; Fail closed: nothing here lets the build go on. An app-DB failure stays an internal error, and a
        ;; permission failure is a denial. Only a rejection that `check-query-preprocessing!` also knows says that the
        ;; card is broken, and only disabled nested queries say that no card can run: any other failure, such as a
        ;; full connection pool while a native sandbox card loads its metadata, stays an internal error. The
        ;; permission check after preprocessing refuses an audit card with an unwrapped `:invalid-query` or
        ;; `:disabled-feature` error. Outside preprocessing, a card over an inactive table, a deleted card and a driver
        ;; that cannot load or does not register give a bare `Exception`; any other one stays an internal error. A
        ;; required variable with no default has no value here, since a query on the card cannot set it.
        (cond
          (database-error? e)                                                (throw e)
          (some #(= 403 (:status-code (ex-data %))) (u/full-exception-chain e)) false
          (nested-queries-refusal? e)                                        (card-source-nested-queries-disabled! card e)
          (or (preprocessing-rejection e)
              (contains? #{:invalid-query :disabled-feature} (:type (ex-data e)))
              (qp.error-type/missing-required-parameter? e)
              (permanent-bare-exception? e))                                 (card-preprocessing-failed! card e)
          :else                                                              (throw e))))))

(defn- metric-runnable-on-card?
  "Whether the query processor lets the current user run `metric` as the aggregation of a stage on `card`."
  [card metric]
  (let [mp (card-check-metadata-provider (:database_id card))]
    ;; nil for a card that is not a metric, or that is in another database
    (when-let [metric-metadata (lib.metadata/metric mp (:id metric))]
      (try
        (shared.content-store/card-sources-accessible?
         (tools.u/metric-on-card-query mp (:id card) metric-metadata))
        (catch Exception e
          ;; The metric already failed alone, so any other failure, such as an incompatible metric, keeps that refusal.
          (if (database-error? e) (throw e) false))))))

(defn- stage-source-refs-by-metric-ref
  "A map from each metric ref in a stage of `parsed-query` to the `source-card:` refs of the stages that reference it.

  A stage that reads no Card gives nil. The stages of a join are their own stages."
  [parsed-query]
  (reduce (fn [acc stage]
            (reduce #(update %1 %2 (fnil conj #{}) (get stage "source-card"))
                    acc
                    (portable-metric-refs (dissoc stage "joins"))))
          {}
          (sequence (comp (filter map?) (mapcat #(get % "stages")) (filter map?))
                    (tree-seq coll? seq parsed-query))))

(defn- check-card-sources-runnable!
  "Reject `parsed-query` when the current user cannot run a query on a Card it reads, as a source or as a metric.

  The query processor refuses such a query, and repair's errors would name the Card's columns. A Card that is missing
  or that the user cannot read is left to resolve's own answer.

  A Card in `source-card:` is checked as the source of a stage, also when it is a metric. A metric
  that the user cannot run alone passes when it runs on the source Card of every stage that references it: the query
  processor lets a view-data user apply a table metric to a model on that table, or to the metric itself.

  The Card with id `checked-card-id`, which the caller has already checked, is not checked again."
  [parsed-query checked-card-id]
  (let [source-refs    (source-card-refs parsed-query)
        metric-refs    (portable-metric-refs parsed-query)
        source-ref?    (set source-refs)
        metric-ref?    (set metric-refs)
        refs           (distinct (concat source-refs metric-refs))
        card-by-ref    (readable-cards-by-ref refs)
        metric-sources (stage-source-refs-by-metric-ref parsed-query)
        metric-ok?     (fn [ref card]
                         (or (card-runnable? card :metric)
                             (when-let [sources (seq (get metric-sources ref))]
                               (every? #(some-> % card-by-ref (metric-runnable-on-card? card)) sources))))
        runnable?      (fn [ref card]
                         (or (= checked-card-id (:id card))
                             (and (or (not (source-ref? ref)) (card-runnable? card :source))
                                  (or (not (metric-ref? ref)) (metric-ok? ref card)))))]
    (when-let [card (some (fn [ref]
                            (when-let [card (card-by-ref ref)]
                              (when-not (runnable? ref card) card)))
                          refs)]
      (card-source-not-runnable! card))))

(defn- has-valid-trailing-clause?
  "Return whether a stage has a nonempty trailing clause with a valid portable structure."
  [stage]
  (boolean
   (some (fn [k]
           (let [clause (get stage k)]
             (and (mr/validate repr/stage-schema (select-keys stage ["lib/type" k]))
                  (or (integer? clause) (seq clause)))))
         ["order-by" "limit" "fields"])))

(defn- as-agent-input-error
  "Return database failures unchanged; wrap other exceptions as agent-input errors.

  A valid trailing clause preserves split advice, even if another clause is malformed.
  Otherwise, a structural error in the unsplit query takes precedence.
  The wrapper sets `:agent-error?` for tool callers and defaults `:status-code` to 400 for HTTP
  callers. Existing status codes are preserved."
  [^clojure.lang.ExceptionInfo e]
  (let [e (if-let [query (when (and (#{:post-agg-filter-with-trailing-clauses
                                       :post-agg-filter-needs-multi-stage} (:error (ex-data e)))
                                    (not (has-valid-trailing-clause? (:stage (ex-data e)))))
                           (:query (ex-data e)))]
            (try
              (repr/validate-query query)
              e
              (catch clojure.lang.ExceptionInfo validation-error
                validation-error))
            e)]
    (if (database-error? e)
      e
      (let [base   (assoc (or (ex-data e) {}) :agent-error? true)
            data   (cond-> base
                     (nil? (:status-code base)) (assoc :status-code 400))]
        (ex-info (ex-message e) data e)))))

(defn- not-runnable-problem
  "What is wrong at a Malli schema `error`, phrased for the LLM, or nil when there is nothing to add
  to Malli's own message. Missing keys the LLM never writes itself are translated into their usual
  cause instead of being named."
  [error]
  (let [missing (when (= :malli.core/missing-key (:type error)) (peek (:in error)))
        message (when-not missing (me/error-message error))]
    (cond
      ;; normalization stamps `:lib/uuid` on every clause; one missing means normalizing a clause
      ;; inside it failed, often because it references something that doesn't exist
      (= :lib/uuid missing)
      "a reference inside it could not be resolved - often a field reference to a column, join alias, or expression that does not exist. Refer to a join's or an earlier stage's columns by their exact machine name (an aggregation is `min`, `count`, `sum`)"

      (= :base-type missing)
      "a field reference by name is missing `base-type` because its type could not be inferred - check that the name is a column this stage or join can reference"

      missing
      (format "missing `%s`" (name missing))

      ;; `:metabase.lib.schema.aggregation/aggregation`'s check, whose message is a function that calls `tru`
      (and (fn? message) (= :aggregation (last (butlast (:in error)))))
      "Aggregations should contain at least one aggregation function. Wrap the calculation in one, such as `sum` or `count`, or move a per-row calculation to `expressions:`"

      ;; the message of `::lib.schema.expression/expression.definition`'s aggregation check
      (= "non-aggregation expression" message)
      (format "%s: aggregation and window functions such as `offset` cannot be custom columns - move them to `aggregation:` or `order-by:`" message))))

(defn- problem-rank
  "Return where `error` sorts among the listed problems: 0 when [[not-runnable-problem]] states its cause,
  1 for Malli's own message, and 2 for a missing `base-type`."
  [error]
  (cond
    (and (= :malli.core/missing-key (:type error))
         (= :base-type (peek (:in error))))                       2
    (not-runnable-problem error)                                 0
    :else                                                        1))

(def ^:private max-not-runnable-problems 3)

(defn- not-runnable-problem-lines
  "Return one line per distinct problem among `errors`, in [[problem-rank]] order.
  Each line gives the problem's first path, how many other places have it, and the problem.
  Lines past [[max-not-runnable-problems]] are replaced by a count.
  Paths use the original stage indexes recorded in `repaired-query`."
  [errors repaired-query]
  (let [located  (for [error (sort-by problem-rank errors)]
                   {:path    (repr/query-path (repr/original-query-path repaired-query (:in error)))
                    :problem (or (not-runnable-problem error) (me/error-message error))})
        paths-of (group-by :problem located)
        lines    (for [problem (distinct (map :problem located))
                       :let    [[path & others] (distinct (map :path (paths-of problem)))
                                n-others         (count others)]]
                   (str path
                        (when others
                          (format " (and %d other %s)" n-others (u/format-plural n-others "place")))
                        ": " problem))
        omitted  (- (count lines) max-not-runnable-problems)]
    (cond-> (vec (take max-not-runnable-problems lines))
      (pos? omitted) (conj (format "and %d more %s" omitted (u/format-plural omitted "problem"))))))

(defn- query-not-runnable-explanation
  "Explain why `pmbql-query` fails the query builder's `canRun` check, or return nil.

  Each distinct problem is listed once, with how many places have it, in [[problem-rank]] order.
  The usual causes are added when [[not-runnable-problem]] cannot explain any of them.
  The optional `repaired-query` supplies the original stage indexes and defaults to `pmbql-query`."
  ([pmbql-query] (query-not-runnable-explanation pmbql-query pmbql-query))
  ([pmbql-query repaired-query]
   (binding [lib.schema.expression/*suppress-expression-type-check?* true]
     (when-let [explanation (mr/explain :metabase.lib.schema/query pmbql-query)]
       (let [errors (:errors explanation)]
         (cond-> (or (some->> (not-runnable-problem-lines errors repaired-query)
                              seq
                              (str/join "; "))
                     "the query does not match the query builder's schema")
           (not-any? not-runnable-problem errors)
           (str ". This usually means a field reference is missing its type or names a column that does not exist, or an aggregation or window function such as `offset` is in `expressions:` instead of `aggregation:` or `order-by:`")))))))

(defn- first-stage-metric-ids
  "Return the IDs of the metrics that the first stage's aggregations reference."
  [query]
  (into #{}
        (match/match-many (lib/aggregations query 0)
          [:metric _ (id :guard pos-int?)]
          id)))

(defn- metric-source-card
  "Return `{metric-id required-source}`, as [[incompatible-metrics]] does, for the metric that the first stage of
  `query` reads as its `source-card`, when that stage does not aggregate the same metric.

  The query processor expands a metric `source-card` only when the query references a metric. Otherwise the stage
  reads the metric's aggregated result, so a `count` gives 1 and a base column is not there. This check is stricter:
  the stage must aggregate this metric.

  A stage that passes this check still goes to [[incompatible-metrics]]. That check accepts the stage for a metric on
  a table, and refuses it for a metric on a model or a saved question, because the stage's `source-card` is not that
  card."
  [mp query]
  ;; Not `lib.util/source-card-id`: it validates the query, and this check runs before the gate that explains an
  ;; invalid query.
  (when-let [card-id (get-in query [:stages 0 :source-card])]
    (let [card (lib.metadata/card mp card-id)]
      (when (and (= :metric (:type card))
                 (not (contains? (first-stage-metric-ids query) card-id)))
        {card-id (tools.u/metric-required-source mp card)}))))

(defn- incompatible-metrics
  "Return the required sources of incompatible metrics in the first stage, sorted by metric ID.

  Return nil when all referenced metrics are compatible. A metric with an unreadable definition has a nil
  requirement and is reported on every source. Classification follows
  [[metabase.metabot.tools.util/metric-required-source]].

  Only source mismatches in the first stage's aggregations are checked. Metrics in later stages, joins, or other
  clauses still reach the query processor, as do other errors such as archived metrics."
  [mp query]
  (let [referenced (first-stage-metric-ids query)]
    (when (seq referenced)
      (let [stage-card-id (lib.util/source-card-id query)
            _             (lib.metadata/bulk-metadata mp :metadata/card (cond-> referenced
                                                                          stage-card-id (conj stage-card-id)))
            ;; Use `::unresolved` so a missing source card cannot match a metric whose table ID is nil.
            stage-table-id (if stage-card-id
                             (or (tools.u/card-source-table-id mp stage-card-id) ::unresolved)
                             (lib.util/source-table-id query))]
        (not-empty
         (into (sorted-map)
               (keep (fn [metric-id]
                       (let [required    (tools.u/metric-required-source mp (lib.metadata/card mp metric-id))
                             compatible? (and required
                                              (tools.u/metric-compatible-with-stage?
                                               required
                                               {:stage-card-id  stage-card-id
                                                :stage-table-id stage-table-id}))]
                         (when-not compatible?
                           [metric-id required]))))
               referenced))))))

(defn- metric-source-descriptions
  "Describe each metric and the source it requires.

  Return `{:descriptions [string ...] :usable-sources {metric-id {:source-table id} | {:source-card id}}}`, with the
  descriptions in the order of `required-by-metric-id`. `required-by-metric-id` maps a metric ID to its
  [[metabase.metabot.tools.util/metric-required-source]]; `mp` supplies the database name for portable FKs.
  Include names and sources only when the current user may access them. `:usable-sources` identifies those same
  sources by numeric ID."
  [mp required-by-metric-id]
  (let [metric-ids   (keys required-by-metric-id)
        required     (vals required-by-metric-id)
        source-cards (into #{} (keep #(when (= :card (:kind %)) (:card-id %))) required)
        source-table-ids (into #{} (keep #(when (= :table (:kind %)) (:table-id %))) required)
        ;; The metadata provider is not permission-aware; names and entity IDs need separate read checks.
        readable     (tools.u/readable-source-cards (into (set metric-ids) source-cards))
        db-name      (:name (lib.metadata/database mp))
        table-id->fk (when (seq source-table-ids)
                       (into {}
                             (comp (filter mi/can-query?)
                                   (map (fn [{:keys [id schema name]}] [id [db-name schema name]])))
                             (t2/hydrate (metabot.db/table-schema-rows (vec source-table-ids)) :can_query)))
        describe     (fn [metric-id]
                       (let [r        (get required-by-metric-id metric-id)
                             eid      (when (= :card (:kind r))
                                        (:entity_id (get readable (:card-id r))))
                             table-fk (when (= :table (:kind r))
                                        (get table-id->fk (:table-id r)))]
                         (str (pr-str (or (:name (get readable metric-id)) metric-id))
                              (cond
                                ;; An unreadable definition, or a multi-stage metric over a native source card.
                                (or (nil? r)
                                    (and (= :table (:kind r)) (nil? (:table-id r))))
                                " (has no usable source)"

                                table-fk
                                (str " (needs source-table: " (json/encode table-fk) ")")

                                eid
                                (str " (needs source-card: " (pr-str eid) ")")

                                :else
                                " (defined on a source you do not have access to)"))))]
    {:descriptions   (mapv describe metric-ids)
     :usable-sources (into {}
                           (keep (fn [[metric-id r]]
                                   (cond
                                     (and (= :table (:kind r)) (contains? table-id->fk (:table-id r)))
                                     [metric-id {:source-table (:table-id r)}]

                                     (and (= :card (:kind r)) (contains? readable (:card-id r)))
                                     [metric-id {:source-card (:card-id r)}])))
                           required-by-metric-id)}))

(defn- incompatible-metric-explanation
  "Describe each incompatible metric and the source it requires.

  Return `{:message ... :usable-sources ...}`, as [[metric-source-descriptions]] does.
  `required-by-metric-id` comes from [[incompatible-metrics]]."
  [mp required-by-metric-id]
  (let [{:keys [descriptions usable-sources]} (metric-source-descriptions mp required-by-metric-id)]
    {:message        (str "These metrics cannot be used on this stage's source: "
                          (str/join ", " descriptions)
                          ". "
                          "Either change the stage's source-table:/source-card: to the one shown for each metric, "
                          "or drop the metric and express the aggregation directly.")
     :usable-sources usable-sources}))

(defn- metric-source-card-explanation
  "Describe the metric that a stage reads as its `source-card`, and the source to use instead.

  Return `{:message ... :usable-sources ...}`, as [[metric-source-descriptions]] does.
  `required-by-metric-id` comes from [[metric-source-card]]."
  [mp required-by-metric-id]
  (let [{:keys [descriptions usable-sources]} (metric-source-descriptions mp required-by-metric-id)]
    {:message        (str "The metric " (first descriptions) " is in `source-card:`. A metric is an aggregation, "
                          "not a source: a stage on a metric reads its result, not its rows. "
                          (if (seq usable-sources)
                            (str "Build the stage on the source shown for the metric, and put the metric in the "
                                 "stage's `aggregation:`.")
                            "Drop the metric, and express its aggregation directly on a table or model."))
     :usable-sources usable-sources}))

(defn- metric-source-error
  "Return the agent error for the metrics in `required-by-metric-id`, with the message and usable sources that
  `explanation` gives for them. `data` carries the `:error` code."
  [mp data explanation required-by-metric-id]
  (let [{:keys [message usable-sources]} (explanation mp required-by-metric-id)]
    (ex-info message
             (assoc data
                    :agent-error?   true
                    :metric-ids     (vec (keys required-by-metric-id))
                    :usable-sources usable-sources
                    :status-code    400))))

(defn- execute-representations-query*
  "Execute a notebook query in the canonical portable MBQL 5 representations format.

  `external-query` is a keyword-keyed Clojure map matching [[metabase.lib.schema/external-query]]
  — what the JSON middleware decodes from the HTTP body, or what the MCP tool layer hands in
  after schema-coercion. Strict shape validation against `::external-query` is the
  responsibility of the entry-point (defendpoint / mu/defn) — this function trusts the input
  shape and concentrates on the LLM-friendly repair passes.

  Pipeline:
    1. Convert to the string-keyed portable form the repair pipeline operates on.
    2. Normalize known stage keys and reject unknown or conflicting keys ([[repr/normalize-stage-keys]]).
    3. Resolve the database id from the first stage's `source-table:` / `source-card:`
       ([[resolve-database-id-from-first-stage]]) and build an application-DB-backed
       `MetadataProvider`.
    4. Run the repair pass (fill in `{}` options, missing `lib/type` markers, stamp the
       top-level `database:`, auto-wire `source-field` for implicit joins, rewrite inline
       `order-by` aggregations to refs, etc.).
    5. Sanity-check the post-repair shape against the portable repair schema.
    6. Resolve portable FKs to numeric IDs and normalize through `lib.schema/query` against the
       metadata-provider.
    6.5. Backstop-gate the resolved query: reject a metric in the first stage's `source-card:` unless that stage
       aggregates the metric ([[metric-source-card]]), mirror the FE `canRun` schema validation
       ([[query-not-runnable-explanation]]), check that implicit field references use a foreign key to their table
       ([[assert-source-fields-reach-their-tables!]]), run the FE expression editor's own
       diagnostics over every custom column / aggregation / filter
       ([[repr.repair/assert-editor-accepts-expressions!]]), then reject a temporal bucket
       sitting on a column that is not temporal
       ([[repr.repair/assert-temporal-buckets-on-temporal-columns!]]), reject automatic bins on a text
       column or on a custom column with no known min and max
       ([[repr.repair/assert-binning-on-numeric-columns!]]), and reject a metric whose
       definition can't run on the stage's source ([[incompatible-metrics]]). Any of these
       failing is a retryable `:agent-error?` - success on a query the editor rejects is
       BOT-1442.
    7. Export that final numeric MBQL 5 back to the portable form for the LLM-facing
       `:query-json` / `query-content` output.

  Returns a map with `:structured-output` and `:instructions` keys. `:repairs` in `:structured-output` names the
  repair passes that changed the query ([[repr.repair/repairs]]). Throws with an
  `:agent-error?` ex-data flag when the LLM input is invalid, so the outer tool wrapper can
  surface a helpful message to the LLM without a stack trace.

  Per `repr-plan.md` step 13, there is no `source_entity` parameter — the query body carries
  everything needed. Per the step-14 follow-up, there is also no top-level `database:` in the
  LLM-facing contract: the database is derived from the first stage's source, and a repair
  pass stamps `database:` into the portable form before lib.schema / resolve need it.

  The Card with id `checked-card-id`, when given, skips the check that the current user can run a query on it
  ([[check-card-sources-runnable!]])."
  [external-query checked-card-id]
  (let [parsed      (try
                      (repr/normalize-stage-keys (repr/external-query->portable external-query))
                      (catch clojure.lang.ExceptionInfo e
                        (throw (as-agent-input-error e))))
        database-id (resolve-database-id-from-first-stage parsed)
        mp          (lib-be/application-database-metadata-provider database-id)
        parsed      (fill-in-null-schemas mp parsed)
        ;; Numeric ids are LLM-authored integers rather than resolved names, so establish that
        ;; each one actually denotes something this query may reference before the permission
        ;; sweep runs against it. No-op on the portable-only surface.
        _refs       (assert-numeric-ids-are-referenceable! mp parsed)
        ;; Permission checks happen before repair/resolve so the metadata-provider-backed pipeline
        ;; never inspects table/card metadata that the current user cannot use.
        checked     (check-source-table-query-permissions! mp parsed)
        _curated    (check-curated-portable-sources! mp parsed checked)
        _cards      (check-card-sources-runnable! parsed checked-card-id)]
    ;; Relay query-input errors while preserving database and permission failures.
    (try
      (let [;; Repair's mini-resolve lookups are best-effort - a failure is logged at debug and the
            ;; clause left alone - and `resolve-query` below resolves the query for real. A refusal
            ;; in there reaches nobody, so it must not go into the audit trail as an access attempt.
            repaired      (binding [shared.content-store/*audit-refusals?* false]
                            (repr.repair/repair mp parsed permission-aware-content-store))
            _perms        (check-source-table-query-permissions! mp repaired checked)
            _validated    (repr/validate-query repaired)
            pmbql-query   (repr.resolve/resolve-query mp repaired permission-aware-content-store)
            _curated      (check-curated-query-sources! mp pmbql-query)
            ;; Before the other gates: a metric source changes which columns the stage has, so their errors would
            ;; send the agent to fix the wrong thing.
            _metric-src   (when-let [bad (metric-source-card mp pmbql-query)]
                            (throw (metric-source-error mp {:error :metric-as-source-card} metric-source-card-explanation bad)))
            _runnable     (when-let [why (query-not-runnable-explanation pmbql-query repaired)]
                            (throw (ex-info (format "The constructed query is not runnable - it would fail the query builder's validation, so it cannot be visualized or saved. Failing paths: %s."
                                                    why)
                                            {:agent-error? true
                                             :error        :query-not-runnable
                                             :status-code  400})))
            _fks-ok       (assert-source-fields-reach-their-tables! pmbql-query)
            ;; The FE expression editor rejects some shapes the (type-check-suppressed) canRun
            ;; gate above accepts - `offset` in a filter, window functions nested in
            ;; aggregations, cyclic expression refs, type-incompatible arguments. Must run
            ;; after the `_runnable` gate: `diagnose-expression` itself validates its query
            ;; argument against the same schema.
            _editor-ok    (repr.repair/assert-editor-accepts-expressions! pmbql-query repaired)
            _buckets-ok   (repr.repair/assert-temporal-buckets-on-temporal-columns! pmbql-query)
            _bins-ok      (repr.repair/assert-binning-on-numeric-columns! pmbql-query)
            ;; Check sources after schema validation so an incompatible metric produces a retryable error before execution.
            _metrics-ok   (when-let [bad (incompatible-metrics mp pmbql-query)]
                            (throw (metric-source-error mp {:error :incompatible-metric} incompatible-metric-explanation bad)))
            exported-repr (repr.resolve/export-query mp pmbql-query permission-aware-content-store)
            _validated'   (try
                            (repr/validate-query exported-repr)
                            (catch clojure.lang.ExceptionInfo e
                              (throw (IllegalStateException.
                                      "Exported representations query has an invalid structure." e))))
            query-id      (u/generate-nano-id)]
        {:structured-output {:query-id       query-id
                             :query          pmbql-query
                             :query-json     exported-repr
                             :result-columns (result-columns-for-query pmbql-query mp)
                             ;; For the `agent_used_tool` event only. The model reads `:output`, which does
                             ;; not hold it, and persistence does not store it.
                             :repairs        (repr.repair/repairs repaired)}
         :instructions      (instructions/query-created-instructions-for query-id false)})
      (catch clojure.lang.ExceptionInfo e
        ;; Permission failures are not LLM-input repair errors. Preserve the original 403 so
        ;; HTTP callers get the standard forbidden response instead of an agent-error payload.
        (if (= 403 (:status-code (ex-data e)))
          (throw e)
          (throw (as-agent-input-error e)))))))

;;; ---------------------------------------- Chart helpers ----------------------------------------

(defn- with-recovery-hint
  "Return `e` with the caller's recovery sentence appended to its message, or unchanged when
  `recovery-hint` is absent or has nothing to say about this error."
  [e recovery-hint]
  (if-let [hint (when recovery-hint (recovery-hint (ex-data e)))]
    (ex-info (str (ex-message e) "\n" hint) (ex-data e) e)
    e))

(defn- check-query-preprocessing!
  [query]
  (try
    (qp/preprocess query)
    (catch Throwable e
      (if-let [message (preprocessing-rejection e)]
        (throw (ex-info (str (appearance/application-name) " could not prepare this query to run: "
                             message)
                        {:agent-error? true
                         :error        :query-preprocessing-failed
                         :status-code  400}
                        e))
        (log/warn e "Could not preprocess the constructed Metabot query")))))

(defn execute-representations-query
  "Run `external-query` through the representations pipeline. See
  [[execute-representations-query*]] for the pipeline itself.

  `opts` may carry `:recovery-hint`, a function from an agent error's `ex-data` to a sentence
  string (or nil) telling the caller's agent how to recover; the sentence is appended to the
  agent error's message. Omitting it leaves agent errors with the pipeline's bare statement.

  `:preprocess-check?` checks the built query before returning it. Known query errors become
  agent errors; other preprocessing failures are logged and ignored.

  `:checked-card-id` names a Card whose run the caller has already checked for the current user, so the pipeline
  does not check it again."
  ([external-query]
   (execute-representations-query external-query nil))
  ([external-query {:keys [recovery-hint preprocess-check? checked-card-id]}]
   (try
     (u/prog1 (execute-representations-query* external-query checked-card-id)
       (when preprocess-check?
         (check-query-preprocessing! (get-in <> [:structured-output :query]))))
     (catch clojure.lang.ExceptionInfo e
       (throw (if (:agent-error? (ex-data e))
                (with-recovery-hint e recovery-hint)
                e))))))

(defn- query-json->llm-content
  "Render the portable repr-form `query-json` map as the JSON code block embedded inside
  `<query>` for the LLM. The wire format is `::lib.schema/external-query` JSON; we serialize
  with pretty-printing and a triple-backtick fence so the LLM sees the same syntactic frame it
  would in a tool description or assistant turn."
  [query-json]
  (when (map? query-json)
    (str "```json\n"
         (json/encode query-json {:pretty true})
         "\n```")))

(defn- structured->query-data
  "Convert tool structured output to a map suitable for [[llm-shape/query->xml]].

  `:query-content` is the **canonical portable representations JSON** for the final MBQL 5
  query we actually constructed: repaired and resolved to numeric IDs, normalized by lib,
  then exported back to portable FK paths/entity_ids. By feeding the LLM this final portable
  form (rather than legacy-MBQL JSON or a pre-resolve approximation) on the next turn it can
  reference exactly the field paths and aggregation UUIDs that will execute.

  See repr-plan.md step 18."
  [{:keys [query-id query query-json result-columns]}]
  {:query-type    "notebook"
   :query-id      query-id
   :database_id   (when (and (map? query) (:lib/type query))
                    (:database query))
   :query-content (query-json->llm-content query-json)
   :result        (when (seq result-columns)
                    {:result_columns result-columns})})

(defn- structured->chart-xml
  "Render the full chart XML for the construct_notebook_query tool result."
  [structured chart-id chart-type]
  (llm-shape/visualization->xml
   {:chart-id               chart-id
    :queries                [(structured->query-data structured)]
    :visualization_settings {:chart_type (if chart-type (name chart-type) "table")}}))

(defn- tool-output
  "The text the model sees: `result-xml` followed by `instruction-text`."
  [result-xml instruction-text]
  (str "<result>\n" result-xml "\n</result>\n"
       "<instructions>\n" instruction-text "\n</instructions>"))

;;; ---------------------------------------- Main tool ----------------------------------------

(def ^:private tool-description
  "What the model is told `construct_notebook_query` is."
  (str
   "Construct and visualize a notebook query from a metric, model, or table. "
   "Prefer it whenever a notebook query can answer the question; it takes an MBQL 5 query as a JSON object.\n"
   "\n"
   "`title` is shown above the chart. `description` says in one or two sentences what the chart shows "
   "(metric, grouping, notable filter); if the chart is saved, the saved question keeps it."))

(defn- chart-instructions
  "What to tell the model to do with the chart it just got."
  [chart-id query-id]
  (let [link (te/link "Chart" "metabase://chart/" chart-id)]
    (te/lines
     "Your query and chart have been created successfully."
     ""
     "Next steps to present the chart to the user:"
     (str "- Always provide a direct link using: `" link "` where Chart is a meaningful link text")
     "- If creating multiple charts, present all chart links"
     instructions/not-saved-instruction
     (when (shared/tool-offered? "run_query")
       (str "- To state any of its values, call `run_query` with `query_id` `" query-id
            "` first. Call it without telling the user you are doing so.")))))

(defn- hidden-chart-instructions
  "What to tell the model about a query it asked not to show the user. Its chart is still made, so the model can add
  it to a dashboard without another tool call."
  [chart-id query-id]
  (te/lines
   "Your query has been created."
   ""
   (instructions/query-hidden-instructions-for query-id (shared/tool-offered? "create_chart"))
   (when (shared/tool-offered? "write_dashboard")
     (instructions/add-to-dashboard-instruction chart-id))))

(defrecord ConstructNotebookQueryTool []
  tools/Tool
  (declaration [_]
    {:name        "construct_notebook_query"
     :description tool-description
     :scope       scope/agent-notebook-create
     :args        construct-notebook-query-args-schema})

  (handle [_ {:keys [query visualization show_chart title description]} _ctx]
    (let [chart-type (shared/visualization-chart-type visualization)
          ;; Declared pipeline errors and refusals are recoverable; anything else is `:internal`.
          structured (:structured-output (tools/with-pipeline-errors
                                           (execute-representations-query query {:preprocess-check? true})))
          ;; A query built only to be read needs run_query to read it, so without that the chart is the one way
          ;; the user sees anything and is always shown. Readability reads the app DB, so it is checked only when
          ;; it can change the delivery.
          show-chart? (not (and (false? show_chart) (tools.run-query/results-readable?)))
          ;; A hidden query gets a chart too, which the user isn't shown, so its `chart_id` can go on a dashboard.
          chart       (create-chart-tools/create-chart
                       {:query-id      (:query-id structured)
                        :chart-type    chart-type
                        :queries-state {(:query-id structured) (:query structured)}})]
      (if-not show-chart?
        {:output            (tool-output (llm-shape/query->xml (structured->query-data structured))
                                         (hidden-chart-instructions (:chart-id chart) (:query-id structured)))
         :structured-output (assoc structured
                                   :result-type :query
                                   :chart-id    (:chart-id chart)
                                   :chart-type  (:chart-type chart))}
        (let [instruction-text (chart-instructions (:chart-id chart) (:query-id structured))]
          {:output            (tool-output (structured->chart-xml structured (:chart-id chart) chart-type)
                                           instruction-text)
           :structured-output (assoc structured
                                     :result-type   :query
                                     :chart-id      (:chart-id chart)
                                     :chart-type    (:chart-type chart)
                                     :chart-link    (:chart-link chart)
                                     :chart-content (:chart-content chart))
           :data-parts        [(streaming/viz-part
                                {:entity-id   (:chart-id chart)
                                 :query-id    (:query-id structured)
                                 :query       (links/->frontend-query (:query structured))
                                 :display     chart-type
                                 :title       title
                                 :description description})]})))))

(def construct-notebook-query-tool
  "`construct_notebook_query`: run an agent-authored MBQL 5 query through the representations
  pipeline and attach a chart to the conversation."
  (->ConstructNotebookQueryTool))
