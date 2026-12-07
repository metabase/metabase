(ns metabase.source-swap.native
  (:require
   [clojure.string :as str]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.parameters.parse :as lib.params.parse]
   [metabase.lib.parameters.parse.types :as lib.params.parse.types]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.sql-tools.core :as sql-tools]
   ;; sql-tools.init registers multimethod implementations for :macaw parser backend
   [metabase.sql-tools.init]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf]))

(set! *warn-on-reflection* true)

;;; ====================== Placeholder Helpers for Native SQL ======================
;;;
;;; These functions convert Metabase template tag syntax to/from placeholder syntax
;;; that SQL parsers can handle:
;;;   - {{tags}} → __MB_N__ (valid SQL identifiers)
;;;   - [[optionals]] → /*__MB_OPT_START__*/.../*__MB_OPT_END__*/ (SQL comments)
;;;
;;; We use unique markers (__MB_OPT_START__, __MB_OPT_END__) to avoid collisions
;;; with user SQL that might contain [[, ]], or similar patterns in comments.
;;;
;;; This allows sql-tools/replace-names to do AST-level table renaming while
;;; preserving the template tags.
;;;
;;; sql-tools/swap-tables writes each new name over the old one and leaves the markers where they were. When it
;;; cannot, sql-tools/replace-names generates the SQL from the AST.

(def ^:private opt-start-marker "/*__MB_OPT_START__*/")
(def ^:private opt-end-marker "/*__MB_OPT_END__*/")

(defn- unplaceable
  "The exception for SQL whose optional clauses cannot be kept in place."
  [sql]
  (ex-info "Cannot keep the optional clauses of this SQL in place." {:sql sql}))

(defn- process-tokens
  "Process a sequence of parsed tokens, returning {:sql ... :placeholders ... :idx ...}.
   Recursively handles optional clause contents."
  [tokens initial-idx]
  (loop [tokens tokens
         sql ""
         placeholders {}
         idx initial-idx]
    (if (perf/empty? tokens)
      {:sql sql :placeholders placeholders :idx idx}
      (let [[token & rest-tokens] tokens]
        (if (string? token)
          (recur rest-tokens (str sql token) placeholders idx)
          ;; It's a param or optional
          (case (:lib/type token)
            ::lib.params.parse.types/param
            (let [placeholder (str "__MB_" idx "__")
                  original (str "{{" (:k token) "}}")]
              (recur rest-tokens
                     (str sql placeholder)
                     (assoc placeholders placeholder original)
                     (inc idx)))

            ::lib.params.parse.types/optional
            ;; Wrap optional with unique comment markers and recursively process contents
            (let [{inner-sql :sql
                   inner-placeholders :placeholders
                   new-idx :idx} (process-tokens (:args token) idx)]
              (recur rest-tokens
                     (str sql opt-start-marker inner-sql opt-end-marker)
                     (merge placeholders inner-placeholders)
                     new-idx))

            ;; Unknown token type - skip
            (recur rest-tokens sql placeholders idx)))))))

(defn- sql->placeholders
  "Convert SQL with template tags to SQL with placeholders.
   - Template tags {{x}} become __MB_N__ placeholders
   - Optional clauses [[...]] become /*__MB_OPT_START__*/.../*__MB_OPT_END__*/

   Returns {:sql \"...\" :placeholders {\"__MB_0__\" \"{{x}}\" ...}}"
  [sql]
  (let [parsed (lib.params.parse/parse sql)
        {:keys [sql placeholders]} (process-tokens parsed 0)]
    {:sql sql :placeholders placeholders}))

(def ^:private mb-start-re #"/\*\s*__MB_OPT_START__\s*\*/")
(def ^:private mb-stop-re #"/\*\s*__MB_OPT_END__\s*\*/")

(defn- restore-placeholders
  "Restore original syntax from placeholder SQL.
   - Replaces __MB_N__ with original {{tag}} syntax
   - Replaces /*__MB_OPT_START__*/ and /*__MB_OPT_END__*/ markers back to [[ and ]]
   - Handles spacing variations SQL parsers may introduce in comments"
  [sql placeholders]
  (-> (reduce (fn [s [placeholder original]]
                (str/replace s placeholder original))
              sql
              placeholders)
      ;; Restore optional clause markers (handle spacing variations)
      (str/replace mb-start-re "[[")
      (str/replace mb-stop-re "]]")))

(defn- check-optionals
  "Return `restored`, or throw when its optional clauses may have moved.

   They may have when `renamed`, the SQL it was restored from, does not hold `marker-count` markers, when a marker is
   left in `restored`, or when its optional clauses do not parse, as with `]] [[` or `[[ ]]` without a parameter."
  [restored renamed marker-count]
  (when (or (not= marker-count (count (re-seq #"__MB_OPT_" renamed)))
            (str/includes? restored "__MB_OPT_")
            (try (lib.params.parse/parse restored) false (catch Exception _ true)))
    (throw (unplaceable restored)))
  restored)

(defn- card-slug
  "Generate a slug for a card name, matching the frontend `slugg` library behavior.
   Collapses consecutive hyphens and trims leading/trailing hyphens."
  [card-name]
  (-> (u/slugify card-name)
      (str/replace "_" "-")
      (str/replace #"-{2,}" "-")
      (str/replace #"^-|-$" "")))

;;; ====================== Table Tag Helpers ======================
;;;
;;; Table tags are `:type :table` template tags like {{my_table}} where
;;; the SQL uses a stable variable name and the tag has a `:table-id`.
;;; Unlike card tags ({{#123}}), the SQL doesn't embed the ID directly.

(mu/defn- find-table-tags :- ::lib.schema.template-tag/template-tags
  "Find all template tags of :type :table that reference the given `table-id`."
  [template-tags :- [:maybe ::lib.schema.template-tag/template-tags]
   table-id      :- ::lib.schema.id/table]
  (filter (fn [tag]
            (and (= (:type tag) :table)
                 (= (:table-id tag) table-id)))
          template-tags))

(defn- replace-tag-in-sql
  "Replace {{old-tag-name}} with {{new-tag-name}} in parsed SQL tokens.
   Returns the reconstructed SQL string."
  [parsed old-tag-name new-tag-name]
  (apply str
         (for [token parsed]
           (cond
             (string? token)
             token

             (lib.params.parse.types/param? token)
             (str "{{" (if (= (:k token) old-tag-name) new-tag-name (:k token)) "}}")

             (lib.params.parse.types/optional? token)
             (str "[[" (replace-tag-in-sql (:args token) old-tag-name new-tag-name) "]]")

             :else
             (str token)))))

(mu/defn- update-table-tags-for-table-swap :- ::lib.schema.template-tag/template-tags
  "Update :type :table template tags when swapping table→table.
   Just updates the :table-id field."
  [template-tags :- [:maybe ::lib.schema.template-tag/template-tags]
   old-table-id  :- ::lib.schema.id/table
   new-table-id  :- ::lib.schema.id/table]
  (mapv (fn [tag]
          (cond-> tag
            (and (= (:type tag) :table)
                 (= (:table-id tag) old-table-id))
            (assoc :table-id new-table-id)))
        template-tags))

;;; ====================== Dimension Tag Helpers ======================
;;;
;;; Dimension tags are `:type :dimension` (field filters) containing
;;; `:field-id <id>`. When swapping tables, we need
;;; to remap field IDs to the equivalent fields on the new table.

(mu/defn- update-dimension-tags :- ::lib.schema.template-tag/template-tags
  "Update :type :dimension and :type :temporal-unit template tags, remapping field IDs from old table to new table.
   Finds matching fields by name."
  [query         :- ::lib.schema/query
   template-tags :- [:maybe ::lib.schema.template-tag/template-tags]
   old-table-id  :- ::lib.schema.id/table
   new-table-id  :- ::lib.schema.id/table]
  (let [old-fields (lib.metadata/fields query old-table-id)
        new-fields (lib.metadata/fields query new-table-id)]
    (mapv (fn [tag]
            (or (when (#{:dimension :temporal-unit} (:type tag))
                  (when-some [field (perf/some #(when (= (:id %) (:field-id tag)) %) old-fields)]
                    (when-some [new-field (perf/some #(when (= (:name %) (:name field)) %) new-fields)]
                      (assoc tag :field-id (:id new-field)))))
                tag))
          template-tags)))

(mu/defn- update-table-tags-for-card-swap :- [:map
                                              [:sql           :string]
                                              [:template-tags [:maybe ::lib.schema.template-tag/template-tags]]]
  "Update :type :table template tags when swapping table→card.
   Changes tag type from :table to :card, updates SQL to use {{#id-slug}} syntax.
   Preserves optional fields like :required and :default from the original tag.
   Returns {:sql new-sql :template-tags new-tags}."
  [sql           :- :string
   template-tags :- [:maybe ::lib.schema.template-tag/template-tags]
   old-table-id  :- ::lib.schema.id/table
   new-card-id   :- ::lib.schema.id/card
   new-card-name :- :string]
  (let [table-tags   (find-table-tags template-tags old-table-id)
        slug         (card-slug new-card-name)
        card-tag-key (str "#" new-card-id "-" slug)]
    (if (perf/empty? table-tags)
      {:sql sql :template-tags template-tags}
      ;; Replace each table tag with a card tag
      (let [ ;; Replace all matching tag names in SQL
            new-sql (reduce (fn [s {old-tag-name :name, :as _table-tag}]
                              (replace-tag-in-sql (lib.params.parse/parse s) old-tag-name card-tag-key))
                            sql
                            table-tags)
            ;; Get first old tag to preserve its optional fields (:required, :default)
            ;; Note: :id is NOT preserved - new tag gets a new UUID
            first-old-tag (first table-tags)
            preserved-fields (perf/select-keys first-old-tag [:required :default])
            ;; Update template-tags: remove old table tags, add new card tag
            new-tags (as-> template-tags tags
                       ;; Remove old table tags
                       (reduce (fn [tags {table-tag-name :name, :as _table-tag}]
                                 (remove #(= (:name %) table-tag-name)
                                         tags))
                               tags
                               table-tags)
                       ;; Add new card tag with preserved fields
                       (conj (vec tags) (merge preserved-fields
                                               {:type         :card
                                                :card-id      new-card-id
                                                :name         card-tag-key
                                                :display-name card-tag-key})))]
        {:sql new-sql :template-tags new-tags}))))

(defn- unquote-template-refs
  "The SQL AST tool quotes identifiers containing special characters. Card template refs
   like {{#123-slug}} get turned into \"{{#123-slug}}\", but they must be unquoted for the
   native query processor to recognize them."
  [sql]
  (-> sql
      (str/replace "\"{{" "{{")
      (str/replace "}}\"" "}}")))

(defn- replace-table-in-native-sql
  "Replace table names in native SQL, preserving template tags.
   Uses sql-tools/swap-tables to write the new names over the old ones, which leaves the rest of the SQL as written.
   When it refuses or fails, or its result loses or breaks an optional clause, the SQL is generated from the AST with
   sql-tools/replace-names instead.

   Both old-table and new-table use the same convention:
   - A string like \"ORDERS\" (no schema)
   - A map like {:table \"ORDERS\" :schema \"PUBLIC\"} (with schema)
   - {:table \"ORDERS\"} or {:table \"ORDERS\" :schema nil} (no schema, same as string)

   When old-table has a schema and new-table doesn't, the schema is actively cleared
   from the SQL AST (e.g., `FROM public.orders` → `FROM new_orders`, not
   `FROM public.new_orders`)."
  [driver sql old-table new-table]
  (let [{placeholder-sql :sql
         placeholders :placeholders} (sql->placeholders sql)
        ;; Normalize both to maps
        old-spec   (if (string? old-table) {:table old-table} old-table)
        new-spec   (if (string? new-table) {:table new-table} new-table)
        old-schema (:schema old-spec)
        new-schema (:schema new-spec)
        ;; When old has a schema but new doesn't, actively clear the schema via {:schema nil}
        ;; so `FROM public.orders` becomes `FROM new_orders` (not `FROM public.new_orders`)
        new-spec   (if (and old-schema (not new-schema))
                     (assoc new-spec :schema nil)
                     new-spec)
        ;; Build replacement entries with both schema-qualified and unqualified keys
        ;; so both `FROM orders` and `FROM public.orders` are matched.
        base-key      {:table (:table old-spec)}
        schema-key    (cond-> base-key old-schema (assoc :schema old-schema))
        table-entries (cond-> {schema-key new-spec}
                        old-schema (assoc base-key new-spec))
        restore    (fn [renamed]
                     (-> renamed
                         ;; The SQL AST tool quotes identifiers with special chars, but card template refs
                         ;; like {{#123-slug}} must stay unquoted for the native query processor.
                         unquote-template-refs
                         (restore-placeholders placeholders)
                         ;; Each optional clause has two markers, wherever they were put.
                         (check-optionals renamed (count (re-seq #"__MB_OPT_" placeholder-sql)))))]
    (or (try
          (some-> (:sql (sql-tools/swap-tables driver placeholder-sql table-entries {:alias? false}))
                  restore)
          ;; The in-place rename is an optimization: any failure of it, including a parser error, falls back.
          (catch Exception _
            nil))
        (-> (sql-tools/replace-names
             driver
             placeholder-sql
             {:tables table-entries}
             ;; allow-unused? needed when new-table contains special chars
             ;; like {{#123}} which aren't valid SQL identifiers, and also when
             ;; only one of the two keys (qualified/unqualified) matches.
             {:allow-unused? true})
            restore))))

(defn- replace-table-in-native-query
  "Replace table references in a native query's SQL.
   Handles both:
   - Raw SQL table names (AST-level replacement)
   - Table template tags (:type :table with :table-id)

   Parameters:
   - query: MBQL 5 query with native stage
   - old-table-id: ID of table to replace
   - new-table-id: ID of replacement table"
  [query old-table-id new-table-id]
  (or (when-let [database  (lib.metadata/database query)]
        (when-let [old-table (lib.metadata/table query old-table-id)]
          (when-let [new-table (lib.metadata/table query new-table-id)]
            (let [driver    (:engine database)
                  sql       (lib/raw-native-query query)
                  tags      (lib/template-tags query)
                  old-spec  (cond-> {:table (:name old-table)}
                              (:schema old-table) (assoc :schema (:schema old-table)))
                  new-spec  (cond-> {:table (:name new-table)}
                              (:schema new-table) (assoc :schema (:schema new-table)))
                  new-sql   (replace-table-in-native-sql driver sql old-spec new-spec)
                  new-tags  (update-dimension-tags
                             query
                             (update-table-tags-for-table-swap tags old-table-id new-table-id)
                             old-table-id
                             new-table-id)]
              (-> query
                  (lib/with-native-query new-sql)
                  (lib/with-template-tags new-tags))))))
      query))

(defn- replace-table-with-card-in-native
  "Replace table references in native SQL with a card template tag.
   Handles both:
   - Raw SQL table names → {{#card-id-slug}}
   - Table template tags ({{my_table}}) → {{#card-id-slug}}

   E.g., `FROM orders` → `FROM {{#123-my-card}}`
   E.g., `FROM {{my_table}}` → `FROM {{#123-my-card}}`

   Parameters:
   - query: MBQL 5 query with native stage
   - old-table-id: ID of table to replace
   - new-card-id: ID of card to reference"
  [query old-table-id new-card-id]
  (or (when-let [database (lib.metadata/database query)]
        (when-let [old-table (lib.metadata/table query old-table-id)]
          (when-let [new-card (lib.metadata/card query new-card-id)]
            (let [driver                      (:engine database)
                  sql                         (lib/raw-native-query query)
                  template-tags               (lib/template-tags query)
                  slug                        (card-slug (:name new-card))
                  card-tag-name               (str "#" new-card-id "-" slug)
                  card-ref                    (str "{{" card-tag-name "}}")
                  old-spec                    (cond-> {:table (:name old-table)}
                                                (:schema old-table) (assoc :schema (:schema old-table)))
                  sql-after-raw               (replace-table-in-native-sql driver sql old-spec card-ref)
                  {:keys [sql template-tags]} (update-table-tags-for-card-swap
                                               sql-after-raw
                                               template-tags
                                               old-table-id
                                               new-card-id
                                               (:name new-card))
                  new-tag                     {:type         :card
                                               :card-id      new-card-id
                                               :name         card-tag-name
                                               :display-name card-tag-name}
                  template-tags               (mapv (fn [{tag-name :name, :as tag}]
                                                      (if (= tag-name card-tag-name)
                                                        new-tag
                                                        tag))
                                                    template-tags)]
              (-> query
                  (lib/with-native-query sql)
                  (lib/with-template-tags template-tags))))))
      query))

(defn- replace-card-refs-with-table
  "Rebuild SQL from parsed tokens, replacing references to `old-card-id` with a subquery of `table-name`."
  [parsed old-card-id table-name]
  (let [old-tag (str "#" old-card-id)]
    (apply str
           (for [token parsed]
             (cond
               (string? token)
               token

               (lib.params.parse.types/param? token)
               (let [k (:k token)]
                 (if (or (= k old-tag)
                         (str/starts-with? k (str old-tag "-")))
                   (str "(SELECT * FROM " table-name ")")
                   (str "{{" k "}}")))

               (lib.params.parse.types/optional? token)
               (str "[[" (replace-card-refs-with-table (:args token) old-card-id table-name) "]]")

               :else
               (str token))))))

(defn- replace-card-with-table-in-native
  "Replace references to `old-card-id` in a native query with a subquery selecting from `new-table-id`."
  [query old-card-id new-table-id]
  (or (when-let [database  (lib.metadata/database query)]
        (when-let [new-table (lib.metadata/table query new-table-id)]
          (let [driver    (:engine database)
                sql       (lib/raw-native-query query)
                table-ref (if (:schema new-table)
                            (sql.u/quote-name driver :table (:schema new-table) (:name new-table))
                            (sql.u/quote-name driver :table (:name new-table)))
                parsed    (lib.params.parse/parse sql)
                new-sql   (replace-card-refs-with-table parsed old-card-id table-ref)]
            ;; with-native-query re-extracts template tags from the SQL;
            ;; since the card ref is gone, its tag is automatically removed.
            (lib/with-native-query query new-sql))))
      query))

(mu/defn- replace-template-tags :- ::lib.schema.template-tag/template-tags
  "Replaces references to `old-card-id` with `new-card-id` in a template-tags map.
   Preserves slug format: if old key was `#42-my-query`, new key will be `#99-new-query-name`."
  [tags          :- [:maybe ::lib.schema.template-tag/template-tags]
   old-card-id   :- ::lib.schema.id/card
   new-card-id   :- ::lib.schema.id/card
   new-card-name :- :string]
  (let [old-tag  (str "#" old-card-id)
        new-slug (when new-card-name
                   (card-slug new-card-name))]
    (mapv (fn [{tag-name :name, :as tag}]
            (if (= (:card-id tag) old-card-id)
              (let [ ;; Check if old key had a slug (e.g., "#42-my-query" vs "#42")
                    had-slug? (str/starts-with? tag-name (str old-tag "-"))
                    new-key   (if (and had-slug? new-slug)
                                (str "#" new-card-id "-" new-slug)
                                (str "#" new-card-id))]
                (assoc tag
                       :card-id new-card-id
                       :name new-key
                       :display-name new-key))
              tag))
          tags)))

(defn- replace-card-refs-in-parsed
  "Walk parsed SQL tokens, replacing card references to old-card-id with new-card-id.
   Returns the reconstructed SQL string.
   Handles card refs with slugs like {{#42-my-query-name}}.
   When a slugged ref is found, generates a new slug from `new-card-name`."
  [parsed old-card-id new-card-id new-card-name]
  (let [old-tag (str "#" old-card-id)
        new-slug (when new-card-name
                   (card-slug new-card-name))]
    (apply str
           (for [token parsed]
             (cond
               (string? token)
               token

               (lib.params.parse.types/param? token)
               (let [k (:k token)]
                 (cond
                   ;; Match exact tag (no slug) -> replace with plain format
                   (= k old-tag)
                   (str "{{#" new-card-id "}}")

                   ;; Match tag with slug suffix (e.g., #42-my-query) -> replace with new slug
                   (str/starts-with? k (str old-tag "-"))
                   (if new-slug
                     (str "{{#" new-card-id "-" new-slug "}}")
                     (str "{{#" new-card-id "}}"))

                   :else
                   (str "{{" k "}}")))

               (lib.params.parse.types/optional? token)
               (str "[[" (replace-card-refs-in-parsed (:args token) old-card-id new-card-id new-card-name) "]]")

               :else
               (str token))))))

(defn- swap-card-in-native-query
  "Pure transformation: replaces references to `old-card-id` with `new-card-id`
   in a native query's SQL text and template-tag map.

   Uses the Metabase parameter parser to properly identify card references,
   handling edge cases like:
   - Card refs with slugs: {{#42-my-query}}
   - Card refs with whitespace: {{ #42 }}
   - Card refs in optional clauses: [[...{{#42}}...]]"
  [query old-card-id new-card-id]
  (or (when-let [new-card (lib.metadata/card query new-card-id)]
        (let [sql           (lib/raw-native-query query)
              new-card-name (:name new-card)
              parsed        (lib.params.parse/parse sql)
              new-sql       (replace-card-refs-in-parsed parsed old-card-id new-card-id new-card-name)
              new-tags      (replace-template-tags (lib/template-tags query) old-card-id new-card-id new-card-name)]
          (-> query
              (lib/with-native-query new-sql)
              (lib/with-template-tags new-tags))))
      query))

(defn swap-source-in-native-stages
  "Dispatch native query updates based on old/new source types.
   Handles all four combinations: card→card, table→table, table→card, card→table."
  [query [old-source-type old-source-id] [new-source-type new-source-id]]
  (case [old-source-type new-source-type]
    [:card  :card]  (swap-card-in-native-query query old-source-id new-source-id)
    [:table :table] (replace-table-in-native-query query old-source-id new-source-id)
    [:table :card]  (replace-table-with-card-in-native query old-source-id new-source-id)
    [:card  :table] (replace-card-with-table-in-native query old-source-id new-source-id)
    ;; No-op for unknown combinations
    query))
