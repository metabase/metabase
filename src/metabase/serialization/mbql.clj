(ns metabase.serialization.mbql
  "Export and import of queries, and of the clauses and template tags outside them, in bulk.

  On export, Database, Table, Field and content ids become references; on import, the references become this
  instance's ids. [[walk-export-query-refs]] and [[walk-import-query-refs]] only swap references; [[walk-export]] and
  [[walk-import]] add what serialization needs around that: queries prepared for serialization with only the
  `:lib/uuid`s that other parts of the query point at kept, and imported queries normalized, validated, and converted from
  legacy MBQL. Card template tags embed card ids in their names, so both directions rename them too.

  The private `walk-` functions know where each form holds references and look nowhere else, so a literal or a name
  that happens to look like MBQL stays as it is. Each takes a `walker`, a map of:

  - `:swap`, a fn of a model and an id or a reference of a row of it, or anything else that takes its place, like the
    name of a column, which it returns unchanged;
  - `:clause`, a fn applied to each clause before its arguments are walked."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.legacy-mbql.schema :as mbql.s]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.resolve :as resolve]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.humanize :as mu.humanize]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn serialized-query-source-table
  "The reference of the table `serialized-query`, an exported MBQL query, is based on."
  [serialized-query]
  (mu/disable-enforcement
    (lib/primary-source-table-id serialized-query)))

(defn entity-id?
  "Whether `x` is an entity id, a 21-character NanoID."
  [x]
  (boolean (and (string? x) (re-matches #"^[A-Za-z0-9_-]{21}$" x))))

(defn- content-ref?
  "Whether `x` refers to a card, metric, segment, or measure for `visit`: an entity id, or a bare numeric id when its
  walk has `:numeric-ids-allowed?`. A numeric id still goes through the store, which on agent paths checks that the
  caller can read it, so every content reference must take this predicate rather than [[entity-id?]] alone. Snippets
  are referred to by entity id only, since no agent store resolves them."
  [visit x]
  (or (entity-id? x)
      (and (pos-int? x) (boolean (:numeric-ids-allowed? (resolve/options visit))))))

;;; --------------------------------------------------- Walking MBQL ------------------------------------------------

(def ^:private ref-tag->model
  {:field :model/Field, :field-id :model/Field, :metric :model/Card, :segment :model/Segment, :measure :model/Measure})

(defn- clause?
  "Whether `x`, found where a form can hold a clause, is one."
  [x]
  (and (vector? x) (or (keyword? (first x)) (string? (first x)))))

(defn- swap-keys
  "`m` with the value of each key of `key->model` that it has replaced by what `swap` returns for it."
  [swap key->model m]
  (reduce-kv (fn [m k model] (m/update-existing m k #(swap model %))) m key->model))

(defn- walk-maps
  "`x`, a list of maps, with each replaced by what `f` returns for it. What isn't a list or a map, as in a file that its
  schema rejects, stays as it is."
  [f x]
  (cond->> x (sequential? x) (mapv #(cond-> % (map? %) f))))

(defn- walk-clause
  "`x` with the references in it swapped when it is a clause, in either version of MBQL. An argument of a clause is a
  clause, a map of options, the pairs of clauses of a `:case`, or a literal."
  [{:keys [swap clause] :as walker} x]
  (if-not (clause? x)
    x
    (let [walk-options #(-> (swap-keys swap {:source-field :model/Field} %)
                            (m/update-existing :default (partial walk-clause walker)))
          walk-arg     #(cond-> % (map? %) walk-options (clause? %) (->> (walk-clause walker)))
          walk-ref     (fn [model [tag a b :as clause]]
                         (cond
                           (= 2 (count clause)) [tag (swap model a)]
                           (map? a)             [tag (walk-options a) (swap model b)]
                           :else                [tag (swap model a) (walk-arg b)]))
          walk-pairs   (partial mapv #(cond->> % (vector? %) (mapv walk-arg)))
          [tag :as x]  (clause x)]
      (case (keyword tag)
        (:field :field-id :metric :segment :measure)   (walk-ref (ref-tag->model (keyword tag)) x)
        (:aggregation :expression :template-tag)       (mapv #(cond-> % (map? %) walk-options) x)
        :value                                         (cond-> x (map? (second x)) (update 1 walk-options))
        (:case :if)                                    (mapv #(cond-> (walk-arg %)
                                                                (and (vector? %) (not (clause? %))) walk-pairs)
                                                             x)
        (mapv walk-arg x)))))

(defn- walk-clauses
  "`x`, the clauses a key of a query holds: a list, a map from name to clause, or a single clause in old queries."
  [walker x]
  (cond
    (map? x)        (update-vals x (partial walk-clause walker))
    (clause? x)     (walk-clause walker x)
    (sequential? x) (mapv (partial walk-clause walker) x)
    :else           x))

(defn- update-existing-keys
  "`m` with `f` applied to the value of each of `ks` that it has."
  [m ks f]
  (reduce #(m/update-existing %1 %2 f) m ks))

(defn- walk-template-tag
  [{:keys [swap] :as walker} tag]
  (-> (swap-keys swap
                 {:card-id    :model/Card
                  :database   :model/Database
                  :field-id   :model/Field
                  :snippet-id :model/NativeQuerySnippet
                  :table-id   :model/Table}
                 tag)
      (m/update-existing :dimension (partial walk-clause walker))
      (m/update-existing :source-filters (partial walk-maps (partial swap-keys swap {:field-id :model/Field})))))

(defn- walk-template-tags
  "The template `tags` of a query or a snippet: a map from name to tag, or a list of them."
  [walker tags]
  (if (map? tags)
    (update-vals tags #(cond->> % (map? %) (walk-template-tag walker)))
    (walk-maps (partial walk-template-tag walker) tags)))

(defn- walk-stage
  "A `stage` of an MBQL 5 query."
  [{:keys [swap] :as walker} stage]
  (-> (swap-keys swap {:source-card :model/Card, :source-table :model/Table} stage)
      (update-existing-keys [:aggregation :breakout :expressions :fields :filters :order-by] (partial walk-clauses walker))
      (m/update-existing :template-tags (partial walk-template-tags walker))
      (m/update-existing :joins (partial walk-maps
                                         #(-> (swap-keys swap {:fk-field-id :model/Field} %)
                                              (m/update-existing :stages (partial walk-maps (partial walk-stage walker)))
                                              (update-existing-keys [:condition :conditions :fields]
                                                                    (partial walk-clauses walker)))))))

(defn- walk-legacy-inner-query
  "The `:query` of a legacy MBQL query, or one of its source queries."
  [{:keys [swap] :as walker} inner-query]
  (let [walk-source #(-> (swap-keys swap {:source-table :model/Table} %)
                         (m/update-existing :source-query (fn [query]
                                                            (cond->> query (map? query) (walk-legacy-inner-query walker)))))]
    (-> (walk-source inner-query)
        (update-existing-keys [:aggregation :breakout :expressions :fields :filter :order-by]
                              (partial walk-clauses walker))
        (m/update-existing :template-tags (partial walk-template-tags walker))
        (m/update-existing :joins (partial walk-maps
                                           #(-> (swap-keys swap {:fk-field-id :model/Field} (walk-source %))
                                                (update-existing-keys [:condition :fields] (partial walk-clauses walker))))))))

(defn- walk-query
  "`query`, an MBQL 5 query or, in an older export, a legacy one."
  [{:keys [swap] :as walker} query]
  (if-not (map? query)
    query
    (let [{:keys [native] inner-query :query} query]
      (cond-> (swap-keys swap {:database :model/Database} query)
        (:stages query)    (update :stages (partial walk-maps (partial walk-stage walker)))
        (map? inner-query) (update :query (partial walk-legacy-inner-query walker))
        (map? native)      (update :native m/update-existing :template-tags (partial walk-template-tags walker))))))

;;; ------------------------------------------------- Swapping references --------------------------------------------

(mu/defn mbql-clause-tag :- [:maybe [:enum :field :field-id :dimension :metric :segment :measure]]
  "The tag of `form` when it is an MBQL entity reference clause, else nil."
  [form :- :metabase.util.malli/value]
  (when (and (vector? form)
             (#{:field :field-id :dimension :metric :segment :measure} (keyword (first form))))
    (keyword (first form))))

(mr/def ::field-ref
  "MBQL 5 or legacy `:field` clause. Registered under a keyword so [[lib/normalize]] reuses one cached coercer; an
  inline literal with a fresh dispatch fn misses the registry cache on every call."
  [:multi
   {:dispatch #(and (vector? %)
                    (map? (second %)))}
   [true  :mbql.clause/field]
   [false ::mbql.s/field]])

(mr/def ::mbql-3-field-id-ref
  "Ultra-legacy MBQL 3 `:field-id` ref, which (allegedly) can show up in viz settings."
  [:tuple
   [:= {:decode/normalize lib.schema.common/normalize-keyword} :field-id]
   pos-int?])

(defn normalize-mbql-ref
  "`mbql`, an MBQL entity reference clause, normalized by the schema of its tag."
  [mbql]
  (let [schema (case (mbql-clause-tag mbql)
                 :field-id  ::mbql-3-field-id-ref
                 :field     ::field-ref
                 :dimension ::lib.schema.parameter/dimension
                 :metric    :mbql.clause/metric
                 :segment   :mbql.clause/segment
                 :measure   :mbql.clause/measure
                 nil)]
    (cond->> mbql
      schema (lib/normalize schema mbql))))

(defn- export-walker
  "The walker that replaces the database ids in a form with what `visit` returns for them."
  [visit]
  {:clause normalize-mbql-ref
   :swap   (fn [model x]
             (cond
               (and (= model :model/Database)
                    (= x lib.schema.id/saved-questions-virtual-database-id)) "database/__virtual"
               (pos-int? x)                                                  (visit model x)
               :else                                                         x))})

(defn- import-walker
  "The walker that replaces the references in a form with what `visit` returns for them. The source table of a legacy
  query in an older export may be the entity id of a card."
  [visit]
  {:clause (fn [[tag field-ref :as clause]]
             (if (and (#{:field :field-id} (keyword tag)) (= 2 (count clause)) (vector? field-ref))
               [:field field-ref nil]
               clause))
   :swap   (fn [model x]
             (case model
               :model/Database           (cond
                                           (= x "database/__virtual") lib.schema.id/saved-questions-virtual-database-id
                                           (string? x)                (visit model x)
                                           :else                      x)
               :model/Field              (cond->> x (vector? x) (visit model))
               :model/Table              (cond
                                           (vector? x)    (visit model x)
                                           (entity-id? x) (str "card__" (visit :model/Card x))
                                           :else          x)
               :model/NativeQuerySnippet (cond->> x (entity-id? x) (visit model))
               (cond->> x (content-ref? visit x) (visit model))))})

(defn walk-export-query-refs
  "`query` with the Database, Table, Field and content ids in it replaced by what `visit` returns for them (see
  [[resolve/walk-in-bulk]])."
  [visit query]
  (walk-query (export-walker visit) query))

(defn walk-import-query-refs
  "`query`, an exported query, with the references in it replaced by what `visit` returns for them (see
  [[resolve/walk-in-bulk]])."
  [visit query]
  (walk-query (import-walker visit) query))

(defn walk-export-template-tags
  "The template `tags` of a query or a snippet with the ids in them replaced by what `visit` returns for them."
  [visit tags]
  (walk-template-tags (export-walker visit) tags))

(defn walk-import-template-tags
  "The exported template `tags` with the references in them replaced by what `visit` returns for them."
  [visit tags]
  (walk-template-tags (import-walker visit) tags))

(defn- without-uuid
  "The `clause` without the `:lib/uuid` of its options."
  [[_tag options :as clause]]
  (cond-> clause
    (map? options) (update 1 dissoc :lib/uuid)))

(defn walk-export-clause
  "`clause`, an MBQL clause outside a query, like the target of a parameter, with the ids in it replaced by what
  `visit` returns for them, without `:lib/uuid`s; anything else unchanged."
  [visit clause]
  (walk-clause (update (export-walker visit) :clause #(comp without-uuid %)) clause))

(defn walk-import-clause
  "`clause`, an exported MBQL clause outside a query, with the references in it replaced by what `visit` returns for
  them, normalized; anything else unchanged."
  [visit clause]
  (cond-> (walk-clause (import-walker visit) clause)
    (not (resolve/collecting? visit)) normalize-mbql-ref))

(defn- column-ref?
  "Whether `x`, what a setting refers to a column by, is an MBQL reference to a Field rather than the name of a column."
  [x]
  (and (clause? x)
       (contains? #{:field :field-id :fk-> :field-literal :joined-field :datetime-field} (keyword (first x)))))

(defn walk-export-column-ref
  "`x`, what a setting refers to a column by, with the Field ids in it replaced by what `visit` returns for them when it
  is a reference; a name stays as it is."
  [visit x]
  (cond->> x (column-ref? x) (walk-export-clause visit)))

(defn walk-import-column-ref
  "`x`, what an exported setting refers to a column by, with the Field references in it replaced by what `visit` returns
  for them when it is a reference; a name stays as it is."
  [visit x]
  (cond->> x (column-ref? x) (walk-import-clause visit)))

;;; ----------------------------------------------- Serialization of queries -------------------------------------------

(defn- mbql-query?
  "Whether `x` is an MBQL 5 query."
  [x]
  (and (map? x) (= :mbql/query (:lib/type x))))

(defn- required-lib-uuids
  "The `:lib/uuid`s that the `:aggregation` refs and the pivots of `query` point at."
  [query]
  (let [uuids (volatile! #{})]
    (walk-query {:swap   (fn [_model x] x)
                 :clause (fn [[tag _options uuid :as clause]]
                           (when (= :aggregation tag)
                             (vswap! uuids conj uuid))
                           clause)}
                query)
    (into @uuids (mapcat (fn [{{:keys [rows columns]} :pivot}] (concat rows columns))) (:stages query))))

(defn- strip-lib-uuids
  "`query` without the `:lib/uuid`s of its clauses, except the `required` ones."
  [required query]
  (walk-query {:swap   (fn [_model x] x)
               :clause (fn [[_tag options :as clause]]
                         (cond-> clause
                           (not (contains? required (:lib/uuid options))) without-uuid))}
              query))

(defn card-entity-id
  "What `visit` returns for the entity id of the Card with `card-id`, or nil when there is no such Card."
  [visit card-id]
  (resolve/found-or-nil #(visit :model/Card card-id)))

(defn recording-card-entity-ids
  "`[visit' card-id->entity-id]`: `visit'` visits like `visit` and records the Card ids it resolves, and
  `card-id->entity-id` returns the entity id that a recorded Card id was resolved from."
  [visit]
  (let [card-eids (volatile! {})]
    [(with-meta (fn [model x]
                  (let [v (visit model x)]
                    (when (and (= :model/Card model) (some? v))
                      (vswap! card-eids assoc v x))
                    v))
                (meta visit))
     #(get @card-eids %)]))

(defn card-template-tag-export-rename
  "The exported name of a card template tag whose `#<id>-slug` name embeds a local card id: the id swapped for the
  entity id of the tag's card, which `card-id->entity-id` returns, and the slug kept verbatim. Nil when the name doesn't
  embed an id."
  [card-id->entity-id {tag-type :type, :keys [card-id], tag-name :name}]
  (when (and (= tag-type :card) (pos-int? card-id) (string? tag-name))
    (when-let [[_ _embedded-id suffix] (re-matches #"#(\d+)(-.*)?" tag-name)]
      (when-let [card-eid (card-id->entity-id card-id)]
        (str "#" card-eid suffix)))))

(defn card-template-tag-import-rename
  "The imported name of a card template tag whose name embeds the entity id of its already imported `:card-id`, which
  `card-id->entity-id` returns, a different local id, or another entity id: the embedded value swapped for the id, and
  the slug kept verbatim. Nil when they already agree or the name doesn't embed an id."
  [card-id->entity-id {tag-type :type, :keys [card-id], tag-name :name}]
  (when (and (= tag-type :card) (pos-int? card-id) (string? tag-name))
    (let [entity-id-prefix (some->> (card-id->entity-id card-id) (str "#"))
          entity-id-suffix (when (and entity-id-prefix (str/starts-with? tag-name entity-id-prefix))
                             (subs tag-name (count entity-id-prefix)))]
      (if (and entity-id-suffix (or (= "" entity-id-suffix) (str/starts-with? entity-id-suffix "-")))
        (str "#" card-id entity-id-suffix)
        (if-let [[_ embedded-id suffix] (re-matches #"#(\d+)(-.*)?" tag-name)]
          (when (not= (parse-long embedded-id) card-id)
            (str "#" card-id suffix))
          (when-let [[_ suffix] (re-matches #"#[A-Za-z0-9_-]{21}(-.*)?" tag-name)]
            (str "#" card-id suffix)))))))

(defn card-template-tag-renames
  "The `{old-name new-name}` map of the `tags` that `rename`, a fn of one tag, gives a new name."
  [rename tags]
  (into {}
        (keep (fn [{tag-name :name, :as tag}]
                (some->> (rename tag) (vector tag-name))))
        tags))

(defn- rename-card-template-tags
  "`query` with its template tags, and the `{{#id-slug}}` refs in its native text, renamed by `rename`."
  [query rename]
  (lib/replace-template-tag-names query (card-template-tag-renames rename (lib/all-template-tags query))))

(defn walk-export
  "`query`, a query of a database row, prepared for serialization, its ids replaced by what `visit` returns for their
  references, and only the `:lib/uuid`s that other parts of the query point at kept."
  [visit query]
  (when query
    (let [query (-> (dissoc query :lib/metadata)
                    (cond-> (mbql-query? query) (rename-card-template-tags (partial card-template-tag-export-rename
                                                                                    (partial card-entity-id visit))))
                    (cond-> (mbql-query? query) lib/prepare-for-serialization))]
      (strip-lib-uuids (required-lib-uuids query) (walk-export-query-refs visit query)))))

(defn- validate-imported-query
  "`query`, throwing when it is an MBQL 5 query that this instance's query schema rejects; a legacy query passes. The
  message names two causes, since `mu/defn` is not instrumented in prod and an app DB can hold MBQL that the QP
  tolerates but this schema rejects."
  [query]
  (when (and (mbql-query? query)
             (not (mr/validate ::lib.schema/query query)))
    (throw (serialization.error/schema-error
            (str "Refusing to import a query that does not match this Metabase's query schema. It was "
                 "either exported by a newer Metabase whose query shape this version cannot represent, "
                 "or stored by an instance that never validated it.")
            (mu.humanize/humanize (mr/explain ::lib.schema/query query)))))
  query)

(defn- normalize-imported
  "`query` normalized into this instance's representation, or unchanged when it doesn't normalize."
  [query]
  (try
    (lib/normalize query)
    (catch Throwable e
      (log/warnf "Error normalizing imported MBQL: %s" (ex-message e))
      query)))

(defn- legacy-query->mbql5
  "`x` converted to MBQL 5 when it is a legacy MBQL query, or unchanged when it isn't one or doesn't convert. Export
  writes every Field id as a reference, so a raw integer left in an imported query is a literal, which converting
  with `{:legacy-int-field-ids? false}` keeps."
  [x]
  (if (and (map? x) (= (lib/normalized-query-type x) :query))
    (try
      (binding [lib.schema.expression/*suppress-expression-type-check?* true]
        (lib/->mbql5 (lib/normalize :metabase.legacy-mbql.schema/Query x {:legacy-int-field-ids? false})))
      (catch Throwable e
        (log/warnf "Error converting imported legacy MBQL query: %s" (ex-message e))
        x))
    x))

(defn walk-import
  "`query`, an exported query, with its references replaced by what `visit` returns for them, normalized, its card
  template tags renamed after the imported card ids, and a legacy query converted to MBQL 5. Throws when it doesn't
  match this instance's query schema, unless the walk has `:skip-schema-validation?`."
  [visit query]
  (if (resolve/collecting? visit)
    (walk-import-query-refs visit query)
    (let [[visit' card-id->entity-id] (recording-card-entity-ids visit)]
      (some->> (walk-import-query-refs visit' query)
               normalize-imported
               (#(cond-> % (not (:skip-schema-validation? (resolve/options visit))) validate-imported-query))
               (#(cond-> % (mbql-query? %) (rename-card-template-tags (partial card-template-tag-import-rename
                                                                               card-id->entity-id))))
               legacy-query->mbql5))))

(defn export-mbql
  "Each of `xs`, queries, exported by [[walk-export]] with the database ids of all of them resolved in
  `store` at once."
  [store xs]
  (resolve/export-in-bulk store xs walk-export))

(defn import-mbql
  "Each of `xs`, exported queries, imported by [[walk-import]] with the references of all of them
  resolved in `store` with `opts` at once."
  [store xs opts]
  (resolve/import-in-bulk store xs opts walk-import))

(def mbql-transform
  "A spec transform of forms that may hold MBQL, by [[export-mbql]] and [[import-mbql]], whose import validates a query
  against this instance's query schema, so an import need not check the column against the schema of the spec."
  {:validates-query? true
   :export (fn [store _ xs _] (export-mbql store xs))
   :import (fn [store _ xs opts] (import-mbql store xs opts))})
