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
    column that is not listed, or with another `:base-type` than the listed one, is an error.

  The pre-pass also takes `::settings`: the settings of a Metabase instance that change what a query means, which are
  the day that a week starts on and the report timezone. They are not part of the query or of the barebones metadata."
  (:refer-clojure :exclude [every? get-in mapv select-keys some])
  (:require
   #?@(:clj
       ([potemkin :as p]
        [pretty.core :as pretty]))
   [clojure.string :as str]
   [malli.error :as me]
   [medley.core :as m]
   [metabase.lib.field.resolution :as lib.field.resolution]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.normalize :as lib.normalize]
   [metabase.lib.query :as lib.query]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.mbql-clause :as lib.schema.mbql-clause]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.ref :as lib.schema.ref]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :refer [every? get-in mapv select-keys some walk]]))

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

(defn- normalize-stage
  "Lib works out the `:lib/type` of a stage from its source, so a stage that has neither a `:source-table` nor a
  `:native` query gets none, and Lib then says that its `:lib/type` is not valid. The stage is an MBQL stage with no
  source, and with the `:lib/type` of one, that is what Lib says about it."
  [stage]
  (let [stage (lib.schema.common/normalize-map stage)]
    (cond-> stage
      (and (map? stage)
           (not (:lib/type stage))
           (not (:native stage)))
      (assoc :lib/type :mbql.stage/mbql))))

(mr/def ::stage
  "A stage of a query with named references. It differs from an MBQL 5 stage only in its `:source-table`, and Lib checks
  the other keys once the tables are IDs."
  [:map
   {:decode/normalize normalize-stage}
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

(def ^:private list-length-messages
  "Malli's two messages about a list that is too short, such as a clause with an argument too few, or that has an
  element that it cannot have at that place: one that is not valid there, or one too many. Each is reported at the
  index of an element, and these say what is wrong with that element."
  {"end of input"    "missing: the list ends before this element"
   "input remaining" "not expected at this place: it is not valid here, or the list has too many elements"})

(mu/defn- schema-error-message :- :string
  "`message`, a message of Malli or of a Lib schema, in words that say what is wrong. A Lib schema often names what it
  expects, as in \"Valid :sum clause\". Next to the path of a value that is not one, that reads as if the value were
  valid."
  [message :- :string]
  (or (get list-length-messages message)
      (when (re-find #"^[Vv]alid " message)
        (str "not a v" (subs message 1)))
      message))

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
                                  (string? x) [{:path path, :message (schema-error-message x)}]
                                  (fn? x)     [{:path path, :message (schema-error-message (str (x)))}]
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
    ;; a schema with more than one branch can report one mistake once for each branch
    (let [errors (into [] (distinct) (schema-errors (me/humanize explanation)))]
      (throw (->error (str "Invalid " what ": " (str/join "; " (map schema-error-string errors)))
                      {:errors errors})))))

(mu/defn- normalize-unchecked :- ::unchecked-map
  "Normalize `x` with Lib. Lib throws while it normalizes some values, for example a `:base-type` that is not a type,
  and that becomes the error that `->error` makes. `what` names `x` in the message."
  [->error :- fn?
   schema  :- :keyword
   what    :- :string
   x       :- ::unchecked-map]
  (try
    (lib.normalize/normalize schema x)
    (catch #?(:clj Exception :cljs :default) e
      (throw (->error (str "Invalid " what ": " (ex-message e)) {})))))

(mu/defn- normalize :- ::unchecked-map
  "Normalize `x` with Lib, and then throw the error that `->error` makes when `x` does not match `schema`. `what` names
  `x` in the message."
  [->error :- fn?
   schema  :- :keyword
   what    :- :string
   x       :- ::unchecked-map]
  (let [normalized (normalize-unchecked ->error schema what x)]
    (check-schema ->error schema what normalized)
    normalized))

(defn- known-clause?
  "Whether `x` is an MBQL clause that Lib has a schema for. It does not have to be normalized, or valid."
  [x]
  (contains? (lib.schema.mbql-clause/registered-tags) (lib.schema.common/mbql-clause-tag x)))

(mu/defn- normalize-clauses-inside-out :- ::unchecked-map
  "Normalize each clause of `query` by itself, from the innermost ones outwards. This is for the error message of a
  query that Lib normalized and that does not match the schema of MBQL 5.

  Lib normalizes a clause with a variable number of arguments, such as `:=` or `:and`, only when the whole clause is
  valid. A clause with a mistake in it stays as it was written, with everything inside it. Checked against the schema,
  it then fails on the first thing that normalization would have added, the `:lib/uuid` of its options, and the error
  does not get to the mistake. Normalized by itself, a valid clause inside it no longer looks like a mistake. With a
  `:lib/uuid` in its options, the schema gets to what is wrong with the clause.

  A native stage is left as it is. It has no clauses of its own, and its `:params` can be any list, also one that
  starts with the name of a clause."
  [query :- ::unchecked-map]
  (letfn [(normalize-clause [x]
            (if-not (known-clause? x)
              x
              (let [[tag opts & args :as clause] (try
                                                   (lib.normalize/normalize ::lib.schema.mbql-clause/clause x)
                                                   (catch #?(:clj Exception :cljs :default) _
                                                     x))]
                (if (map? opts)
                  (into [tag (lib.schema.common/normalize-options-map opts)] args)
                  clause))))
          (normalize-clauses [x]
            (if (and (map? x)
                     (= (:lib/type x) :mbql.stage/native))
              x
              ;; this `walk` does not walk the entries of a map. An entry is a vector too, and the key of a stage
              ;; can be the name of a clause, as `:aggregation` is.
              (walk normalize-clauses normalize-clause x)))]
    (normalize-clauses query)))

(mu/defn- normalize-mbql-5 :- ::lib.schema/query
  "Normalize `query`, in which the tables are IDs, with Lib, and throw when the result is not a valid MBQL 5 query."
  [query :- ::unchecked-map]
  (let [normalized (normalize-unchecked invalid-query ::lib.schema/query "MBQL 5 query" query)]
    (if-not (mr/explain ::lib.schema/query normalized)
      normalized
      ;; this throws, unless the second go at normalizing the query made it valid
      (doto (normalize-clauses-inside-out normalized)
        (->> (check-schema invalid-query ::lib.schema/query "MBQL 5 query"))))))

(defn- nil-element-paths
  "The path to each nil that is an element of a list in `x`, at any depth: a nil argument of a clause, for example.
  `path` is the path to `x`, and each path starts with it."
  [path x]
  (cond
    (map? x)        (into [] (mapcat (fn [[k v]] (nil-element-paths (conj path k) v))) x)
    (sequential? x) (into []
                          (comp (map-indexed (fn [i element]
                                               (if (nil? element)
                                                 [(conj path i)]
                                                 (nil-element-paths (conj path i) element))))
                                cat)
                          x)
    :else           []))

(defn- clause-tag
  "The tag of `x` when it is an MBQL clause, as it was written or normalized. `x` can be anything."
  [x]
  (when (and (sequential? x)
             ((some-fn keyword? string?) (first x)))
    (keyword (first x))))

(defn- map-key-name
  "What the key `k` of a map is called once Lib has normalized the map: a key can be written as a string, and in
  snake_case."
  [k]
  (if ((some-fn keyword? string?) k)
    (-> (u/qualified-name k) (str/replace "_" "-") u/lower-case-en)
    k))

(mu/defn- added-nil-paths :- [:sequential [:sequential [:or :keyword :string :int]]]
  "The path to each nil that is an element of a list in `query` and that was not written: `named-query`, of which
  `query` is the normalized form, has no nil at that place. A path is the place in `named-query` where the nil is
  missing, wherever that place is known.

  This walks the two queries together, because a nil that was written is not always at the same path in both. Lib
  gives a clause that was written with no options map an empty one, which moves the arguments of the clause up by
  one. Where Lib changes a list or a map in another way, which element is which is not known: it removes the
  duplicates from a list such as `:order-by`, and it turns the map of `:template-tags` into a list. There, this only
  compares how many nils the written one and the normalized one have. When the normalized one has more, the paths are
  those of all its nils, as they are in the normalized query."
  [named-query :- ::query
   query       :- ::lib.schema/query]
  (letfn [(more-nils [path written normalized]
            (let [paths (nil-element-paths path normalized)]
              (if (> (count paths)
                     (count (nil-element-paths path written)))
                paths
                [])))
          (written-value [written k]
            (let [k-name (map-key-name k)]
              (if-let [entry (m/find-first #(= (map-key-name (key %)) k-name) written)]
                (val entry)
                ::not-written)))
          ;; `->written-index` is where the element at an index of `normalized` is in `written`, or nil for an
          ;; element that normalization put there
          (elements [path written normalized ->written-index]
            (into []
                  (comp (map-indexed (fn [i element]
                                       (let [written-index   (->written-index i)
                                             written-element (if written-index
                                                               (nth written written-index ::not-written)
                                                               ::not-written)
                                             element-path    (conj path (or written-index i))]
                                         (cond
                                           (some? element)        (added element-path written-element element)
                                           (nil? written-element) []
                                           :else                  [element-path]))))
                        cat)
                  normalized))
          (added [path written normalized]
            (cond
              (and (map? normalized) (map? written))
              (into []
                    (mapcat (fn [[k v]]
                              (added (conj path k) (written-value written k) v)))
                    normalized)

              (not (and (sequential? normalized) (sequential? written)))
              (more-nils path written normalized)

              ;; a clause. Lib leaves the second element alone when it is a map or nil, and puts an options map in
              ;; front of it otherwise: see [[lib.schema.mbql-clause/normalize-clause]]
              (and (map? (second normalized))
                   (clause-tag normalized)
                   (= (clause-tag written) (clause-tag normalized)))
              (let [options-added? (not ((some-fn map? nil?) (second written)))]
                (cond
                  (> (cond-> (count written) options-added? inc)
                     (count normalized))
                  (more-nils path written normalized)

                  options-added?
                  (elements path written normalized (fn [i]
                                                      (cond
                                                        (zero? i) 0
                                                        (> i 1)   (dec i))))

                  :else
                  (elements path written normalized identity)))

              (= (count written) (count normalized))
              (elements path written normalized identity)

              :else
              (more-nils path written normalized)))]
    (added [] named-query query)))

(mu/defn- check-no-added-nils
  "Throw when `query`, which is `named-query` normalized, has a nil argument that `named-query` does not have.

  Lib's normalization puts a nil where a clause with a fixed number of arguments has one too few, and where an
  argument is a list that is not an MBQL clause. A nil is a valid argument, so the result matches the schema of
  MBQL 5: `[:sum {}]` becomes `[:sum {} nil]`, the sum of nothing. The query was not well formed as it was written,
  and this says so. The error lists the nils that normalization added, and not a nil that was written:
  [[added-nil-paths]] tells them apart."
  [named-query :- ::query
   query       :- ::lib.schema/query]
  (when-let [paths (seq (added-nil-paths named-query query))]
    (let [errors (mapv (fn [path]
                         {:path    path
                          :message "this is missing, or it is not a value that MBQL has: Lib read it as null"})
                       paths)]
      (throw (invalid-query (str "Invalid MBQL 5 query: " (str/join "; " (map schema-error-string errors)))
                            {:errors errors})))))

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
    ;; Lib drops a `:dimension` that is a name ref when it normalizes the tag, so by now the tag names no column
    (when-let [{tag-name :name} (m/find-first (comp #{:dimension :temporal-unit} :type)
                                              (:template-tags stage))]
      (throw (missing-metadata (str "Template tag " (pr-str tag-name) " filters on a column, and it can only name the"
                                    " column by ID. A query with named references does not say which column that"
                                    " is.")
                               :column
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

(mu/defn- join-aliases :- [:sequential :string]
  "The aliases of the joins of `stage`, and of the joins inside them."
  [stage :- ::lib.schema/stage]
  (mapcat (fn [join]
            (cons (:alias join) (mapcat join-aliases (:stages join))))
          (:joins stage)))

(mu/defn- check-join-aliases
  "Throw when the `:conditions` of a join in `stages` refer to a column of a join that does not exist. Lib rejects such
  a `:join-alias` in the other clauses of a stage. In a join condition it reads the column from the source of the
  stage instead, so a mistyped alias would compile to a condition on another column. As in Lib, a ref can name a join
  of its own stage or of a stage before it."
  [stages :- [:sequential ::lib.schema/stage]]
  (reduce (fn [known-aliases stage]
            (let [known-aliases (into known-aliases (join-aliases stage))]
              (doseq [join (:joins stage)]
                (check-join-aliases (:stages join))
                (match/match-one (:conditions join)
                  [:field
                   {:join-alias (join-alias :guard (and join-alias (not (contains? known-aliases join-alias))))}
                   _id-or-name]
                  (throw (invalid-query (str "Join " (pr-str (:alias join)) " refers to a column of join "
                                             (pr-str join-alias) " in its :conditions, and the query has no join with"
                                             " that alias. Its joins are: "
                                             (str/join ", " (map pr-str (sort known-aliases))) ".")
                                        {:join-alias join-alias, :clause &match}))))
              known-aliases))
          #{}
          stages))

(mu/defn- ref-table-id :- [:maybe ::lib.schema.id/table]
  "The table that a name ref to `column-name` with options `opts` in `stage` reads from. A ref with no `:join-alias`
  reads from the `:source-table` of the stage. A ref with a `:join-alias` reads from the table of that join, when the
  join has one stage, that stage has a `:source-table`, and the stage does not make the column itself: it has no
  `:aggregation` or `:breakout`, and no expression of that name. Returns nil for any other ref: it reads from a stage,
  and names a column that the stage returns."
  [stage       :- ::lib.schema/stage
   opts        :- ::lib.schema.ref/field.options
   column-name :- :string]
  (if-let [join-alias (:join-alias opts)]
    (when-let [{[first-stage & more] :stages} (m/find-first #(= (:alias %) join-alias) (:joins stage))]
      (when-not (or (seq more)
                    (:aggregation first-stage)
                    (:breakout first-stage)
                    (some #(= (lib.util/expression-name %) column-name) (:expressions first-stage)))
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
    (when-let [table-id (ref-table-id stage opts column-name)]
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
  "Whether `column` has the minimum and the maximum that binning needs. The query processor takes them from the
  fingerprint of the column."
  [column :- [:maybe ::lib.schema.metadata/column]]
  (let [fingerprint (get-in column [:fingerprint :type :type/Number])]
    (boolean (and (:min fingerprint) (:max fingerprint)))))

(mu/defn- check-binning
  "Throw when `query`, which has its shim metadata, bins a column whose minimum and maximum are not known. The query
  processor takes them from the column that Lib finds for the ref, and so does this: the ref can read from a table, or
  from a stage that returns a column of a table."
  [query :- ::lib.schema/query]
  (lib.walk/walk-stages
   query
   (fn [_query path stage]
     (doseq [[_field _opts column-name :as clause] (match/match-many (stage-without-join-stages stage)
                                                     [:field (_opts :guard :binning) _column-name]
                                                     &match)]
       (when-not (min-and-max-known? (lib.walk/apply-f-for-stage-at-path
                                      lib.field.resolution/resolve-field-ref query path clause))
         (throw (missing-metadata (str "Binning column " (pr-str column-name) " needs its minimum and maximum, and a"
                                       " query with named references does not carry them. Give them in the metadata,"
                                       " as the :fingerprint of the column, for example"
                                       " {:type {:type/Number {:min 0, :max 100}}}.")
                                  :column-min-max
                                  {:clause clause}))))
     nil)))

(mr/def ::shim-metadata
  [:map
   [:database ::lib.schema.metadata/database]
   [:tables   [:sequential ::lib.schema.metadata/table]]
   [:columns  [:sequential ::lib.schema.metadata/column]]])

(mr/def ::settings
  "The settings of the Metabase instance that a query with named references is compiled for, which the query does not
  carry. Whoever calls the pre-pass gives them, and the shim metadata provider answers Lib and the query processor
  with them:

  - `:start-of-week`, the day that a week starts on. Without it Lib takes Sunday, which is what a Metabase with the
    default settings has.

  - `:report-timezone`, the ID of the timezone that results are reported in, such as `\"America/New_York\"`."
  [:map
   {:closed true}
   [:start-of-week   {:optional true} [:enum :monday :tuesday :wednesday :thursday :friday :saturday :sunday]]
   [:report-timezone {:optional true} [:maybe ::lib.schema.common/non-blank-string]]])

(def ^:private default-settings
  "The settings that Lib reads to bin a column with the `:default` strategy, with the values that a Metabase with the
  default settings has. The shim metadata provider always answers with these."
  {:breakout-bins-num  8
   :breakout-bin-width 10.0})

(#?(:clj p/deftype+ :cljs deftype) ^:private ShimMetadataProvider [metadata settings]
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
  (setting [_this setting-key]
    (get settings setting-key))

  #?@(:clj
      (Object
       (equals [_this another]
               (and (instance? ShimMetadataProvider another)
                    (= metadata (.metadata ^ShimMetadataProvider another))
                    (= settings (.settings ^ShimMetadataProvider another))))
       (hashCode [_this]
                 (hash [metadata settings]))
       pretty/PrettyPrintable
       (pretty [_this]
               (list `->ShimMetadataProvider metadata settings)))
      :cljs
      (IEquiv
       (-equiv [_this another]
               (and (instance? ShimMetadataProvider another)
                    (= metadata (.-metadata ^ShimMetadataProvider another))
                    (= settings (.-settings ^ShimMetadataProvider another))))
       IHash
       (-hash [_this]
              (hash [metadata settings])))))

(mu/defn- shim-metadata-provider :- ::lib.schema.metadata/metadata-provider
  [metadata :- ::shim-metadata
   settings :- [:maybe ::settings]]
  (->ShimMetadataProvider metadata (merge default-settings settings)))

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

  `settings` are optional `::settings`: the start of the week and the report timezone of the Metabase instance that
  the query is compiled for. The metadata provider of the result answers [[metabase.lib.metadata/setting]] with them.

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
   (named-references->query named-query database metadata nil))

  ([named-query :- ::undecoded-query
    database    :- ::lib.schema.metadata/database
    metadata    :- [:maybe ::undecoded-metadata]
    settings    :- [:maybe ::settings]]
   (let [named-query (decode named-query)
         metadata    (some-> metadata decode-metadata)
         table->id   (number-tables named-query)
         id->table   (into {} (map (juxt val key)) table->id)
         query       (normalize-mbql-5 (assoc named-query
                                              :database (:id database)
                                              :stages   (replace-tables (:stages named-query) table->id)))
         _           (check-no-added-nils named-query query)
         _           (check-needs-no-other-metadata query)
         _           (check-join-aliases (:stages query))
         columns     (shim-columns id->table (named-columns query id->table) metadata)]
     (doto (lib.query/query
            (shim-metadata-provider
             {:database database
              :tables   (shim-tables (:id database) table->id metadata)
              :columns  columns}
             settings)
            query)
       check-binning))))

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
  "Whether `clause` is a ref to the placeholder column of a shim table: by ID, or by name in a stage that reads from a
  stage that selects everything. The placeholder of a join has the alias of the join in front of its name in the next
  stage, and that name is not matched: [[check-select-all-is-read-by-name]] rejects a query that would have one."
  [query  :- ::lib.schema/query
   clause :- vector?]
  (boolean
   (when (and (vector? clause)
              (= (first clause) :field))
     (let [[_field _opts id-or-name] clause]
       (if (string? id-or-name)
         (= id-or-name unknown-columns-name)
         (= (:name (lib.metadata/field query id-or-name)) unknown-columns-name))))))

(mu/defn- list-fields-advice :- :string
  "The last sentence of an error about `stage`, which needs a list of columns: how to give one."
  [stage :- ::lib.schema/stage]
  (str "List the columns to select, with :fields on the stage"
       (when-let [{join-alias :alias} (m/find-first #(= (:fields %) :all) (:joins stage))]
         (str " and, in place of :fields :all, on join " (pr-str join-alias)))
       ", or list the columns of the tables in the metadata."))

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
                                      ", and a query with named references does not carry it. "
                                      (if join-alias
                                        (str "List the columns of the join to select, with :fields on the join in"
                                             " place of :fields :all")
                                        "List the columns to select, with :fields on the stage")
                                      ", or list the columns of the table in the metadata.")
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
                                    (pr-str join-alias) " adds columns to it. " (list-fields-advice stage))
                               :column-list
                               {:join-alias join-alias})))))

(mu/defn- check-select-all-is-read-by-name
  "Throw when a stage would read, by name, a column that `stage` does not return under that name, or that Lib would take
  from somewhere else. `stage` is the stage at `path` in `query`, and it is about to select everything.

  - A `stage` on a table that has joins has to be the last stage of the query. Its `SELECT *` returns the columns of a
    join under their own names, so two of its columns can have one name. A stage that reads from it would use the
    names that Lib gives the columns of a join, with the alias of the join in front, and `SELECT *` returns no column
    with such a name. A `stage` on a previous stage selects only the columns of that stage, so this is not about it.

  - Lib does not know the columns of `stage`. When the next stage has joins, Lib reads a name that it does not find in
    `stage` from a join that has a column of that name, and not from `stage`."
  [query :- ::lib.schema/query
   path  :- ::lib.walk/path
   stage :- ::lib.schema/stage]
  (let [next-path      (conj (pop path) (inc (peek path)))
        next-stage     (get-in query next-path)
        ;; the path of a stage of the query is `[:stages n]`, and a longer one is the path of a stage of a join
        stage-of-join? (> (count path) 2)]
    (when-let [{join-alias :alias} (first (:joins stage))]
      (when (and (:source-table stage)
                 (or next-stage stage-of-join?))
        (throw (missing-metadata (str "This query needs a list of columns that a query with named references does not"
                                      " carry: a stage with joins has no :fields, so it selects every column, and"
                                      " another stage reads from it. SELECT * returns the columns of join "
                                      (pr-str join-alias) " under their own names, and not under the names that a ref"
                                      " to them from another stage has. " (list-fields-advice stage))
                                 :column-list
                                 {:join-alias join-alias}))))
    (when (seq (:joins next-stage))
      (doseq [[_field _opts column-name :as clause] (match/match-many (stage-without-join-stages
                                                                       (dissoc next-stage :lib/stage-metadata))
                                                      [:field
                                                       (opts :guard (not (:join-alias opts)))
                                                       (_column-name :guard string?)]
                                                      &match)]
        (let [{join-alias :lib/join-alias, :as column} (lib.walk/apply-f-for-stage-at-path
                                                        lib.field.resolution/resolve-field-ref query next-path clause)]
          (when (= (:lib/source column) :source/joins)
            (throw (missing-metadata (str "Column " (pr-str column-name) " has no :join-alias, so it names a column of"
                                          " the previous stage. The columns of that stage are not known, because it"
                                          " has no :fields, and join " (pr-str join-alias) " has a column of that"
                                          " name, so the SQL would read the column of the join. List the columns of"
                                          " the previous stage, with :fields, or list the columns of its table in the"
                                          " metadata.")
                                     :column-list
                                     {:column column-name, :join-alias join-alias, :clause clause}))))))))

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
         (fn [query path-type path {:keys [fields], :as stage-or-join}]
           (when (and (sequential? fields)
                      (some #(unknown-columns-ref? query %) fields))
             (case path-type
               ;; the query processor replaced `:fields :all` with every column of the join that it knows
               :lib.walk/join
               (assoc stage-or-join :fields :all)

               :lib.walk/stage
               (when (:qp/added-implicit-fields? stage-or-join)
                 (check-select-all-returns-join-fields stage-or-join)
                 (check-select-all-is-read-by-name query path stage-or-join)
                 (dissoc stage-or-join :fields :qp/added-implicit-fields?))))))
    check-no-unknown-columns-refs))
