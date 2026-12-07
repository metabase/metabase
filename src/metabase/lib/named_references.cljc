(ns metabase.lib.named-references
  "MBQL with named references: an MBQL 5 query that refers to tables and columns by name, so that the query is the only
  thing needed to compile it.

  - A table is a `[schema table]` pair where MBQL 5 has a Table ID: `{:source-table [\"public\" \"orders\"]}`.

  - A column is a name ref with a type, which MBQL 5 already has: `[:field {:base-type :type/Integer} \"id\"]`. A column
    of a joined table also has a `:join-alias`.

  - In a stage with a `:source-table`, a ref with no `:join-alias` names a column of that table. A ref with a
    `:join-alias` names a column of that join's table. In a later stage, a ref names a column of the previous stage.

  - The query has no `:database`. `:lib/type` and `:lib/uuid` can be left out. The options map of a clause cannot.

  [[named-references->query]] is the pre-pass. It swaps each pair for a made-up Table ID and builds shim metadata from
  the names and types in the query. Lib and the query processor then get a regular MBQL 5 query and a metadata
  provider, as they do today.

  The shim metadata knows only the columns that the query names, so nothing knows the full list of columns of a table.
  A stage that needs that list, because it has no `:fields`, `:aggregation` or `:breakout`, has to select `*`.
  [[select-all-when-columns-unknown]] does that to a preprocessed query.

  Barebones metadata is an optional second input, for what the query cannot carry. Its shape is not final:

    {:tables [{:name \"orders\", :schema \"public\"}]
     :fields [{:table \"orders\", :name \"id\", :base-type :type/Integer}
              {:table \"orders\", :name \"total\", :base-type :type/Float}]}

  - A field names its table with `:table`. `:schema` is optional in a table and in a field: without it, the entry is
    about the table of that name in every schema.

  - The other keys of a table or a field are those of Lib table and column metadata, for example `:database-type` or
    `:fingerprint`. Keys can be strings, in kebab-case or in snake_case, as in parsed JSON.

  - The `:fields` of a table are taken to be all of its columns. The table then needs no `SELECT *`, and a ref to a
    column that is not listed, or with another `:base-type` than the listed one, is an error."
  (:refer-clojure :exclude [empty? every? get-in mapv select-keys some])
  (:require
   #?@(:clj
       ([potemkin :as p]
        [pretty.core :as pretty]))
   [clojure.string :as str]
   [malli.error :as me]
   [medley.core :as m]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.normalize :as lib.normalize]
   [metabase.lib.query :as lib.query]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.lib.walk :as lib.walk]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [empty? every? get-in mapv select-keys some]]))

#?(:clj (set! *warn-on-reflection* true))

(defn- table?
  [x]
  (and (vector? x)
       (= (count x) 2)
       (every? string? x)
       (not-any? str/blank? x)))

(mr/def ::table
  "A table, named by its schema and its name. This is one `:fn` and not a `:tuple` so that every way to get it wrong,
  such as a table ID or a name with no schema, gives the same message."
  [:fn
   {:error/message    "a [schema, table] pair of non-blank strings, for example [\"public\", \"orders\"]"
    :decode/normalize (fn [x]
                        (cond-> x
                          (sequential? x) vec))}
   table?])

(mr/def ::join
  "A join in a query with named references. The pre-pass only reads its `:stages`, and Lib checks the other keys once
  the tables are IDs."
  [:map
   {:decode/normalize lib.schema.common/normalize-map}
   [:stages [:sequential {:min 1} [:ref ::stage]]]])

(mr/def ::stage
  "A stage of a query with named references. It differs from an MBQL 5 stage only in its `:source-table`, and Lib checks
  the other keys once the tables are IDs."
  [:map
   {:decode/normalize lib.schema.common/normalize-map}
   [:source-table {:optional true} [:ref ::table]]
   [:joins        {:optional true} [:sequential [:ref ::join]]]])

(mr/def ::query
  "MBQL with named references. This schema covers what differs from MBQL 5. Once [[named-references->query]] has
  swapped the tables for IDs, it checks the whole query against `:metabase.lib.schema/query`."
  [:map
   {:decode/normalize lib.schema.common/normalize-map}
   [:stages [:sequential {:min 1} [:ref ::stage]]]])

(mr/def ::metadata.table
  "A table in barebones metadata. Its other keys are those of Lib table metadata."
  [:map
   {:decode/normalize lib.schema.common/normalize-map}
   [:name   ::lib.schema.common/non-blank-string]
   [:schema {:optional true} [:maybe ::lib.schema.common/non-blank-string]]])

(mr/def ::metadata.field
  "A column of a table in barebones metadata. `:table` is the name of the table. Its other keys are those of Lib column
  metadata."
  [:map
   {:decode/normalize lib.schema.common/normalize-map}
   [:table  ::lib.schema.common/non-blank-string]
   [:name   ::lib.schema.common/non-blank-string]
   [:schema {:optional true} [:maybe ::lib.schema.common/non-blank-string]]])

(mr/def ::metadata
  "Barebones metadata: what a query with named references cannot carry. The shape is not final."
  [:map
   {:decode/normalize lib.schema.common/normalize-map}
   [:tables {:optional true} [:maybe [:sequential ::metadata.table]]]
   [:fields {:optional true} [:maybe [:sequential ::metadata.field]]]])

(mr/def ::undecoded-query
  "A `::query` as it arrives, in any state of normalization, string keys included: parsed JSON, for example.
  [[named-references->query]] decodes it, checks it and says what is wrong with it, so this asks for no more than a map."
  [:map {:description "MBQL with named references that is not decoded or checked yet"}])

(mr/def ::undecoded-metadata
  "`::metadata` as it arrives, in any state of normalization, string keys included."
  [:map {:description "barebones metadata that is not decoded or checked yet"}])

(mr/def ::unchecked-map
  "A map that is about to be normalized or checked against a schema, so nothing else is known about it yet."
  [:map {:description "a map that is not checked yet"}])

(mr/def ::schema-error
  "One mistake that a schema found in a query or in metadata: a message, and the path to the mistake, as for `get-in`."
  [:map
   [:path    [:sequential [:or :keyword :string :int]]]
   [:message :string]])

(mr/def ::error-data
  "What the errors that this namespace throws can have in their `ex-data`, next to the `:type`."
  [:map
   [:errors       {:optional true} [:sequential ::schema-error]]
   [:table        {:optional true} [:ref ::table]]
   [:column       {:optional true} :string]
   [:columns      {:optional true} [:sequential :string]]
   [:base-types   {:optional true} [:set ::lib.schema.common/base-type]]
   [:clause       {:optional true} vector?]
   [:card-id      {:optional true} ::lib.schema.id/card]
   [:template-tag {:optional true} :string]
   [:join-alias   {:optional true} :string]])

(def ^:private unknown-columns-name
  "The name of the placeholder column of a shim table whose list of columns is not known. It stands for the columns of
  the table that the query does not name, and it never reaches the SQL: [[select-all-when-columns-unknown]] turns a
  stage that selects it into a stage that selects `*`, and rejects a query that still refers to it."
  "__columns_not_known__")

(mu/defn- invalid-query :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  [message :- :string
   data    :- ::error-data]
  (ex-info message (assoc data :type ::invalid-query)))

(mu/defn- invalid-metadata :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  [message :- :string
   data    :- ::error-data]
  (ex-info message (assoc data :type ::invalid-metadata)))

(mu/defn- missing-metadata :- [:fn {:error/message "an ExceptionInfo"} ex-data]
  "An error for a query that needs metadata it does not carry. `needs` says which."
  [message :- :string
   needs   :- :keyword
   data    :- ::error-data]
  (ex-info message (assoc data :type ::missing-metadata, :needs needs)))

(mu/defn- schema-errors :- [:sequential ::schema-error]
  "Humanized Malli errors have the shape of the value that was checked, with a list of messages wherever it has a
  mistake. Flatten `humanized` into one entry for each message, with the path to the mistake.

  A few Lib schemas have a function for an error message, so that the message is translated when it is shown and not
  when the schema is defined. Malli leaves such a message a function, and this calls it."
  ([humanized :- [:fn {:error/message "humanized Malli errors"} coll?]]
   (schema-errors [] humanized))

  ([path      :- [:sequential [:or :keyword :string :int]]
    humanized :- [:fn {:error/message "humanized Malli errors"} coll?]]
   (if (map? humanized)
     (into []
           (mapcat (fn [[k v]]
                     ;; Malli puts the messages about a map that also has mistakes in its values under this key
                     (schema-errors (cond-> path (not= k :malli/error) (conj k)) v)))
           humanized)
     (into []
           (comp (map-indexed (fn [i x]
                                (cond
                                  ;; a message about the value at `path`
                                  (string? x) [{:path path, :message x}]
                                  (fn? x)     [{:path path, :message (str (x))}]
                                  ;; the mistakes in element `i` of the value at `path`
                                  (coll? x)   (schema-errors (conj path i) x))))
                 cat)
           humanized))))

(mu/defn- schema-error-string :- :string
  "A `::schema-error` as text: `{:path [:stages 0 :filters 1], :message \"oops\"}` is `stages[0].filters[1]: oops`."
  [{:keys [path message]} :- ::schema-error]
  (let [path-string (-> (str/join (map (fn [k]
                                         (if (int? k)
                                           (str "[" k "]")
                                           (str "." (u/qualified-name k))))
                                       path))
                        (str/replace #"^\." ""))]
    (cond->> message
      (seq path-string) (str path-string ": "))))

(mu/defn- check-schema
  "Throw the error that `->error` makes when `x` does not match `schema`. `what` names `x` in the message."
  [->error :- fn?
   schema  :- :keyword
   what    :- :string
   x       :- ::unchecked-map]
  (when-let [explanation (mr/explain schema x)]
    (let [errors (schema-errors (me/humanize explanation))]
      (throw (->error (str "Invalid " what ": " (str/join "; " (map schema-error-string errors)))
                      {:errors errors})))))

(mu/defn- normalize :- ::unchecked-map
  "Normalize `x` with Lib, and then throw the error that `->error` makes when `x` does not match `schema`. Lib also
  throws while it normalizes some values, for example a `:base-type` that is not a type, and that becomes the same
  kind of error. `what` names `x` in the message."
  [->error :- fn?
   schema  :- :keyword
   what    :- :string
   x       :- ::unchecked-map]
  (let [normalized (try
                     (lib.normalize/normalize schema x)
                     (catch #?(:clj Exception :cljs :default) e
                       (throw (->error (str "Invalid " what ": " (ex-message e)) {}))))]
    (check-schema ->error schema what normalized)
    normalized))

(mu/defn- decode :- ::query
  "Decode `named-query` as it arrives, for example from parsed JSON with string keys, and check its shape."
  [named-query :- ::undecoded-query]
  (normalize invalid-query ::query "query with named references" named-query))

(mu/defn- decode-metadata :- ::metadata
  "Decode barebones `metadata` as it arrives, and check its shape."
  [metadata :- ::undecoded-metadata]
  (normalize invalid-metadata ::metadata "metadata" metadata))

(mr/def ::any-stage
  "A stage before or after the pre-pass: with `[schema table]` pairs, or a regular MBQL 5 stage."
  [:or
   [:ref ::stage]
   [:ref ::lib.schema/stage]])

(mu/defn- all-stages :- [:sequential ::any-stage]
  "Every stage in `stages`, each followed by the stages of its joins, recursively."
  [stages :- [:sequential ::any-stage]]
  (mapcat (fn [stage]
            (cons stage (mapcat (comp all-stages :stages) (:joins stage))))
          stages))

(mu/defn- number-tables :- [:map-of ::table ::lib.schema.id/table]
  "A made-up Table ID for each distinct table in `named-query`, counted from 1 in the order the tables appear."
  [named-query :- ::query]
  (into {}
        (map-indexed (fn [i table]
                       [table (inc i)]))
        (distinct (keep :source-table (all-stages (:stages named-query))))))

(mr/def ::stages-with-any-table
  "Stages on their way through the pre-pass, or back: a `:source-table` is a `[schema table]` pair or a Table ID."
  [:sequential [:map [:source-table {:optional true} [:or [:ref ::table] ::lib.schema.id/table]]]])

(mu/defn- replace-tables :- ::stages-with-any-table
  "Put what `table->replacement` has for it where each `:source-table` was, in `stages` and in the stages of their
  joins: a Table ID where a `[schema table]` pair was, or the other way around."
  [stages             :- ::stages-with-any-table
   table->replacement :- [:or
                          [:map-of ::table ::lib.schema.id/table]
                          [:map-of ::lib.schema.id/table ::table]]]
  (mapv (fn [stage]
          (cond-> stage
            (:source-table stage) (update :source-table table->replacement)
            (:joins stage)        (update :joins (partial mapv #(update % :stages replace-tables table->replacement)))))
        stages))

(mu/defn- stage-without-join-stages :- [:map
                                        [:lib/type [:enum :mbql.stage/mbql :mbql.stage/native]]
                                        [:joins {:optional true} [:sequential [:map [:lib/type [:= :mbql/join]]]]]]
  "`stage` with only the clauses that are its own: the stages of its joins are other stages."
  [stage :- ::lib.schema/stage]
  (cond-> stage
    (:joins stage) (update :joins (partial mapv #(dissoc % :stages)))))

(mu/defn- check-needs-no-other-metadata
  "Throw when `query` uses something that neither the query nor barebones metadata can define. Each of these would
  otherwise fail deep inside the query processor, or compile to SQL that is not what was asked for."
  [query :- ::lib.schema/query]
  (doseq [stage (all-stages (:stages query))]
    (when-let [card-id (:source-card stage)]
      (throw (missing-metadata (str ":source-card " card-id " needs the definition of that card, and a query with"
                                    " named references does not carry it. Write the card's query out as stages.")
                               :card
                               {:card-id card-id})))
    (when-let [{tag-type :type, tag-name :name} (m/find-first (comp #{:card :snippet} :type)
                                                              (:template-tags stage))]
      (throw (missing-metadata (str "Template tag " (pr-str tag-name) " needs the definition of a " (name tag-type)
                                    ", and a query with named references does not carry it.")
                               tag-type
                               {:template-tag tag-name})))
    (match/match-one (stage-without-join-stages stage)
      [:field (_opts :guard :source-field) column]
      (throw (missing-metadata (str "Column " (pr-str column) " is implicitly joined with :source-field, which needs"
                                    " the target of the foreign key. Write the join out in :joins and refer to the"
                                    " column with a :join-alias.")
                               :foreign-key-target
                               {:clause &match}))

      [:field _opts (id :guard pos-int?)]
      (throw (missing-metadata (str "[:field {} " id "] refers to a column by ID, and a query with named references"
                                    " does not say which column that is. Name the column and give its type, for"
                                    " example [:field {:base-type :type/Integer} \"id\"].")
                               :column
                               {:clause &match}))

      [(tag :guard #{:metric :segment :measure}) _opts (id :guard pos-int?)]
      (throw (missing-metadata (str "[" tag " {} " id "] needs the definition of that " (name tag) ", and a query"
                                    " with named references does not carry it.")
                               tag
                               {:clause &match})))))

(mu/defn- ref-table-id :- [:maybe ::lib.schema.id/table]
  "The table that a name ref with options `opts` in `stage` reads from. A ref with no `:join-alias` reads from the
  `:source-table` of the stage. A ref with a `:join-alias` reads from the table of that join, when the join has one
  stage and that stage has a `:source-table`. Returns nil for a ref that reads from a previous stage, or from a join
  with more than one stage: those need no metadata."
  [stage :- ::lib.schema/stage
   opts  :- ::lib.schema.ref/field.options]
  (if-let [join-alias (:join-alias opts)]
    (when-let [{[first-stage & more] :stages} (m/find-first #(= (:alias %) join-alias) (:joins stage))]
      (when (empty? more)
        (:source-table first-stage)))
    (:source-table stage)))

(mr/def ::column-ref
  "What a name ref says about a column of a table."
  [:map
   [:table-id       ::lib.schema.id/table]
   [:name           :string]
   [:base-type      ::lib.schema.common/base-type]
   [:effective-type {:optional true} [:maybe ::lib.schema.common/base-type]]])

(mu/defn- stage-column-refs :- [:maybe [:sequential ::column-ref]]
  "The name refs in `stage` that read from a table; see [[ref-table-id]]."
  [stage :- ::lib.schema/stage]
  (match/match-many (stage-without-join-stages stage)
    [:field (opts :guard map?) (column-name :guard string?)]
    (when-let [table-id (ref-table-id stage opts)]
      (cond-> {:table-id  table-id
               :name      column-name
               :base-type (:base-type opts)}
        (:effective-type opts) (assoc :effective-type (:effective-type opts))))))

(mu/defn- named-columns :- [:sequential ::column-ref]
  "One entry for each distinct column of a table that `query` names, in the order the columns appear. Throws when two
  refs to one column disagree about its type."
  [query     :- ::lib.schema/query
   id->table :- [:map-of ::lib.schema.id/table ::table]]
  (let [refs      (mapcat stage-column-refs (all-stages (:stages query)))
        column-id (juxt :table-id :name)
        by-column (group-by column-id refs)]
    ;; eager, so that a conflict throws here and not wherever a lazy sequence happens to be realized
    (mapv (fn [[table-id column-name :as k]]
            (let [column-refs    (get by-column k)
                  base-types     (distinct (map :base-type column-refs))
                  effective-type (some :effective-type column-refs)]
              (when (next base-types)
                (throw (invalid-query (str "Column " (pr-str column-name) " of table " (pr-str (id->table table-id))
                                           " has more than one :base-type: " (str/join ", " (sort (map str base-types)))
                                           ". Every ref to a column has to give the same type.")
                                      {:table      (id->table table-id)
                                       :column     column-name
                                       :base-types (set base-types)})))
              (cond-> (first column-refs)
                effective-type (assoc :effective-type effective-type))))
          (distinct (map column-id refs)))))

(mu/defn- about-table? :- :boolean
  "Whether `entry`, a table or a field of barebones metadata, is about `table`. `table-name-key` is where the entry has
  the name of the table: `:name` in a table, `:table` in a field. An entry with no `:schema` is about the table of
  that name in every schema."
  [table-name-key      :- [:enum :name :table]
   [schema table-name] :- ::table
   entry               :- [:or ::metadata.table ::metadata.field]]
  (and (= (get entry table-name-key) table-name)
       (or (nil? (:schema entry))
           (= (:schema entry) schema))))

(mu/defn- shim-tables :- [:sequential ::lib.schema.metadata/table]
  "A table for each `[schema table]` pair of the query, with what barebones `metadata` says about that table."
  [database-id :- ::lib.schema.id/database
   table->id   :- [:map-of ::table ::lib.schema.id/table]
   metadata    :- [:maybe ::metadata]]
  (mapv (fn [[[schema table-name :as table] table-id]]
          (let [shim-table (merge {:active true}
                                  (m/find-first #(about-table? :name table %) (:tables metadata))
                                  {:lib/type :metadata/table
                                   :id       table-id
                                   :name     table-name
                                   :schema   schema
                                   :db-id    database-id})]
            (check-schema invalid-metadata
                          ::lib.schema.metadata/table
                          (str "metadata for table " (pr-str table))
                          shim-table)
            shim-table))
        (sort-by val table->id)))

(mu/defn- shim-column :- ::lib.schema.metadata/column
  "Column metadata for a column that only the query knows about."
  [{:keys [base-type effective-type], :as column-ref} :- ::column-ref]
  (assoc column-ref
         :lib/type        :metadata/column
         :effective-type  (or effective-type base-type)
         :active          true
         :visibility-type :normal))

(mu/defn- listed-columns :- [:sequential ::lib.schema.metadata/column]
  "The columns of `table` that barebones metadata lists in `fields`, as Lib column metadata. They are taken to be all
  the columns of the table. So this throws when `named`, the columns of the table that the query names, has a column
  that is not listed, or one whose `:base-type` is not the listed one. A field that lists no `:base-type` gets the one
  from the query."
  [table    :- ::table
   table-id :- ::lib.schema.id/table
   fields   :- [:sequential ::metadata.field]
   named    :- [:sequential ::column-ref]]
  (let [name->named (m/index-by :name named)
        listed?     (into #{} (map :name) fields)]
    (when-let [[column-name] (m/find-first #(> (val %) 1) (frequencies (map :name fields)))]
      (throw (invalid-metadata (str "The metadata lists column " (pr-str column-name) " of table " (pr-str table)
                                    " more than once.")
                               {:table table, :column column-name})))
    (when-let [column-name (m/find-first (complement listed?) (map :name named))]
      (throw (invalid-query (str "Column " (pr-str column-name) " is not a column of table " (pr-str table)
                                 " in the metadata, which lists: " (str/join ", " (map (comp pr-str :name) fields))
                                 ".")
                            {:table table, :column column-name, :columns (mapv :name fields)})))
    (mapv (fn [{column-name :name, :as field}]
            (let [named-column (get name->named column-name)
                  column       (->> (merge {:active true, :visibility-type :normal}
                                           (select-keys named-column [:base-type :effective-type])
                                           (dissoc field :table :schema)
                                           {:lib/type :metadata/column, :table-id table-id})
                                    (normalize invalid-metadata
                                               ::lib.schema.metadata/column
                                               (str "metadata for column " (pr-str column-name) " of table "
                                                    (pr-str table))))
                  column       (cond-> column
                                 (not (:effective-type column)) (assoc :effective-type (:base-type column)))]
              (when (and named-column
                         (not= (:base-type column) (:base-type named-column)))
                (throw (invalid-query (str "Column " (pr-str column-name) " of table " (pr-str table) " has :base-type "
                                           (:base-type column) " in the metadata, and a ref gives it "
                                           (:base-type named-column) ".")
                                      {:table      table
                                       :column     column-name
                                       :base-types #{(:base-type column) (:base-type named-column)}})))
              column))
          fields)))

(mu/defn- shim-columns :- [:sequential ::lib.schema.metadata/column]
  "The columns of every table of the query. A table whose columns barebones `metadata` lists gets those columns. Any
  other table gets the columns that the query names, and a placeholder column that stands for the rest."
  [id->table :- [:map-of ::lib.schema.id/table ::table]
   named     :- [:sequential ::column-ref]
   metadata  :- [:maybe ::metadata]]
  (let [table-id->named (group-by :table-id named)]
    (into []
          (comp (mapcat (fn [[table-id table]]
                          (let [table-named (get table-id->named table-id [])
                                fields      (filterv #(about-table? :table table %) (:fields metadata))]
                            (if (seq fields)
                              (listed-columns table table-id fields table-named)
                              (conj (mapv shim-column table-named)
                                    (shim-column {:table-id  table-id
                                                  :name      unknown-columns-name
                                                  :base-type :type/*}))))))
                (map-indexed (fn [i column]
                               (assoc column :id (inc i), :position i))))
          (sort-by key id->table))))

(mu/defn- min-and-max-known? :- :boolean
  "Whether shim `column` has the minimum and the maximum that binning needs. The query processor takes them from the
  fingerprint of the column."
  [column :- [:maybe ::lib.schema.metadata/column]]
  (let [fingerprint (get-in column [:fingerprint :type :type/Number])]
    (boolean (and (:min fingerprint) (:max fingerprint)))))

(mu/defn- check-binning
  "Throw when `query` bins a column whose minimum and maximum are not known."
  [query   :- ::lib.schema/query
   columns :- [:sequential ::lib.schema.metadata/column]]
  (let [column-id->column (m/index-by (juxt :table-id :name) columns)]
    (doseq [stage                                (all-stages (:stages query))
            [_field opts column-name :as clause] (match/match-many (stage-without-join-stages stage)
                                                   [:field (_opts :guard :binning) _column-name]
                                                   &match)]
      (when-not (min-and-max-known? (get column-id->column [(ref-table-id stage opts) column-name]))
        (throw (missing-metadata (str "Binning column " (pr-str column-name) " needs its minimum and maximum, and a"
                                      " query with named references does not carry them. Give them in the metadata,"
                                      " as the :fingerprint of the column, for example"
                                      " {:type {:type/Number {:min 0, :max 100}}}.")
                                 :column-min-max
                                 {:clause clause}))))))

(mr/def ::shim-metadata
  [:map
   [:database ::lib.schema.metadata/database]
   [:tables   [:sequential ::lib.schema.metadata/table]]
   [:columns  [:sequential ::lib.schema.metadata/column]]])

(#?(:clj p/deftype+ :cljs deftype) ^:private ShimMetadataProvider [metadata]
  lib.metadata.protocols/MetadataProvider
  (database [_this]
    (:database metadata))
  (metadatas [_this {metadata-type :lib/type, :as metadata-spec}]
    (into []
          (lib.metadata.protocols/default-spec-filter-xform metadata-spec)
          (case metadata-type
            :metadata/table  (:tables metadata)
            :metadata/column (:columns metadata)
            nil)))
  (setting [_this _setting-key]
    nil)

  #?@(:clj
      (Object
       (equals [_this another]
               (and (instance? ShimMetadataProvider another)
                    (= metadata (.metadata ^ShimMetadataProvider another))))
       (hashCode [_this]
                 (hash metadata))
       pretty/PrettyPrintable
       (pretty [_this]
               (list `->ShimMetadataProvider metadata)))
      :cljs
      (IEquiv
       (-equiv [_this another]
               (and (instance? ShimMetadataProvider another)
                    (= metadata (.-metadata ^ShimMetadataProvider another))))
       IHash
       (-hash [_this]
              (hash metadata)))))

(mu/defn- shim-metadata-provider :- ::lib.schema.metadata/metadata-provider
  [metadata :- ::shim-metadata]
  (->ShimMetadataProvider metadata))

(mu/defn named-references->query :- ::lib.schema/query
  "The pre-pass. Turn `named-query`, MBQL with named references, into a regular MBQL 5 query whose metadata provider
  holds shim metadata built from the names and types in the query:

  - one database, `database`. The query names none, so the caller says what to compile for: the `:engine`, and the
    `:features` that the driver supports;
  - one table for each distinct `[schema table]` pair;
  - one column for each distinct column name of a table, with its `:base-type`.

  `named-query` can have string keys, as parsed JSON does.

  `metadata` is optional barebones metadata, for what the query cannot carry; the docstring of this namespace has its
  shape. A table whose columns it lists gets those columns in the shim metadata, with everything it says about them.

  Throws an `ex-info` whose `:type` is one of:

  - `:metabase.lib.named-references/invalid-query` when the query is not well formed, or when it does not agree with
    `metadata` about a column. When the query does not match a schema, the `ex-data` has `:errors`, a list of
    `{:path ..., :message ...}`: each mistake, with the path to it in the query;
  - `:metabase.lib.named-references/invalid-metadata` when `metadata` is not well formed;
  - `:metabase.lib.named-references/missing-metadata` when the query needs metadata that neither it nor `metadata`
    has: the minimum and maximum of a binned column, an implicit join, a field ID, or a card, metric, segment, measure
    or snippet.

  For a table whose columns `metadata` does not list, nothing checks the names or the types of its columns, so a
  misspelled column is not an error."
  ([named-query :- ::undecoded-query
    database    :- ::lib.schema.metadata/database]
   (named-references->query named-query database nil))

  ([named-query :- ::undecoded-query
    database    :- ::lib.schema.metadata/database
    metadata    :- [:maybe ::undecoded-metadata]]
   (let [named-query (decode named-query)
         metadata    (some-> metadata decode-metadata)
         table->id   (number-tables named-query)
         id->table   (into {} (map (juxt val key)) table->id)
         query       (->> (assoc named-query
                                 :database (:id database)
                                 :stages   (replace-tables (:stages named-query) table->id))
                          (normalize invalid-query ::lib.schema/query "MBQL 5 query"))
         _           (check-needs-no-other-metadata query)
         columns     (shim-columns id->table (named-columns query id->table) metadata)]
     (check-binning query columns)
     (lib.query/query
      (shim-metadata-provider
       {:database database
        :tables   (shim-tables (:id database) table->id metadata)
        :columns  columns})
      query))))

(mu/defn query->named-references :- ::query
  "The pre-pass, backwards. Turn `query`, which [[named-references->query]] returned, into MBQL with named references
  again: each table is a `[schema table]` pair, and the database and the metadata provider that the pre-pass added are
  gone. What stays is the normalization, so this is the query as Lib understood it, in the form it was written in.
  Use it to show a query back to whoever wrote it.

  The `:lib/uuid`s that normalization added stay too. [[metabase.lib.schema.util/remove-lib-uuids]] removes them."
  [query :- ::lib.schema/query]
  (let [id->table (into {}
                        (map (juxt :id (juxt :schema :name)))
                        (lib.metadata/tables query))]
    (-> query
        (dissoc :database :lib/metadata)
        (update :stages replace-tables id->table))))

(mu/defn- unknown-columns-ref? :- :boolean
  "Whether `clause` is a ref to the placeholder column of a shim table, by ID or by name. In a later stage the name is
  the column alias from the previous stage, which has a prefix when the column comes from a join."
  [query  :- ::lib.schema/query
   clause :- vector?]
  (boolean
   (when (and (vector? clause)
              (= (first clause) :field))
     (let [[_field _opts id-or-name] clause]
       (if (string? id-or-name)
         (str/includes? id-or-name unknown-columns-name)
         (= (:name (lib.metadata/field query id-or-name)) unknown-columns-name))))))

(mu/defn- check-no-unknown-columns-refs
  "Throw when a stage of `query` still refers to a placeholder column: its SQL would name a column that does not exist."
  [query :- ::lib.schema/query]
  (doseq [stage (all-stages (:stages query))]
    (match/match-one (stage-without-join-stages (dissoc stage :lib/stage-metadata))
      (clause :guard (and (vector? clause) (unknown-columns-ref? query clause)))
      (let [[_field {:keys [join-alias]} id-or-name] clause
            table                                    (when (pos-int? id-or-name)
                                                       (lib.metadata/table query (:table-id (lib.metadata/field query id-or-name))))]
        (throw (missing-metadata (str "This query needs the list of columns of "
                                      (if table
                                        (str "table " (pr-str [(:schema table) (:name table)]))
                                        "a table")
                                      (when join-alias
                                        (str ", for join " (pr-str join-alias)))
                                      ", and a query with named references does not carry it."
                                      " List the columns to select, with :fields on the stage or on the join, or"
                                      " list the columns of the table in the metadata.")
                                 :column-list
                                 (cond-> {}
                                   table      (assoc :table [(:schema table) (:name table)])
                                   join-alias (assoc :join-alias join-alias))))))))

(mu/defn- check-select-all-returns-join-fields
  "Throw when `stage`, which is about to select everything, would lose the columns of a join. A stage on a table
  selects `*`, which returns the columns of its joins as well. A stage on a previous stage selects only the columns of
  that stage, so a join that adds columns to the stage would add none."
  [stage :- ::lib.schema/stage]
  (when-not (:source-table stage)
    (when-let [{join-alias :alias} (m/find-first (fn [{:keys [fields]}]
                                                   (or (= fields :all)
                                                       (and (sequential? fields) (seq fields))))
                                                 (:joins stage))]
      (throw (missing-metadata (str "This query needs a list of columns that a query with named references does not"
                                    " carry: a stage that follows another stage has no :fields, and join "
                                    (pr-str join-alias) " adds columns to it. List the columns to select, with"
                                    " :fields on the stage.")
                               :column-list
                               {:join-alias join-alias})))))

(mu/defn select-all-when-columns-unknown :- ::lib.schema/query
  "The fallback for a table whose list of columns is not known. Call it on a preprocessed query, before compiling it.

  The query processor gives a stage with no `:fields`, `:aggregation` or `:breakout` implicit `:fields`: every column
  of its source. For a shim table those are only the columns that the query happens to name, plus the placeholder
  column. This drops such implicit `:fields`, so that the stage compiles to `SELECT *`. A later stage that got its
  implicit `:fields` from such a stage is treated the same way.

  Throws an `ex-info` whose `:type` is `:metabase.lib.named-references/missing-metadata` when the query still needs a
  list of columns afterwards, for example for a join with `:fields :all` in a stage that has its own `:fields`.

  The stage keeps its `:expressions`, but `SELECT *` does not return them. It also returns the columns of every joined
  table, whatever the `:fields` of the join."
  [preprocessed-query :- ::lib.schema/query]
  (doto (lib.walk/walk
         preprocessed-query
         (fn [query path-type _path {:keys [fields], :as stage-or-join}]
           (when (and (sequential? fields)
                      (some #(unknown-columns-ref? query %) fields))
             (case path-type
               ;; the query processor replaced `:fields :all` with every column of the join that it knows
               :lib.walk/join
               (assoc stage-or-join :fields :all)

               :lib.walk/stage
               (when (:qp/added-implicit-fields? stage-or-join)
                 (check-select-all-returns-join-fields stage-or-join)
                 (dissoc stage-or-join :fields :qp/added-implicit-fields?))))))
    check-no-unknown-columns-refs))
