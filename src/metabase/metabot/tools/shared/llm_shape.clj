(ns metabase.metabot.tools.shared.llm-shape
  "Output-side XML formatters that turn Metabase entity data (tables, fields, metrics,
   queries, search results, ...) into the LLM-facing XML shape consumed by the metabot
   agent. Templated via `resources/metabot/prompts/llm_shape.selmer`.

   Naming note: this is the *output* (response-side) shape, not to be confused with the
   *input*-side portable representations format owned by `metabase.agent-lib.representations.*`.
   The two share no schema and no code path; they were briefly named symmetrically
   (`llm-shaperesentations` here, `representations` there) and the symmetry caused enough
   confusion to motivate this rename.

   Matches Python AI Service patterns exactly for consistency."
  (:require
   [clojure.string :as str]
   [metabase.agent-lib.representations.resolve :as repr.resolve]
   [metabase.appearance.core :as appearance]
   [metabase.audit-app.core :as audit]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.schema :as lib.schema]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.tmpl :as te]
   [metabase.metabot.tools.shared.content-store :as shared.content-store]
   [metabase.metabot.util :as metabot.u]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.quoting :as quoting]
   [ring.util.codec :as codec]
   [selmer.parser :as selmer]))

(set! *warn-on-reflection* true)

(def ^:private llm-template-name "llm_shape.selmer")

(defn- encode-uri-segment
  "URL-encode a single URI path segment. Coerces keywords/numbers to strings first.
   Per-segment encoding (vs encoding the whole URI) lets us preserve the literal `/`
   between segments while still protecting against `/` characters inside a segment
   value — e.g. a database schema name like `weird/name` that would otherwise
   collide with the path separator and corrupt downstream URI parsing."
  [s]
  (codec/url-encode (cond
                      (keyword? s) (name s)
                      :else        (str s))))

(defn metabase-uri
  "Build a metabase:// URI for an entity. Optional trailing path segments append to the URI.

   Each segment is URL-encoded so values containing `/`, `?`, `%`, etc. survive a
   round-trip through `parse-uri`.

   Examples:
     (metabase-uri :table 5)              => \"metabase://table/5\"
     (metabase-uri :table 5 \"fields\")    => \"metabase://table/5/fields\"
     (metabase-uri :collection 7 \"items\") => \"metabase://collection/7/items\"
     (metabase-uri :databases)            => \"metabase://databases\"
     (metabase-uri :database 1 \"schemas\" \"weird/name\" \"tables\")
                                          => \"metabase://database/1/schemas/weird%2Fname/tables\""
  ([type]
   (str "metabase://" (encode-uri-segment type)))
  ([type id & path-segments]
   (str "metabase://" (encode-uri-segment type) "/" (encode-uri-segment id)
        (when (seq path-segments)
          (str "/" (str/join "/" (map encode-uri-segment path-segments)))))))

(defn- repr-data->llm-block
  "Render portable repr-form data (a map or a vector of clauses) as a JSON code block. Used
  inside `<query>` for a whole query, and inside `<definition>` for a measure's aggregation
  array or a segment's filter array. The triple-backtick fence gives the LLM the same
  syntactic frame it would in a tool description or assistant turn. Accepts a pre-rendered
  string passthrough; returns `nil` when the input is empty so the selmer template can omit
  the block entirely."
  [data]
  (cond
    (and (string? data)
         (not (str/blank? data)))
    data

    (and (or (map? data) (vector? data))
         (seq data))
    (str "```json\n" (json/encode data {:pretty true}) "\n```")))

(defn- query-edn-fallback
  "Pretty-printed EDN of `query`, minus the `:lib/metadata` provider `normalize-query` attaches."
  [query]
  (u/pprint-to-str (cond-> query (map? query) (dissoc :lib/metadata))))

(defn- exported-or-edn
  "Export `normalized` through `mp`, falling back to EDN of `fallback-query` when the export fails
  for a reason other than a refusal.

  The refusal marker, not the status code, is what tells \"you may not read this\" from \"the export
  failed\". A by-id denial collapses into the same not-found a missing id produces, on purpose, so
  the agent cannot ask for hidden content and learn it exists, which means the 403 this used to
  catch never arrives on that path. Without the marker a refused card falls through and the raw
  query is printed."
  [mp normalized store fallback-query]
  (binding [shared.content-store/*last-lookup-refused?* (atom false)]
    (try
      (or (repr-data->llm-block (repr.resolve/export-query mp normalized store))
          (query-edn-fallback normalized))
      (catch Exception e
        (when-not (or (= 403 (:status-code (ex-data e)))
                      @shared.content-store/*last-lookup-refused?*)
          (log/debugf "Failed to export query for LLM, using EDN fallback: %s" (ex-message e))
          (query-edn-fallback fallback-query))))))

(defn export-gated-query-for-llm
  "Render a query [[shared.content-store/query-for-export]] cleared, from the `:query` and `:mp`
  it hands back. With `mp` the query is already normalized and exports through it, resolving its
  ids to names. Without one there is nothing to resolve, so it renders only by the paths that
  resolve nothing.

  `store` decides the Card / Measure / Segment lookups and every caller names one:
  [[shared.content-store/default-store]] for queries loaded from the app DB,
  [[shared.content-store/audited-store]] for client-supplied queries so a denied lookup keeps its
  audit trail. No defaulting arity, so the choice stays visible at the call site."
  [query mp store]
  (cond
    (string? query) query
    (string? (:query-content query)) (:query-content query)

    mp (exported-or-edn mp query store query)

    (string? (get-in query [:native :query])) (get-in query [:native :query])
    (map? query) (query-edn-fallback query)
    :else (some-> query str)))

(defn export-query-for-llm
  "Render a `query` (legacy or MBQL 5 map, or a pre-resolved string) for the LLM, normalizing it
  and building its metadata provider here. For callers with no permission check in front of them;
  one that has been through [[shared.content-store/query-for-export]] uses
  [[export-gated-query-for-llm]] with what that returned instead of normalizing a second time."
  [query store]
  (if (and (map? query) (:database query))
    (try
      (let [normalized (lib-be/normalize-query query)
            mp         (lib-be/application-database-metadata-provider (:database normalized))]
        ;; `query` rather than the normalized form, so a failure here renders what the caller
        ;; handed us
        (exported-or-edn mp normalized store query))
      (catch Exception e
        (log/debugf "Failed to normalize query for LLM, rendering it unresolved: %s" (ex-message e))
        (export-gated-query-for-llm query nil store)))
    (export-gated-query-for-llm query nil store)))

(defn transform-query->text
  "Render a transform source query for model context: native SQL verbatim, anything else
  through [[export-query-for-llm]]. Portable JSON gets boundary newlines so its Markdown
  fence remains valid when the result is interpolated inside an XML `<query>` element."
  [query]
  (or (when (map? query) (metabot.u/extract-sql-content query))
      (when-let [text (export-query-for-llm query shared.content-store/default-store)]
        (if (str/starts-with? text "```json\n")
          (format "\n%s\n" text)
          text))))

(defn escape-xml
  "Escape XML special characters in a string.
   Only needed for content that bypasses Selmer's auto-escaping (marked with |safe) or is interpolated
   into hand-built XML."
  [s]
  (when s
    (-> (str s)
        (str/replace "&" "&amp;")
        (str/replace "<" "&lt;")
        (str/replace ">" "&gt;")
        (str/replace "\"" "&quot;"))))

(defn escape-xml-content
  "Like [[escape-xml]] but leaves double-quotes intact. Safe for element/table-cell *content*
  (only `& < >` are structural there), so a value such as a JSON portable-FK array renders
  readably instead of with `&quot;` noise."
  [s]
  (when s
    (-> (str s)
        (str/replace "&" "&amp;")
        (str/replace "<" "&lt;")
        (str/replace ">" "&gt;"))))

(defn one-line-content
  "Render `s` as XML-safe text on one line, or return nil for nil.
  Line breaks and invisible characters become `\\uXXXX` escapes; anything else stays as written."
  [s]
  (some-> s escape-xml-content (quoting/escape-code-points quoting/invisible-code-point?)))

(defn quoted-description
  "Render a description as quoted, XML-safe text on one line, or return nil for a blank description."
  [description]
  (when-not (str/blank? description)
    (quoting/quoted (escape-xml-content description))))

(defn- escape-xml-attr-text
  "`s` as the value of an XML attribute on one line, for text whose backslashes are already escapes: each invisible
  or line-breaking character as `\\uXXXX`, and XML special characters escaped."
  [s]
  (-> s
      (quoting/escape-code-points quoting/invisible-code-point?)
      escape-xml))

(defn- escape-xml-attr-line
  "`s` as the value of an XML attribute on one line: each backslash doubled, each invisible or line-breaking
  character as `\\uXXXX`, and XML special characters escaped.
  Use it for text others can write, so it can't read as more lines, or as an escape it doesn't contain."
  [s]
  (when s
    (escape-xml-attr-text (str/replace (str s) "\\" "\\\\"))))

(mu/defn- escape-xml-line :- :string
  "Return `s` as XML-safe text on one line, without quotes around it.

    (escape-xml-line \"a<b\\nc\") ;=> \"a&lt;b c\""
  [s :- :string]
  ;; These values have no quotes, so the model reads them raw, and any other escape would need explaining to it.
  (str/replace (escape-xml-content s) #"\R" " "))

(defn- markdown-cell
  "Render `v` as the text of one markdown table cell in `|safe` template output.
  Pipes are escaped and each line break becomes a space, so the value stays in its column."
  [v]
  (str/replace (escape-xml-line (str v)) "|" "\\|"))

(defn- json-cell-safe
  "Keep a JSON string valid inside a markdown table cell. Markdown `\\|` escaping is not
  valid JSON, so encode pipe characters as JSON unicode escapes instead."
  [s]
  (when s
    (str/replace s "|" "\\u007c")))

(defn truncate
  "Cap `s` at `max-len` characters without splitting a surrogate pair, appending an ellipsis when truncated.
  Useful to ensure long free text values (e.g. table descriptions) don't bloat the LLM context.
  Returns nil for nil input."
  [s max-len]
  (when s
    (let [s (str s)]
      (if (> (count s) max-len)
        (str (subs s 0 (cond-> max-len
                         (Character/isHighSurrogate (.charAt s (int (dec max-len)))) dec))
             "...")
        s))))

(defn- database-type-or-unknown
  "Return database type or 'unknown' if nil."
  [database-type]
  (or database-type "unknown"))

(defn- database-engine-or-unknown
  "Return database engine or 'unknown' if nil."
  [database-engine]
  (or database-engine "unknown"))

(defn- type-flags
  "Build template flags for a single representation type."
  [type]
  {:is_measure (= type :measure)
   :is_segment (= type :segment)
   :is_field (= type :field)
   :is_collection (= type :collection)
   :is_related_table (= type :related_table)
   :is_related_tables (= type :related_tables)
   :is_metric (= type :metric)
   :is_table (= type :table)
   :is_model (= type :model)
   :is_query_results (= type :query_results)
   :is_query (= type :query)
   :is_visualization (= type :visualization)
   :is_chart (= type :chart)
   :is_question (= type :question)
   :is_text_card (= type :text_card)
   :is_viz_card (= type :viz_card)
   :is_dashboard (= type :dashboard)
   :is_database_schema (= type :database_schema)
   :is_database (= type :database)
   :is_user (= type :user)
   :is_search_result (= type :search_result)
   :is_search_results (= type :search_results)
   :is_field_values_metadata (= type :field_values_metadata)
   :is_field_metadata (= type :field_metadata)
   :is_get_metadata_result (= type :get_metadata_result)
   :is_transform (= type :transform)})

(defn- render-llm-template
  "Render a Selmer template with the supplied context."
  [type context]
  (let [template (prompts/get-cached-llm-shape-template)
        payload (merge {:application_name (appearance/application-name)} (type-flags type) context)]
    (if template
      (try
        (-> (selmer/render template payload)
            str/trim)
        (catch Exception e
          (log/error "Error rendering LLM representations template" {:type type :error (ex-message e)})
          (pr-str payload)))
      (do
        (log/warn "LLM representations template missing" {:template llm-template-name})
        (pr-str payload)))))

(defn format-fields-table
  "Format fields as markdown table for LLM.
   Based on Python render_table output, with cells escaped by [[markdown-cell]].
   Note: This output is used with |safe in templates, so we must escape manually."
  [fields & [{:keys [columns] :or {columns {:name          "Field Name"
                                            :field_id      "Field ID"
                                            :type          "Type"
                                            :database_type "Database Type"
                                            :description   "Description"}}}]]
  (te/markdown-table
   fields columns
   {:value-fn (fn [k v]
                (markdown-cell (if (and (#{:type :base-type} k) (keyword? v))
                                 (clojure.core/name v)
                                 v)))}))

(defn- fully-qualified-name
  "Get fully qualified name for a table."
  [database_schema name]
  (if database_schema
    (str database_schema "." name)
    name))

(mu/defn- fk-target-fqn :- [:maybe :string]
  "Return the `schema.table.field` that a foreign key with the portable path `fk-target` leads to, or nil."
  [fk-target :- [:maybe [:sequential [:maybe :string]]]]
  (when (and (vector? fk-target) (>= (count fk-target) 4))
    (let [[_db schema table & field-path] fk-target]
      (str (fully-qualified-name schema table) "." (str/join "." field-path)))))

(defn field->xml
  "Format a field/column as XML element.
   Matches Python Column.llm_representation exactly, plus — when the column is a foreign key
   — a `fk_target_fully_qualified_name` attribute like `schema.table.field_name`. Without this
   attribute the LLM sees a bare `customer_id` column with no hint that it joins anywhere,
   and tries to read related fields (e.g. `email`) off the current table, which fails
   with `:unknown-field`."
  [{:keys [field_id name display_name type database_type description fk_target_portable_fk]}]
  (render-llm-template
   :field
   {:field_id            field_id
    ;; The bare physical column name — emitted unquoted so the LLM copies it verbatim into a
    ;; portable field reference (`[db schema table COL]`). Wrapping it in quotes here caused the
    ;; model to paste `"COL"` into MBQL field refs, which the resolver rejects. Uses |safe in the
    ;; template, so escape for XML safety here.
    :field_name          (escape-xml name)
    :field_display_name  (or display_name name)
    :field_base_type     (when type (clojure.core/name type))
    :field_database_type (database-type-or-unknown database_type)
    :field_description   (quoted-description description)
    :field_fk_target_fqn (fk-target-fqn fk_target_portable_fk)}))

(defn collection->xml
  "Format collection for LLM consumption.
   Matches Python Collection.llm_representation exactly, except we additionally say when the collection is in the
   trash."
  [{:keys [id name description authority_level path archived]}]
  (render-llm-template
   :collection
   {:collection_id              (some-> id str)
    :collection_name            (or name "Our analytics")
    :collection_path            path
    :collection_description     (quoted-description description)
    ;; A Collection read from the app DB has its authority level as a keyword.
    :collection_authority_level (some-> authority_level u/qualified-name)
    :collection_archived        (boolean archived)}))

(defn- drill-in-location-context
  "The `<pfx>_database_name` / `<pfx>_base_table_fqn` keys a standalone measure/segment drill-in carries so
  the LLM knows the table to query it against. Omitted when absent, so a nested (definition-only)
  measure/segment doesn't emit blank location fields."
  [pfx {:keys [database_name base_table_portable_fk]}]
  (cond-> {}
    database_name (assoc (keyword (str pfx "_database_name")) database_name)
    (vector? base_table_portable_fk)
    (assoc (keyword (str pfx "_base_table_fqn"))
           (let [[_db schema table] base_table_portable_fk] (fully-qualified-name schema table)))))

(defn measure->xml
  "Format a measure for LLM consumption.
   Nested table/model measures carry only definition fields; a standalone drill-in
   (read_resource) also carries `:database_name` / `:base_table_portable_fk` so the LLM knows the
   table to query the measure against."
  [{:keys [id name display-name description definition definition-description
           portable-entity-id portable_entity_id] :as m}]
  (render-llm-template
   :measure
   (merge {:measure_id                 (str id)
           :measure_name               (or name "")
           :measure_display_name       (or display-name name "")
           :measure_description        (quoted-description description)
           :measure_portable_entity_id (or portable-entity-id portable_entity_id)
           :measure_definition         (repr-data->llm-block definition)
           :measure_definition_description definition-description}
          (drill-in-location-context "measure" m))))

(defn segment->xml
  "Format a segment for LLM consumption.
   Nested table/model segments carry only definition fields; a standalone drill-in
   (read_resource) also carries `:database_name` / `:base_table_portable_fk` so the LLM knows the
   table to query the segment against."
  [{:keys [id name display-name description definition definition-description
           portable-entity-id portable_entity_id] :as m}]
  (render-llm-template
   :segment
   (merge {:segment_id                 (str id)
           :segment_name               (or name "")
           :segment_display_name       (or display-name name "")
           :segment_description        (quoted-description description)
           :segment_portable_entity_id (or portable-entity-id portable_entity_id)
           :segment_definition         (repr-data->llm-block definition)
           :segment_definition_description definition-description}
          (drill-in-location-context "segment" m))))

(def ^:private max-related-table-description-length
  "Cap on a related table's description."
  512)

(mu/defn- same-spelling? :- :boolean
  "Return whether two names differ only in case, spaces and punctuation, like `USER_ID` and \"User ID\".

  A symbol, `%` or `#` makes a difference: `price` and \"Price ($)\" are not the same spelling."
  [name-1 :- [:maybe :string]
   name-2 :- [:maybe :string]]
  ;; The marks (\p{M}) stay, because two names can differ only in a vowel sign, like "की" and "कि".
  ;; Unicode has % and # as punctuation, not as symbols (\p{S}), so the pattern names them.
  (let [without-punctuation #(str/replace (u/lower-case-en (or % "")) #"[^\p{L}\p{M}\p{N}\p{S}%#]" "")]
    (= (without-punctuation name-1) (without-punctuation name-2))))

(mu/defn- type-hides-database-type? :- :boolean
  "Return whether `field-type`, the short type of a field, hides what SQL on the field needs to know.

    (type-hides-database-type? :string \"type/UUID\")       ;=> true
    (type-hides-database-type? :datetime \"type/DateTime\") ;=> false

  This is so for a string that is not plain text, like a UUID or an enum, and for a datetime with a time zone."
  [field-type :- [:maybe :keyword]
   base-type  :- [:maybe [:or :string :keyword]]]
  (let [base-type (keyword base-type)]
    (case field-type
      :string   (not (contains? #{nil :type/Text} base-type))
      :datetime (isa? base-type :type/DateTimeWithTZ)
      false)))

(mu/defn- name-on-line :- :string
  "Return a name as XML-safe text on one line.

  A name with a line break becomes a JSON string, like `\"Net\\nAmount\"`, so the model can copy the real name.
  Any other name has no quotes."
  [s :- :string]
  ;; The model has copied quotes into field references before, so only a name that needs an escape gets them.
  (let [escaped (escape-xml-content s)]
    (if (re-find #"\R" escaped)
      (quoting/quoted escaped)
      escaped)))

(mu/defn- linked-field->line :- :string
  "Format a field of a linked table as one line.

    52 STATE string: \"The state of the account's address\"
    37 USER_ID number -> PUBLIC.PEOPLE.ID
    61 created_at datetime database_type=\"timestamptz\"

  The line has the display name only when it is more than another spelling of the name, and the database type only
  when the type is unknown or hides it (see [[type-hides-database-type?]]), or when Metabase converts the column to
  another type.

  [[name-on-line]] writes the name and the foreign key target."
  [{:keys [field_id name display_name type base_type database_type coercion_strategy description
           fk_target_portable_fk]} :- :map]
  (let [fk-target   (fk-target-fqn fk_target_portable_fk)
        description (quoted-description description)]
    (str (escape-xml-line (str field_id))
         " " (name-on-line (str name))
         " " (if type (clojure.core/name type) "unknown")
         (when fk-target
           (str " -> " (name-on-line fk-target)))
         (when-not (or (str/blank? display_name) (same-spelling? name display_name))
           (str " display_name=\"" (escape-xml-attr-line display_name) "\""))
         (when (and database_type (or (nil? type) coercion_strategy (type-hides-database-type? type base_type)))
           (str " database_type=\"" (escape-xml-attr-line database_type) "\""))
         (when description
           (str ": " description)))))

(mu/defn- field-list :- [:maybe [:tuple :any [:sequential :map]]]
  "Return what identifies the list of fields of a table: its ID and the fields. Nil when it has no fields."
  [{:keys [id fields]} :- :map]
  (when (seq fields)
    [id fields]))

(mu/defn- field-list-places :- :map
  "Map each [[field-list]] in `entities` to the `[entity-index entry-index]` where its fields are written.

  This is the table's own list when a table of `entities` has it, at entry index -1, because a table's own fields come
  before its linked tables. Otherwise it is the first linked entry with the list."
  [entities :- [:sequential [:maybe :map]]]
  (let [own-lists    (for [[i entity] (map-indexed vector entities)
                           ;; a model's ID is a card ID, which can be the same number as a table ID
                           :when      (= :table (:type entity))]
                       [(field-list entity) [i -1]])
        linked-lists (for [[i entity] (map-indexed vector entities)
                           [j linked] (map-indexed vector (:related_tables entity))]
                       [(field-list linked) [i j]])]
    ;; the last pair of a key wins: an own list, else the first linked entry
    (dissoc (into {} (concat (reverse linked-lists) own-lists)) nil)))

(mu/defn- with-fields-at :- :map
  "Return the linked entry at `place`, whose fields are written at `list-place`.

  When the places differ, `:fields_listed` replaces the fields."
  [linked     :- :map
   place      :- [:tuple :int :int]
   list-place :- [:tuple :int :int]]
  (if (= list-place place)
    linked
    (-> (dissoc linked :fields)
        (assoc :fields_listed (if (neg? (compare list-place place)) :above :below)))))

(mu/defn list-linked-fields-once :- [:sequential [:maybe :map]]
  "Return `entities`, the items of one text in order, with the fields of each linked table in one place only.

  Every other entry in `:related_tables` with an equal list has `:fields_listed` instead of `:fields`:

    {:id 9, :related_by {:name \"to_account_id\"}, :fields [...]}
    ;=> {:id 9, :related_by {:name \"to_account_id\"}, :fields_listed :above}

  `:below` means that the list comes later in the text. The own fields of an entity never change."
  [entities :- [:sequential [:maybe :map]]]
  (let [places (field-list-places entities)]
    (vec (for [[i entity] (map-indexed vector entities)]
           (cond-> entity
             (seq (:related_tables entity))
             (assoc :related_tables (vec (for [[j linked] (map-indexed vector (:related_tables entity))
                                               :let [place [i j]]]
                                           (with-fields-at linked place (get places (field-list linked) place))))))))))

(defn- related-table->xml
  "Format a related table for LLM consumption.
  Used for both :related_tables and :related_tables_without_columns."
  [{:keys [id name related_by database_name database_schema description fields fields_listed]}]
  (render-llm-template
   :related_table
   {:related_table_id              (when (some? id) (str id))
    :related_table_name            name
    :related_table_related_by_name (:name related_by)
    :related_table_related_by_id   (str (:id related_by))
    :related_table_database_name   database_name
    :related_table_fqn             (fully-qualified-name database_schema name)
    :related_table_description     (quoted-description (truncate description max-related-table-description-length))
    :related_table_field_lines     (when (seq fields) (str/join "\n" (map linked-field->line fields)))
    :related_table_fields_listed   (some-> fields_listed clojure.core/name)}))

(defn- related-tables->xml
  "Render the related-tables block for a table/model.

  `related-tables` carry their fields; `without-fields` do not.  They are rendered as the same `<related-table>`
  element, but grouped under a note that their columns were omitted, so the LLM can fetch them individually if
  needed. `total` is the full related-tables count before any cap.  When it exceeds the surfaced set we tell the LLM
  the list is truncated.

  Returns nil when there is nothing to render."
  [related-tables without-fields total]
  (let [with-fields-xml    (when (seq related-tables)
                             (str/join "" (map related-table->xml related-tables)))
        without-fields-xml (when (seq without-fields)
                             (str/join "" (map related-table->xml without-fields)))
        surfaced           (+ (count related-tables) (count without-fields))
        truncated?         (boolean (and total (> total surfaced)))]
    (when (or with-fields-xml without-fields-xml)
      (render-llm-template
       :related_tables
       {:related_tables_have_field_lines   (boolean (some (comp seq :fields) related-tables))
        :related_tables_with_fields_xml    with-fields-xml
        :related_tables_without_fields_xml without-fields-xml
        :related_tables_surfaced           surfaced
        :related_tables_truncated          truncated?
        :related_tables_total              total}))))

(defn- dimension-source-table
  "Return the human-readable `schema.table` label of a queryable dimension.

    (dimension-source-table {:portable_fk [db \"PUBLIC\" \"CATEGORIES\" \"NAME\"] :table_reference \"Category\"})
    ;=> \"PUBLIC.CATEGORIES (via Category)\"

  The table comes from the portable FK or the `:source_table` of the dimension. A dimension that is reached through
  an FK from the base table also gets its join label."
  [{:keys [portable_fk source_table table_reference]}]
  (let [path (or portable_fk source_table)]
    (when (and (vector? path) (>= (count path) 3))
      (let [[_db schema table] path
            fqn (fully-qualified-name schema table)]
        (if (not-empty table_reference)
          (str fqn " (via " table_reference ")")
          fqn)))))

(defn- dimension-cell
  "Render the value under `k` for a cell of a metric dimensions table."
  [k v]
  (cond
    (nil? v)         ""
    (keyword? v)     (markdown-cell (clojure.core/name v))
    ;; `reference` is a JSON array the LLM copies verbatim. Keep the cell valid
    ;; JSON by encoding pipes as `\u007c` instead of markdown `\|`.
    (= k :reference) (json-cell-safe (escape-xml-content v))
    :else            (markdown-cell v)))

(defn format-metric-dimensions-table
  "Render a metric's dimensions with their source tables and field references.

  A portable FK works on table and card stages and distinguishes columns with the same name on different tables.
  Computed card columns and renamed field copies have no portable FK and use their output machine name. A column
  that a card reaches through more than one FK column carries its own `:reference` field clause. Real database
  fields without a portable FK get no reference; their bare names could resolve to the wrong column."
  [dims]
  (te/markdown-table
   (map (fn [d]
          (assoc d
                 :source    (dimension-source-table d)
                 :reference (cond
                              (:reference d)             (json/encode (:reference d))
                              (vector? (:portable_fk d)) (json/encode (:portable_fk d))
                              ;; A string `:field_id` from `->result-column` is an output name: a computed column
                              ;; or a renamed field copy.
                              (string? (:field_id d))    (json/encode (:field_id d)))))
        dims)
   {:name "Field Name" :field_id "Field ID" :type "Type" :source "Source table"
    :reference "Reference (copy as is if it starts with [\"field\"; else put it in a field clause)"}
   {:value-fn dimension-cell}))

(defn- format-join-required-dimensions-table
  "Like [[format-metric-dimensions-table]] but the Reference is the FULL alias-qualified field clause
  (`[\"field\" {\"join-alias\" …} [db schema table field]]`) carried on each dim's `:reference`. For
  a join-required dim the bare portable FK does NOT resolve (no FK path); only the alias-qualified
  clause does, so that is the form the LLM must paste."
  [dims]
  (te/markdown-table
   (map (fn [d] (assoc d :reference (some-> (:reference d) json/encode))) dims)
   {:name "Field Name" :field_id "Field ID" :type "Type"
    :reference "Reference (copy as is if it starts with [\"field\"; else put it in a field clause)"}
   {:value-fn dimension-cell}))

(defn- format-metric-join-required-dimensions
  "Render the metric's FK-less join dimensions — the columns the metric reaches through an explicit
  join that its `queryable-dimensions` cannot advertise (no foreign key). For each such join we tell
  the LLM to paste the exact join clause into `joins:` and reference each field by its alias-qualified
  Reference. Without this the LLM guesses at the column and dead-ends on a `no foreign key` error
  (BOT-1612)."
  [join-required-dimensions]
  (str/join
   "\n"
   (for [{:keys [target_table join dimensions]} join-required-dimensions]
     (str "To group or filter this metric by **" target_table
          "** columns, add this join to your query's `joins:` (the metric reaches these columns "
          "through a join with **no foreign key**, so the join must be present), then reference a "
          "field using its alias-qualified Reference from the table below:\n\n"
          "```json\n" (json/encode join {:pretty true}) "\n```\n\n"
          (format-join-required-dimensions-table dimensions)))))

(def ^:private max-metric-definition-filters-length
  "Cap on the filters of a metric's definition, as written in the prompt."
  1000)

(defn- metric-definition-filters-text
  "The filters of a metric's definition joined into one line, cut to [[max-metric-definition-filters-length]]
  characters and quoted by [[quoted-description]], or nil when there are none. A filter names columns and values that
  users write, so it is quoted like a description."
  [definition-filters]
  (some-> (not-empty definition-filters)
          (->> (str/join "; "))
          (truncate max-metric-definition-filters-length)
          quoted-description))

(defn metric->xml
  "Format a metric as XML for the LLM.

  Include its database name, portable entity ID, the source required to use it in `construct_notebook_query`, and the
  filters in its definition. The source is identified by `base_table_fully_qualified_name` or
  `source_card_portable_entity_id`. When no source is usable, include `source_unavailable` instead."
  [{:keys [id name description verified queryable-dimensions join-required-dimensions collection
           default_time_dimension_field_name database_name base_table_portable_fk
           portable_entity_id source_card_name source_card_portable_entity_id source_unavailable]
    definition-filters :definition_filters}]
  (render-llm-template
   :metric
   {:metric_id                     (str id)
    :metric_name                   name
    :metric_verified               (boolean verified)
    :metric_description            (quoted-description description)
    :metric_database_name          database_name
    :metric_base_table_fqn         (when (and (vector? base_table_portable_fk)
                                              (= 3 (count base_table_portable_fk)))
                                     (let [[_db schema table] base_table_portable_fk]
                                       (fully-qualified-name schema table)))
    :metric_source_unavailable     (boolean source_unavailable)
    :metric_source_card_entity_id  source_card_portable_entity_id
    :metric_source_card_name       source_card_name
    :metric_portable_entity_id     portable_entity_id
    :metric_collection_xml         (when collection (collection->xml collection))
    :metric_default_time_dimension default_time_dimension_field_name
    :metric_dimensions_table       (when (seq queryable-dimensions)
                                     (format-metric-dimensions-table queryable-dimensions))
    :metric_join_required_xml      (when (seq join-required-dimensions)
                                     (format-metric-join-required-dimensions join-required-dimensions))
    :metric_definition_filters     (metric-definition-filters-text definition-filters)}))

(defn table->xml
  "Format table for LLM consumption.
   Matches Python Table.get_llm_representation exactly, except we additionally surface
   `database_name` as a tag attribute so the LLM has the human-readable DB name available
   without a separate `read_resource` call — it's the first slot of every portable FK in
   the representations-format `construct_notebook_query` tool. A table in the audit database
   also carries `sql_unavailable`, because Metabase runs no SQL there."
  [{:keys [id name database_id database_name database_engine database_schema
           description fields related_tables_total
           related_tables_without_fields measures segments]
    :as   table}]
  (let [fqn                        (fully-qualified-name database_schema name)
        [{:keys [related_tables]}] (list-linked-fields-once [table])]
    (render-llm-template
     :table
     {:table_id                 (str id)
      :table_name               name
      :table_database_id        (str database_id)
      :table_database_name      database_name
      :table_database_engine    (database-engine-or-unknown database_engine)
      :table_sql_unavailable    (= audit/audit-db-id database_id)
      :table_fqn                fqn
      :table_description        (quoted-description description)
      :table_fields_xml         (when (seq fields)
                                  (str/join "\n" (map field->xml fields)))
      :table_related_tables_xml (related-tables->xml related_tables
                                                     related_tables_without_fields
                                                     related_tables_total)
      :table_measures_xml       (when (seq measures)
                                  (str/join "\n" (map measure->xml measures)))
      :table_segments_xml       (when (seq segments)
                                  (str/join "\n" (map segment->xml segments)))})))

(defn- model-fully-qualified-name
  "Get fully qualified name for a model (uses slug format)."
  [id name]
  ;; Python uses: f"{{#{self.id}}}-{slug}"
  ;; We'll use a simplified version
  (let [slug (-> (or name "")
                 u/lower-case-en
                 (str/replace #"[^a-z0-9]+" "-")
                 (str/replace #"^-|-$" ""))]
    (str "{#" id "}-" slug)))

(defn model->xml
  "Format model for LLM consumption.
   Matches Python Model.get_llm_representation exactly, except we additionally surface
   `database_name` and `sql_unavailable` as tag attributes (see [[table->xml]] for the rationale).

   When the caller supplies `:query_json` (the model's `dataset_query` exported through the
   representations resolver as a portable repr-form map), it is rendered inside the
   `<metabase-model>` element as a JSON `<query>` block — same canonical portable MBQL 5
   representations form used elsewhere. Note: Python uses <metabase-model> tag but closes
   with </model>."
  [{:keys [id name description verified fields database_id database_name database_engine
           related_tables_total related_tables_without_fields
           measures segments portable_entity_id query_json]
    :as   model}]
  (let [fqn                        (model-fully-qualified-name id name)
        [{:keys [related_tables]}] (list-linked-fields-once [model])]
    (render-llm-template
     :model
     {:model_id                 (str id)
      :model_name               name
      :model_verified           (boolean verified)
      :model_database_id        (str database_id)
      :model_database_name      database_name
      :model_database_engine    (database-engine-or-unknown database_engine)
      :model_sql_unavailable    (= audit/audit-db-id database_id)
      :model_fqn                fqn
      :model_description        (quoted-description description)
      :model_portable_entity_id portable_entity_id
      :model_query_json         (repr-data->llm-block query_json)
      :model_fields_xml         (when (seq fields)
                                  (str/join "\n" (map field->xml fields)))
      :model_related_tables_xml (related-tables->xml related_tables
                                                     related_tables_without_fields
                                                     related_tables_total)
      :model_measures_xml       (when (seq measures)
                                  (str/join "\n" (map measure->xml measures)))
      :model_segments_xml       (when (seq segments)
                                  (str/join "\n" (map segment->xml segments)))})))

(defn- format-markdown-row
  "Format a sequence of values as a markdown table row."
  [values]
  (str "| " (str/join " | " values) " |"))

(defn- format-rows-table
  "Format query result rows as a markdown table.
   Note: Uses |safe in template, so values must be escaped."
  [columns rows]
  (let [header    (format-markdown-row (map (comp markdown-cell :name) columns))
        data-rows (map (fn [row]
                         (format-markdown-row (map markdown-cell row)))
                       rows)]
    (str header "\n" (str/join "\n" data-rows) "\n")))

(defn query-result->xml
  "Format query result for LLM consumption.
   Based on Python QueryResult.llm_representation, with table cells escaped."
  [{:keys [result_columns rows]}]
  (render-llm-template
   :query_results
   {:result_columns_table (when (seq result_columns)
                            (format-fields-table result_columns
                                                 {:columns {:name         "Field Name"
                                                            :display_name "Display Name"
                                                            :type         "Type"
                                                            :description  "Description"}}))
    :result_rows_table    (when (and (seq rows) (seq result_columns))
                            (format-rows-table result_columns rows))}))

(defn query->xml
  "Format query for LLM consumption.
   Matches Python Query.llm_representation exactly.

   Accepts either canonical keys (`:query-type`, `:database_id`) or the keys
   produced by the SQL / notebook tool results (`:result-type`, `:database`).
   A native-only `:query`, as the SQL tools return, is surfaced as query-type \"sql\",
   and so is a legacy query whose `:type` is the keyword `:native`."
  [{:keys [query-type result-type query-id database database_id query query-content result]}]
  (let [qtype (or query-type
                  (when (or (= :native (:type query))
                            (lib.schema/native-only-query? query))
                    "sql")
                  (when result-type (name result-type))
                  "unknown")]
    (render-llm-template
     :query
     {:query_type         (if (keyword? qtype) (clojure.core/name qtype) qtype)
      :query_id           query-id
      :query_database_id  (str (or database_id database))
      :query_content      query-content
      :query_results_xml  (when result (query-result->xml result))})))

(defn visualization->xml
  "Format visualization/chart for LLM consumption.
   Matches Python Visualization.get_llm_representation exactly."
  [{:keys [chart-id queries visualization_settings]}]
  (render-llm-template
   :visualization
   {:visualization_chart_id chart-id
    :visualization_queries_xml (when (seq queries)
                                 (str/join "" (map query->xml queries)))
    :visualization_settings_text (when visualization_settings
                                   (pr-str visualization_settings))}))

(defn chart->xml
  "Format chart for LLM consumption - simplified version.
   For full chart representation, use visualization->xml."
  [{:keys [chart-id query-id chart-type]}]
  (render-llm-template
   :chart
   {:chart_id chart-id
    :chart_query_id query-id
    :chart_type (if chart-type (clojure.core/name chart-type) "table")}))

(defn question->xml
  "Format question for LLM consumption.

  When the caller supplies `:query_json` (the saved card's `dataset_query` exported through
  the representations resolver as a portable repr-form map), it is rendered inside the
  `<metabase_question>` element as a JSON `<query>` block. The format is the same canonical
  portable MBQL 5 representations the LLM writes into `construct_notebook_query` and gets
  back in that tool's result — so existing cards and freshly-built queries share one form."
  [{:keys [id name description verified collection visualization display fields portable_entity_id query_json]}]
  (render-llm-template
   :question
   {:question_id (str id)
    :question_verified (boolean verified)
    :question_name name
    :question_description (quoted-description description)
    :question_display_type (some-> display clojure.core/name)
    :question_portable_entity_id portable_entity_id
    :question_collection_xml (when collection (collection->xml collection))
    :question_visualization_xml (when visualization (visualization->xml visualization))
    :question_query_json (repr-data->llm-block query_json)
    :question_fields_xml (when (seq fields)
                           (str/join "\n" (map field->xml fields)))}))

(defn- text-card->xml
  "Format a text card for LLM consumption."
  [{:keys [id order width height text]}]
  (render-llm-template
   :text_card
   {:text_card_id (str id)
    :text_card_order (str order)
    :text_card_width (str width)
    :text_card_height (str height)
    :text_card_text text}))

(defn- viz-card->xml
  "Format a viz card for LLM consumption."
  [{:keys [id order width height title description chart]}]
  (render-llm-template
   :viz_card
   {:viz_card_id (str id)
    :viz_card_order (str order)
    :viz_card_width (str width)
    :viz_card_height (str height)
    :viz_card_title title
    :viz_card_description (quoted-description description)
    :viz_card_chart_xml (when chart (visualization->xml chart))}))

(defn- dashcard->xml
  "Format a dashboard card for LLM consumption."
  [card]
  (case (:type card)
    "text" (text-card->xml card)
    :text (text-card->xml card)
    "chart" (viz-card->xml card)
    :chart (viz-card->xml card)
    ;; Default to viz card
    (viz-card->xml card)))

(def max-dashboard-filters
  "Cap on the filters listed for a dashboard."
  50)

(def ^:private max-dashboard-filter-name-length
  "Cap on a dashboard filter's name."
  100)

(def ^:private max-dashboard-filter-values
  "Cap on the values listed for a dashboard filter's default or current value."
  10)

(def ^:private max-dashboard-filter-value-length
  "Cap on a dashboard filter's default or current value, as written in the prompt."
  500)

(defn dashboard-filter-name
  "A dashboard filter's `name` as an XML attribute value on one line, cut to [[max-dashboard-filter-name-length]]
  characters and escaped as [[escape-xml-attr-line]] escapes it."
  [name]
  (escape-xml-attr-line (truncate name max-dashboard-filter-name-length)))

(defn- truncate-json
  "`json` as [[truncate]] cuts it, without the half of an escape that the cut left before the ellipsis."
  [json max-len]
  ;; A backslash that starts an escape, alone or with part of a `\uXXXX`, before the ellipsis. JSON that wasn't cut
  ;; never ends in one.
  (str/replace (truncate json max-len) #"(?<!\\)((?:\\\\)*)\\(?:u[0-9a-fA-F]{0,3})?\.\.\.$" "$1..."))

(defn dashboard-filter-value
  "The text of a dashboard filter's default or current `value` as an XML attribute value on one line, with at most
  [[max-dashboard-filter-values]] of its values and [[max-dashboard-filter-value-length]] characters, and a note of
  how many values were left out.
  A string is escaped as [[escape-xml-attr-line]] escapes it, and anything else is written as JSON."
  [value]
  (let [shown (cond-> value (sequential? value) (->> (take max-dashboard-filter-values) vec))
        more  (when (sequential? value) (- (count value) (count shown)))]
    (str (if (string? shown)
           (escape-xml-attr-line (truncate shown max-dashboard-filter-value-length))
           ;; JSON already escapes backslashes and line breaks, and a `\uXXXX` escape keeps it valid JSON
           (escape-xml-attr-text (truncate-json (json/encode shown) max-dashboard-filter-value-length)))
         (when (pos-int? more) (str " (+" more " more)")))))

(defn dashboard-filter-cleared?
  "Whether the dashboard filter value `value` applies no filter, as the QP reads it.
  That is nil, or a list of nothing but nils, the empty list included."
  [value]
  (or (nil? value) (and (sequential? value) (every? nil? value))))

(defn dashboard-filter->xml
  "The `<filter>` element for the dashboard filter `parameter`.
  It shows the filter's default and the dashcards it filters (`:connected_dashcards`), when it has them.
  A filter on the dashboard the user is viewing can also carry `:current_value`, the value on the user's screen.
  A filter without that key says nothing about its value on screen."
  [{:keys [id name type default connected_dashcards] :as parameter}]
  ;; A dashboard's editors write its filters, and a link can set the value on the user's screen
  (str "<filter id=\"" (escape-xml-attr-line id)
       "\" name=\"" (dashboard-filter-name name)
       "\" type=\"" (escape-xml-attr-line (u/qualified-name type)) "\""
       (when (some? default)
         (str " default=\"" (dashboard-filter-value default) "\""))
       (when-let [[_ value] (find parameter :current_value)]
         (if (dashboard-filter-cleared? value)
           " cleared=\"true\""
           (str " current_value=\"" (dashboard-filter-value value) "\"")))
       (when (seq connected_dashcards)
         (str " connected_dashcards=\"" (str/join ", " connected_dashcards) "\""))
       "/>"))

(defn- dashboard-filters->xml
  "The `<filters>` block for a dashboard's `parameters`, or nil when it has none.
  Lists at most [[max-dashboard-filters]] of them and says how many were left out."
  [parameters]
  (when (seq parameters)
    (let [total (count parameters)]
      (str "  <filters>\n"
           (str/join (for [param (take max-dashboard-filters parameters)]
                       (str "    " (dashboard-filter->xml param) "\n")))
           (when (> total max-dashboard-filters)
             (str "    <truncation-note>Showing " max-dashboard-filters " of " total " filters; the other "
                  (- total max-dashboard-filters) " are not listed.</truncation-note>\n"))
           "  </filters>\n"))))

(defn- dashboard-history->xml
  "The lines saying who created the dashboard and who last edited it, and when, or nil when neither is known."
  [{:keys [created_by created_at last_edited_by last_edited_at]}]
  (not-empty
   (str (when created_by
          (str "  <created by=\"" (escape-xml created_by) "\" at=\"" created_at "\"/>\n"))
        (when last_edited_by
          (str "  <last_edited by=\"" (escape-xml last_edited_by) "\" at=\"" last_edited_at "\"/>\n")))))

(defn dashboard->xml
  "Format dashboard for LLM consumption.
   Matches Python Dashboard.llm_representation exactly, except we additionally surface who created and last edited
   the dashboard, whether it is in the trash, its filters, and the tab the user has open."
  [{:keys [id name description verified archived collection parameters dashcards open_tab] :as dashboard}]
  ;; Group cards by tab and sort
  ;; TODO (Chris 2026-07-09) -- tabs sort by raw id here but by position in
  ;; resources/fetch-dashboard-items; align on position
  (let [tabs (group-by :dashboard_tab_id dashcards)
        sorted-tabs (sort-by first tabs)
        tabs-xml (when (seq dashcards)
                   (str "  <tabs>\n"
                        (str/join ""
                                  (map (fn [[tab-id cards]]
                                         (let [sorted-cards (sort-by (juxt :row :col) cards)]
                                           (str "    <tab id=\"" tab-id "\">\n"
                                                "      <content>\n"
                                                (str/join ""
                                                          (map #(str "        " (dashcard->xml %) "\n")
                                                               sorted-cards))
                                                "      </content>\n"
                                                "    </tab>\n")))
                                       sorted-tabs))
                        "  </tabs>\n"))]
    (render-llm-template
     :dashboard
     {:dashboard_id (str id)
      :dashboard_verified (boolean verified)
      :dashboard_archived (boolean archived)
      :dashboard_name name
      :dashboard_description (quoted-description description)
      :dashboard_history_xml (dashboard-history->xml dashboard)
      :dashboard_collection_xml (when collection (collection->xml collection))
      :dashboard_filters_xml (dashboard-filters->xml parameters)
      :dashboard_open_tab_xml (when open_tab
                                (str "  <open_tab id=\"" (:id open_tab) "\" name=\"" (escape-xml (:name open_tab))
                                     "\"/>\n"))
      :dashboard_tabs_xml tabs-xml})))

(defn database-schema->xml
  "Format database schema for LLM consumption."
  [{:keys [name description]}]
  (render-llm-template
   :database_schema
   {:database_schema_name name
    :database_schema_description (quoted-description description)}))

(defn database->xml
  "Format database for LLM consumption.
   Matches Python Database.llm_representation exactly."
  [{:keys [id name description schemas]}]
  (render-llm-template
   :database
   {:database_id (str id)
    :database_name name
    :database_description (quoted-description description)
    :database_schemas_xml (when (seq schemas)
                            (str/join "" (map database-schema->xml schemas)))}))

(defn user->xml
  "Format user for LLM consumption.
   Based on Python DummyGetCurrentUserResultSchema.llm_representation, with glossary cells escaped.
   Note: Glossary rows are used with |safe, so we must escape manually."
  [{:keys [id name email glossary]}]
  (let [glossary-rows (when (seq glossary)
                        (str/join "\n"
                                  (map (fn [[term definition]]
                                         (format-markdown-row (map markdown-cell [term definition])))
                                       glossary)))]
    (render-llm-template
     :user
     {:user_name name
      :user_id (str id)
      :user_email email
      :user_glossary_rows glossary-rows})))

(defn- search-result-tag-name
  "Get the XML tag name for a search result type.
   Maps to Python naming conventions."
  [result-type]
  (case result-type
    :metric "metric"
    :table "table"
    :model "metabase-model"
    :dataset "metabase-model"
    :card "metabase_question"
    :question "metabase_question"
    :dashboard "dashboard"
    :database "database"
    :transform "transform"
    (if result-type
      (clojure.core/name result-type)
      "item")))

(defn- search-result-uri-type
  "Map a search-result type to the entity-type segment of its `read_resource` URI, or nil
   when the type has no URI form (i.e. no dispatch clause in `metabot.tools.resources`)."
  [result-type]
  (let [t (some-> result-type clojure.core/name)]
    (case t
      ("model" "dataset") "model"
      ("card" "question") "question"
      ("database" "collection" "table" "metric"
                  "measure" "segment" "transform" "dashboard") t
      nil)))

(defn search-result->xml
  "Format a single search result as XML element.
   Emits a `uri` attribute (the numeric-id `read_resource` URI) for every type that has a
   URI form, so the LLM feeds it back verbatim instead of assembling URIs by hand — the
   failure mode there is pasting the `portable_entity_id` NanoID into the id slot.
   Includes database_id, database_engine, and fully_qualified_name for table/model results
   to match Python AI Service search output. For saved-question and model results also
   includes `portable_entity_id` so the LLM can paste it verbatim into `source-card:`
   without an extra `read_resource` call, and (when available) `database_name` — the
   human-readable name the LLM needs as the first slot of every portable FK in
   `construct_notebook_query`. A result in the audit database carries `sql_unavailable`, as in [[table->xml]].

   The Library attribute preserves both boolean values and is omitted when membership is unknown.

   Metric results also identify the source to use with `[metric, {}, <portable_entity_id>]` in an aggregation.
   `base_table_fully_qualified_name` and `database_name` identify a table source; `source_card_portable_entity_id`
   identifies a card source. `source_unavailable` means that no usable source can be offered. Metric results also
   list the filters in their definition, when there are any."
  [{:keys [id type name description verified official curated in_library can_write data_layer collection weak_match
           database_id database_name database_engine database_schema portable_entity_id
           base_table_portable_fk source_card_name source_card_portable_entity_id source_unavailable]
    definition-filters :definition_filters}]
  (let [fqn (cond
              (#{"table" :table} type)
              (when name (fully-qualified-name database_schema name))

              (#{"model" :model "dataset" :dataset} type)
              (when name (model-fully-qualified-name id name))

              :else nil)
        engine (when database_engine
                 (database-engine-or-unknown
                  (if (keyword? database_engine)
                    (clojure.core/name database_engine)
                    database_engine)))]
    (render-llm-template
     :search_result
     {:search_tag_name (search-result-tag-name type)
      :search_id (str id)
      :search_uri (when id
                    (when-let [uri-type (search-result-uri-type type)]
                      (metabase-uri uri-type id)))
      :search_name name
      :search_weak_match (boolean weak_match)
      :search_has_verified (some? verified)
      :search_verified verified
      :search_has_official (some? official)
      :search_official official
      :search_has_curated (some? curated)
      :search_curated curated
      :search_has_in_library (some? in_library)
      :search_in_library in_library
      :search_has_can_write (some? can_write)
      :search_can_write can_write
      :search_data_layer (some-> data_layer clojure.core/name)
      :search_description (quoted-description description)
      :search_definition_filters (metric-definition-filters-text definition-filters)
      :search_collection_name (:name collection)
      :search_database_id (when database_id (str database_id))
      :search_database_name database_name
      :search_database_engine engine
      :search_sql_unavailable (= audit/audit-db-id database_id)
      :search_fqn fqn
      :search_portable_entity_id portable_entity_id
      :search_base_table_fqn (when (and (vector? base_table_portable_fk)
                                        (= 3 (count base_table_portable_fk)))
                               (let [[_db schema table] base_table_portable_fk]
                                 (fully-qualified-name schema table)))
      :search_source_unavailable (boolean source_unavailable)
      :search_source_card_entity_id source_card_portable_entity_id
      :search_source_card_name source_card_name})))

(defn search-results->xml
  "Format search results as XML wrapped in search-results element."
  [results]
  (render-llm-template
   :search_results
   {:search_results_xml (str/join "\n" (map search-result->xml results))}))

(defn- sample-value-cell
  [_key value]
  (let [text (str value)]
    (markdown-cell (if (or (str/starts-with? text "\"") (re-find #"\R" text))
                     (quoting/quoted text)
                     text))))

(defn field-values-metadata->xml
  "Format field values metadata for LLM consumption.
   Based on Python FieldValuesMetadata.llm_representation, with cells escaped by [[markdown-cell]].
   Adds a note when only some values are listed or when the database couldn't be sampled for statistics.
   Tables use |safe in the template, so values must be escaped."
  [{:keys [field_values field_values_total has_more_values statistics statistics_unavailable]}]
  (let [escape-value        (fn [_k v] (markdown-cell v))
        sample-values-table (when (seq field_values)
                              (te/markdown-table
                               (map vector field_values)
                               {:value "Value"}
                               {:value-fn sample-value-cell}))
        shown               (count field_values)
        partial?            (and field_values_total
                                 (or has_more_values (< shown field_values_total)))

        stats-map   (u/remove-nils statistics)
        stats-table (when (seq stats-map)
                      (te/markdown-table
                       (update-keys stats-map #(->> % name (str "sample-")))
                       [:statistic :value]
                       {:value-fn escape-value}))]
    (render-llm-template
     :field_values_metadata
     {:sample_values_table sample-values-table
      :sample_values_shown shown
      :sample_values_total (when partial? field_values_total)
      :sample_values_more  has_more_values
      :stats_table         stats-table
      :stats_unavailable   statistics_unavailable})))

(defn field-metadata->xml
  "Format field metadata for LLM consumption.
   Matches Python GetFieldMetadataResultSchema.llm_representation exactly, plus an optional
   `source table` + `reference` (portable FK) when the caller supplies them — so a drilled-into
   field/dimension detail tells the LLM exactly how to reference the column. A `reference` field clause wins over
   the portable FK. Without either, the reference is `reference_name`, the column's output name (like `\"NAME_2\"`).
   A field with only a `source_table` gets its source table and no reference."
  [{:keys [field_id value_metadata portable_fk reference reference_name source_table table_reference]}]
  (render-llm-template
   :field_metadata
   {:field_metadata_field_id field_id
    :field_metadata_source    (dimension-source-table {:portable_fk     portable_fk
                                                       :source_table    source_table
                                                       :table_reference table_reference})
    ;; rendered with |safe — escape XML structural chars but keep the JSON's quotes readable,
    ;; like the `:reference` column in [[format-metric-dimensions-table]]
    :field_metadata_reference (some-> (cond
                                        (vector? reference)      reference
                                        (vector? portable_fk)    portable_fk
                                        (string? reference_name) reference_name)
                                      json/encode
                                      escape-xml-content)
    :field_metadata_value_xml (when value_metadata
                                (field-values-metadata->xml value_metadata))}))

(defn get-metadata-result->xml
  "Format the `list_available_fields` result for LLM consumption.

  A question in `questions` was requested as a metric or a model; the output says that they are questions."
  [{:keys [metrics tables models questions errors]}]
  (let [metadata-metrics (when (seq metrics)
                           (str "<metrics>\n"
                                (str/join "\n" (map metric->xml metrics))
                                "\n</metrics>\n"))
        metadata-tables (when (seq tables)
                          (str "<tables>\n"
                               (str/join "\n" (map table->xml tables))
                               "\n</tables>\n"))
        metadata-models (when (seq models)
                          (str "<metabase-models>\n"
                               (str/join "\n" (map model->xml models))
                               "\n</metabase-models>\n"))
        metadata-questions (when (seq questions)
                             (str "<questions>\n"
                                  (str/join "\n" (map question->xml questions))
                                  "\n</questions>\n"))]
    (render-llm-template
     :get_metadata_result
     {:metadata_has_any (boolean (or metadata-metrics metadata-tables metadata-models metadata-questions))
      :metadata_metrics_xml metadata-metrics
      :metadata_tables_xml metadata-tables
      :metadata_models_xml metadata-models
      :metadata_questions_xml metadata-questions
      ;; a curated-only Metabot omits `query_json`, and the export can return nil
      :metadata_questions_have_query (boolean (some (comp repr-data->llm-block :query_json) questions))
      :metadata_errors (when (seq errors) (str/join "\n" errors))})))

(defn transform->xml
  "Format a transform for LLM consumption."
  [{:keys [id name description source target]}]
  (render-llm-template
   :transform
   {:transform_id              (str id)
    :transform_name            name
    :transform_description     (quoted-description description)
    :transform_source_type     (some-> (:type source) clojure.core/name)
    :transform_source_database (when-let [db (:source-database source)] (str db))
    :transform_source_query    (transform-query->text (:query source))
    :transform_target          (when target (pr-str target))}))

(def formatters
  "XML formatters for different entity types"
  {:metric     metric->xml
   :measure    measure->xml
   :segment    segment->xml
   :table      table->xml
   :model      model->xml
   :question   question->xml
   :dashboard  dashboard->xml
   :database   database->xml
   :user       user->xml
   :query      query->xml
   :collection collection->xml
   :transform  transform->xml})

(defn entity->xml
  "Dispatch to appropriate XML formatter based on entity type."
  [entity]
  (if-let [formatter (get formatters (:type entity))]
    (formatter entity)
    (do
      (log/warn "Unknown entity type" {:type (:type entity)})
      (pr-str entity))))

;; ----- Generic list / entity renderers used by the read-resource navigation tools -----

(def ^:private item-attr-keys
  "Attributes rendered as XML attrs on each <item> element. Order matters for stable output."
  [:type :id :dashcard_id :tab_id :all_tabs :row :col :size_x :size_y :name :uri
   :database_id :collection_id :table_id :can_write
   :schema :display_name :authority_level :is_personal :path :location
   :engine :sql_unavailable :timestamp])

(defn- item-attrs->xml
  [item]
  (->> item-attr-keys
       (keep (fn [k]
               (let [v (get item k)]
                 (when (if (= k :can_write) (contains? item k) v)
                   (str (clojure.core/name k) "=\"" (escape-xml (str v)) "\"")))))
       (str/join " ")))

(defn- list-item->xml
  "Render one item from a metabot-list response."
  [{:keys [description] :as item}]
  (let [attrs (item-attrs->xml item)]
    (if-let [description (quoted-description description)]
      (str "<item " attrs ">" description "</item>")
      (str "<item " attrs "/>"))))

(defn metabot-list->xml
  "Render a list-shaped read-resource response.

   Input shape:
     {:list-type      :databases     ; keyword, becomes the type attribute
      :items          [{:type \"database\" :id 1 :name \"Sample\" :uri \"...\" :description \"...\"} ...]
      :total          5
      :page           1
      :pages          1
      :next-page-uri  \"metabase://databases?page=2\"}   ; present when truncated

   An optional `:tabs` vector of `{:id .. :name ..}` (dashboard items) renders as a `<tabs>`
   block ahead of the items; items reference tabs via their `tab_id` attribute, and an item on every tab has
   `all_tabs`.

   Output shape:
     <list type=\"databases\" total=\"5\" page=\"1\" pages=\"1\" showing=\"5\" truncated=\"false\">
       <item type=\"database\" id=\"1\" name=\"Sample\" uri=\"metabase://database/1\">Description</item>
       ...
     </list>"
  [{:keys [list-type items total page pages tabs next-page-uri]}]
  (let [type-attr (clojure.core/name (or list-type :items))
        tabs-xml  (when (seq tabs)
                    (str "<tabs>\n"
                         (str/join "\n" (map (fn [{:keys [id name]}]
                                               (str "  <tab tab_id=\"" id "\" name=\"" (escape-xml name) "\"/>"))
                                             tabs))
                         "\n</tabs>"))
        item-xml  (str/join "\n" (map list-item->xml items))
        showing   (count items)
        truncated (< page pages)
        note      (when truncated
                    (str "<truncation-note>Page " page " of " pages " (" showing " of " total " items). "
                         "Fetch " (escape-xml next-page-uri) " for the next page. Copy it exactly; do not "
                         "modify its query string.</truncation-note>"))]
    (str "<list type=\"" type-attr "\" total=\"" total
         "\" page=\"" (or page 1)
         "\" pages=\"" (or pages 1)
         "\" showing=\"" showing
         "\" truncated=\"" (boolean truncated) "\">\n"
         (when tabs-xml (str tabs-xml "\n"))
         (when (seq items) (str item-xml "\n"))
         (when note (str note "\n"))
         "</list>")))

(defn metabot-entity->xml
  "Render a single entity as a flat XML element with attrs and an optional body.
  The body holds the description on one line, then each of `:lines` on its own line, then `:query_text` in a code
  block, which keeps its line breaks."
  [{:keys [type description lines query_text] :as entity}]
  (let [tag   (clojure.core/name (or type :entity))
        attrs (item-attrs->xml entity)
        body  (str (quoted-description description)
                   (when (seq lines)
                     (str "\n" (str/join "\n" (map one-line-content lines)) "\n"))
                   (when query_text
                     (str "\n" (te/code query_text))))]
    (if (seq body)
      (str "<" tag (when-not (str/blank? attrs) (str " " attrs)) ">"
           body "</" tag ">")
      (str "<" tag (when-not (str/blank? attrs) (str " " attrs)) "/>"))))
