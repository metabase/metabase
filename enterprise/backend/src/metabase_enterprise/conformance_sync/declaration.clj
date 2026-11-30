(ns metabase-enterprise.conformance-sync.declaration
  "Table group declarations: what the form to declare a partitioned Table or a set of shards shows
  ([[preview]]), and saving a declaration, after which the conformance step of the Database runs at once, so that its
  groups exist without a sync. The conformance step stays the only writer of groups and pointers."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.conformance-sync.core :as conformance]
   [metabase-enterprise.conformance-sync.db :as conformance-sync.db]
   [metabase.api.common :as api]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.warehouse-schema.models.table-group-declaration :as table-group-declaration]
   [metabase.warehouse-schema.table :as schema.table]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Columns -------------------------------------------------

(defn- columns
  "A map from lower-case path to `[path base-type]` for `fields`, the active Fields of one Table, the path keeping the
  case of the names."
  [fields]
  (let [paths (conformance/cased-field-paths fields)]
    (into {}
          (map (fn [{:keys [id base_type]}]
                 [(u/lower-case-en (paths id)) [(paths id) (u/qualified-name base_type)]]))
          fields)))

(defn- column-differences
  "The differences of the columns `cols` of a Table from the columns `sample-cols` of the sample, both from
  [[columns]]: `+ name (base type)` for each column the Table has and the sample has not, then `- name` for each
  column it lacks. A column with another base type counts as both."
  [cols sample-cols prefix]
  (let [type-of (fn [m k] (second (m k)))]
    (vec (concat
          (for [[k [path base-type]] (sort-by key cols)
                :when                (not= base-type (type-of sample-cols k))]
            (format "%s+ %s (%s)" prefix path base-type))
          (for [[k [path]] (sort-by key sample-cols)
                :when      (not= (type-of sample-cols k) (type-of cols k))]
            (format "%s- %s" prefix path))))))

(defn- with-columns
  "`tables` with their `:cols` (see [[columns]]), `:sig` (their Field Signature) and `:visible?`, from their active
  Fields."
  [tables]
  (let [id->fields (group-by :table_id (conformance-sync.db/conformance-fields-of-tables (mapv :id tables)))]
    (mapv (fn [{:keys [id visibility_type] :as table}]
            (let [fields (id->fields id)]
              (assoc table
                     :cols     (columns fields)
                     :sig      (conformance/col-sig fields)
                     :visible? (nil? visibility_type))))
          tables)))

;;; ------------------------------------------------- Preview -------------------------------------------------

(defn- suggest-name
  "The name to suggest for a declaration with the `pattern`, or with the members `names` when it has none: the pattern
  without its placeholder and the delimiters around it."
  [pattern names]
  (let [base (some-> pattern
                     (str/replace #"\{[A-Z_]+\}|\*" "")
                     (str/replace #"^[_.\-\s]+|[_.\-\s]+$" ""))]
    (if (str/blank? base) (first names) base)))

(defn- body-pattern
  "The pattern of `body` and whether to suggest one: a missing or nil `pattern` asks for a suggestion, an empty one
  means no pattern."
  [{:keys [pattern]} suggest?]
  (cond
    (and (nil? pattern) suggest?) [nil true]
    (str/blank? pattern)          [nil false]
    :else                         [pattern false]))

(defn- taken-members
  "The members of `members` that another declaration of `kind` among `declarations` holds, other than the one with
  `declaration-id`."
  [declarations kind declaration-id members]
  (let [taken (into #{}
                    (comp (filter #(= kind (:kind %)))
                          (remove #(= declaration-id (:id %)))
                          (mapcat :members))
                    declarations)]
    (filterv taken members)))

(defn- partition-preview
  "The [[preview]] of a `PARTITION` declaration."
  [{:keys [table_ids declaration_id sample_table_id] :as body} suggest? all-tables declarations]
  (let [id->table          (u/index-by :id all-tables)
        table-ids          (distinct table_ids)
        selected           (keep id->table table-ids)
        schemas            (distinct (map :schema selected))
        schema             (when (= 1 (count schemas)) (first schemas))
        [given suggesting] (body-pattern body suggest?)
        pattern            (if suggesting (conformance/suggest-pattern "PARTITION" (map :name selected)) given)
        pattern-error      (when given (conformance/pattern-error "PARTITION" given))
        valid-pattern      (when-not pattern-error pattern)
        selected?          (set (map :id selected))
        extra              (when (and schema valid-pattern)
                             (->> all-tables
                                  (filter #(and (= schema (:schema %))
                                                (not (selected? (:id %)))
                                                (conformance/pattern-key "PARTITION" valid-pattern (:name %))))
                                  (sort-by :name)))
        members            (with-columns (concat selected extra))
        id->member         (u/index-by :id members)
        chosen             (when sample_table_id (id->member sample_table_id))
        sample             (or chosen (conformance/suggest-sample (filter (comp selected? :id) members)))
        same?              (fn [table] (and sample (:sig table) (= (:sig sample) (:sig table))))
        taken              (taken-members declarations "PARTITION" declaration_id (mapv :id selected))]
    {:name            (suggest-name pattern (map :name selected))
     :schema          schema
     :pattern         pattern
     :key_kind        (some-> valid-pattern conformance/pattern-key-kind)
     :members         (mapv (fn [{:keys [id name display_name] :as table}]
                              {:table_id     id
                               :schema       (:schema table)
                               :name         name
                               :display_name display_name
                               :selected     (boolean (selected? id))
                               :same_columns (boolean (same? table))
                               :differences  (if sample (column-differences (:cols table) (:cols sample) "") [])})
                            members)
     :sample_table_id (:id sample)
     :sample_schema   nil
     :errors          (cond-> []
                        (not= (count selected) (count table-ids))
                        (conj (tru "Some tables are not active tables of this database."))
                        (< (count selected) 2)
                        (conj (tru "Select at least 2 tables."))
                        (next schemas)
                        (conj (tru "Tables must be in one schema."))
                        pattern-error
                        (conj pattern-error)
                        (seq taken)
                        (conj (tru "{0} is already in another grouping." (:name (id->table (first taken)))))
                        (and sample_table_id (not (selected? sample_table_id)))
                        (conj (tru "The sample partition must be one of the selected tables."))
                        (and (>= (count selected) 2) (< (count (filter #(and (selected? (:id %)) (same? %)) members)) 2))
                        (conj (tru "Fewer than 2 tables have the columns of the sample partition.")))}))

(defn- shard-differences
  "The differences of the Tables `tables` of one schema from the Tables `sample-tables` of the sample shard:
  `+ table x` for each Table the schema has and the sample has not, `- table y` for each Table it lacks, and the
  column differences of each Table with other columns, prefixed with its name."
  [tables sample-tables]
  (let [name->table  (u/index-by :name tables)
        name->sample (u/index-by :name sample-tables)]
    (vec (concat
          (for [table-name (sort (keys name->table)) :when (not (name->sample table-name))]
            (str "+ table " table-name))
          (for [table-name (sort (keys name->sample)) :when (not (name->table table-name))]
            (str "- table " table-name))
          (for [table-name (sort (keys name->table))
                :let       [table (name->table table-name) sample (name->sample table-name)]
                :when      (and sample (not= (:sig table) (:sig sample)))
                difference (column-differences (:cols table) (:cols sample) (str table-name ": "))]
            difference)))))

(defn- shares-a-table?
  "True if the Tables `tables` of one schema hold a Table with the name and the columns of one of `sample-tables`."
  [tables sample-tables]
  (let [name->sig (into {} (map (juxt :name :sig)) sample-tables)]
    (boolean (some #(and (:sig %) (= (:sig %) (name->sig (:name %)))) tables))))

(defn- shard-preview
  "The [[preview]] of a `SHARD` declaration."
  [{:keys [schemas declaration_id sample_schema] :as body} suggest? all-tables declarations]
  (let [all-schemas        (set (keep :schema all-tables))
        requested          (distinct schemas)
        selected           (filterv all-schemas requested)
        selected?          (set selected)
        [given suggesting] (body-pattern body suggest?)
        pattern            (if suggesting (conformance/suggest-pattern "SHARD" selected) given)
        pattern-error      (when given (conformance/pattern-error "SHARD" given))
        valid-pattern      (when-not pattern-error pattern)
        extra              (when valid-pattern
                             (sort (filter #(and (not (selected? %)) (conformance/pattern-key "SHARD" valid-pattern %))
                                           all-schemas)))
        member-schemas     (concat selected extra)
        schema->tables     (group-by :schema (with-columns (filter (comp (set member-schemas) :schema) all-tables)))
        sample             (or (when (selected? sample_schema) sample_schema)
                               (first (sort-by (juxt (comp - count schema->tables) identity) selected)))
        sample-tables      (schema->tables sample)
        differences        (fn [schema] (if sample (shard-differences (schema->tables schema) sample-tables) []))
        name->tables       (group-by :name (mapcat schema->tables member-schemas))
        taken              (taken-members declarations "SHARD" declaration_id selected)]
    {:name          (suggest-name pattern selected)
     :schema        nil
     :pattern       pattern
     :key_kind      nil
     :members       (mapv (fn [schema]
                            (let [diffs (differences schema)]
                              {:schema       schema
                               :selected     (boolean (selected? schema))
                               :same_columns (empty? diffs)
                               :differences  diffs}))
                          member-schemas)
     :sample_table_id nil
     :sample_schema   sample
     :tables        (mapv (fn [[table-name tables]]
                            {:name         table-name
                             :same_columns (and (every? :sig tables) (apply = (map :sig tables)))})
                          (sort-by key name->tables))
     :errors        (cond-> []
                      (not= (count selected) (count requested))
                      (conj (tru "Some schemas have no active tables in this database."))
                      (< (count selected) 2)
                      (conj (tru "Select at least 2 schemas."))
                      pattern-error
                      (conj pattern-error)
                      (seq taken)
                      (conj (tru "The schema {0} is already in another grouping." (first taken)))
                      (and sample_schema (not (selected? sample_schema)))
                      (conj (tru "The sample shard must be one of the selected schemas."))
                      (and (>= (count selected) 2)
                           (< (count (filter #(shares-a-table? (schema->tables %) sample-tables) selected)) 2))
                      (conj (tru "Fewer than 2 schemas have a table with the columns of the sample shard.")))}))

(defn preview
  "What the form of a declaration shows for `body`, `{:db_id :kind :table_ids :schemas :pattern :declaration_id
  :sample_table_id :sample_schema}`: a suggested name, pattern and sample, the members with their differences from the
  sample, and the `:errors` that keep the declaration from being saved. With `suggest?`, a missing pattern is
  suggested. Writes nothing."
  [{:keys [db_id kind] :as body} suggest?]
  (let [all-tables   (conformance-sync.db/active-tables-for-database db_id)
        declarations (conformance-sync.db/declarations db_id)]
    (if (= "PARTITION" kind)
      (partition-preview body suggest? all-tables declarations)
      (shard-preview body suggest? all-tables declarations))))

;;; ---------------------------------------------- Permissions ----------------------------------------------

(defn- body-tables
  "The active Tables of the Database of `body` that the declaration `body` names; see
  [[conformance/declaration-tables]]."
  [{:keys [db_id kind table_ids schemas pattern auto_add]}]
  (let [tables      (conformance-sync.db/active-tables-for-database db_id)
        declaration {:kind     kind
                     :pattern  (when-not (str/blank? pattern) pattern)
                     :auto_add (boolean auto_add)
                     :members  (vec (if (= "PARTITION" kind) table_ids schemas))}]
    (if (= "PARTITION" kind)
      (let [id?      (set table_ids)
            selected (filterv (comp id? :id) tables)
            schemas  (distinct (map :schema selected))]
        ;; the Tables that fit the pattern count only when the selected Tables are in one schema
        (if (= 1 (count schemas))
          (conformance/declaration-tables (assoc declaration :schema_name (first schemas)) tables)
          selected))
      (conformance/declaration-tables declaration tables))))

(defn can-manage-all?
  "True if the current user can manage the metadata of all `tables`."
  [tables]
  (= (count tables) (count (schema.table/filter-tables-by-data-model-perms tables))))

(defn check-can-manage
  "Throw a 403 unless the current user can manage the metadata of every Table that the declaration `body` names: for
  `PARTITION`, its Tables, for `SHARD`, every Table of every schema, with those that fit the pattern when `auto_add`
  is set."
  [body]
  (api/check-403 (can-manage-all? (body-tables body))))

(defn check-can-manage-preview
  "Throw a 403 unless the current user can manage the metadata of every Table that `result`, the [[preview]] of a
  declaration of `kind` in the Database with `database-id`, shows: for `PARTITION`, its members, for `SHARD`, every
  Table of every member schema. A preview shows the members that join through the pattern, whether or not the body
  sets `auto_add`, and through a suggested pattern, so [[check-can-manage]] of the body does not cover them."
  [database-id kind result]
  (let [tables (conformance-sync.db/active-tables-for-database database-id)
        shown? (if (= "PARTITION" kind)
                 (comp (into #{} (map :table_id) (:members result)) :id)
                 (comp (into #{} (map :schema) (:members result)) :schema))]
    (api/check-403 (can-manage-all? (filterv shown? tables)))))

(defn stored->body
  "The body of the stored `declaration`."
  [{:keys [kind members] :as declaration}]
  (-> (select-keys declaration [:db_id :kind :pattern :auto_add :sample_table_id :sample_schema])
      (assoc (if (= "PARTITION" kind) :table_ids :schemas) (vec members))))

(defn check-can-manage-stored
  "Throw a 403 unless the current user can manage the metadata of every Table that the stored `declaration` names."
  [declaration]
  (check-can-manage (stored->body declaration)))

(defn manageable
  "The declarations among `declarations`, of the Database with `database-id`, whose Tables the current user can all
  manage."
  [database-id declarations]
  (if (empty? declarations)
    []
    (let [tables     (conformance-sync.db/active-tables-for-database database-id)
          manageable (set (map :id (schema.table/filter-tables-by-data-model-perms tables)))]
      (filterv (fn [declaration]
                 (every? (comp manageable :id)
                         (conformance/declaration-tables declaration tables)))
               declarations))))

;;; --------------------------------------------------- Saving ---------------------------------------------------

(defn present
  "The API maps of `declarations`, with the ids of the groups that sync made from each."
  [declarations]
  (let [id->group-ids (update-vals (group-by :declaration_id (conformance-sync.db/group-ids-of-declarations
                                                              (mapv :id declarations)))
                                   #(mapv :id %))]
    (mapv (fn [{:keys [id kind members] :as declaration}]
            (let [partition? (= "PARTITION" kind)]
              {:id              id
               :db_id           (:db_id declaration)
               :kind            kind
               :name            (:name declaration)
               :schema          (when partition? (:schema_name declaration))
               :pattern         (:pattern declaration)
               :auto_add        (boolean (:auto_add declaration))
               :table_ids       (if partition? (vec members) [])
               :schemas         (if partition? [] (vec members))
               :sample_table_id (when partition? (:sample_table_id declaration))
               :sample_schema   (when-not partition? (:sample_schema declaration))
               :group_ids       (id->group-ids id [])}))
          declarations)))

(defn- check-saveable
  "Throw a 400 with the errors of the [[preview]] of `body` unless there are none, and return the preview."
  [body]
  (let [result (preview body false)]
    (when-let [errors (seq (:errors result))]
      (throw (ex-info (str/join " " errors) {:status-code 400})))
    result))

(defn- row
  "The columns of the declaration `body`, after its [[preview]] `result`."
  [{:keys [kind name pattern auto_add table_ids schemas sample_table_id sample_schema]} result]
  (let [partition? (= "PARTITION" kind)]
    {:name            name
     :schema_name     (when partition? (:schema result))
     :pattern         (when-not (str/blank? pattern) pattern)
     :auto_add        (boolean auto_add)
     :members         (vec (distinct (if partition? table_ids schemas)))
     :sample_table_id (when partition? sample_table_id)
     :sample_schema   (when-not partition? sample_schema)}))

(defn- run-conformance-step!
  "Run the conformance step of the Database with `database-id`, which makes the groups of its declarations. It runs no
  warehouse query."
  [database-id]
  (conformance/sync-conformance-groups! database-id))

(defn create!
  "Check and store the declaration `body`, run the conformance step of its Database, and return the declaration.
  Nothing is stored when the conformance step fails."
  [{:keys [db_id kind] :as body}]
  (let [result (check-saveable body)]
    (t2/with-transaction [_conn]
      (let [[saved] (table-group-declaration/create-table-group-declarations!
                     [(assoc (row body result) :db_id db_id :kind kind :creator_id api/*current-user-id*)])]
        (run-conformance-step! db_id)
        (first (present [saved]))))))

(defn update!
  "Check and apply `changes` to the stored `declaration`, run the conformance step of its Database, and return the
  declaration. A stored sample that is no longer a member, and that `changes` does not name, is dropped. Nothing
  changes when the conformance step fails."
  [declaration changes]
  (let [body   (merge (stored->body declaration) {:name (:name declaration)} changes
                      {:declaration_id (:id declaration)})
        body   (cond-> body
                 (and (not (contains? changes :sample_table_id))
                      (not (some #{(:sample_table_id body)} (:table_ids body))))
                 (assoc :sample_table_id nil)

                 (and (not (contains? changes :sample_schema))
                      (not (some #{(:sample_schema body)} (:schemas body))))
                 (assoc :sample_schema nil))
        result (check-saveable body)]
    (t2/with-transaction [_conn]
      (table-group-declaration/update-table-group-declarations! [(assoc (row body result) :id (:id declaration))])
      (run-conformance-step! (:db_id declaration))
      (first (present [(conformance-sync.db/declaration (:id declaration))])))))

(defn delete!
  "Delete the stored `declaration` and run the conformance step of its Database, which deletes its groups and groups
  its Tables by itself again. Nothing is deleted when the conformance step fails."
  [declaration]
  (t2/with-transaction [_conn]
    (table-group-declaration/delete-table-group-declarations! [(:id declaration)])
    (run-conformance-step! (:db_id declaration)))
  nil)
