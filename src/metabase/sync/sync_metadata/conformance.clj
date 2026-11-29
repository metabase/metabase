(ns metabase.sync.sync-metadata.conformance
  "Conformance-aware metadata sync. Groups the structurally identical Tables of a Database into Conformance Groups so
  that analysis samples one Table for each group.

  Terms:

  - Field Signature (`col_sig`): the SHA-256 hex digest of the active columns of a Table, sorted by lower-case path and
    base type.
  - Name Template (`name_template`): a Table name with its date, number, UUID and hex tokens replaced by `{DATE}`,
    `{YYYY_MM}`, `{HEX}`, `{NUM}` or `{VAR}`.
  - Conformance Group: the active Tables of one Database that share a Name Template and a Field Signature. An
    `INTRA_SCHEMA` group holds the Tables of one schema. A `CROSS_SCHEMA` group holds one Table for each schema.
  - Canonical Table: the Table that analysis samples for a group. A Member Table is any other Table of the group.
  - Canonical Field: the Field that holds the fingerprint. A Member Field points to it with `canonical_field_id`.

  Pointers on a Member Field:

  - `canonical_field_id` points to the Field that holds the fingerprint. It always points to a Field that has no
    `canonical_field_id` itself, so that a reader follows one pointer only. In a `CROSS_SCHEMA` group, the Member Fields
    of an `INTRA_SCHEMA` subgroup point to the global Canonical Field.
  - `values_source_field_id` points to the Field whose FieldValues the Member Field shows. WARNING: it is set only
    between Tables of the same schema and the same `INTRA_SCHEMA` group. FieldValues are never shared across schemas.

  The first part of this namespace is pure. [[sync-conformance-groups!]] and [[attach-table!]] write the result."
  (:require
   [clojure.string :as str]
   [metabase.sync.db :as sync.db]
   [metabase.sync.interface :as i]
   [metabase.sync.updates :as sync.updates]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-conformance-group :as table-conformance-group]
   [toucan2.realize :as t2.realize])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Field Signature                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- sha-256-hex
  "The lower-case hex SHA-256 digest of the string `s`."
  ^String [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" %) digest))))

(defn field-paths
  "A map from Field id to lower-case path for `fields`, the active Fields of one Table. The path of a nested Field is
  the names of its parents and its own name joined with `.`."
  [fields]
  (let [id->field (u/index-by :id fields)
        path      (fn path [{:keys [parent_id] field-name :name}]
                    (let [parent    (some-> parent_id id->field)
                          leaf-name (u/lower-case-en (str field-name))]
                      (if parent
                        (str (path parent) "." leaf-name)
                        leaf-name)))]
    (into {} (map (juxt :id path)) fields)))

(defn col-sig
  "The Field Signature of a Table with the active `fields`, each a map with `:id`, `:name`, `:base_type` and
  `:parent_id`, or nil for a Table with no Fields."
  [fields]
  (when (seq fields)
    (let [paths (field-paths fields)]
      (->> fields
           (map (fn [{:keys [id base_type]}] [(paths id) (str base_type)]))
           sort
           (map (fn [[path base-type]] (str path ":" base-type)))
           (str/join "|")
           sha-256-hex))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Name Template                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private masks
  "The regex masks of [[mask-name]], applied in this order. A hex token must contain a digit and must not touch
  another letter or digit, so that a word such as `feedback` or `decade` is not a hex token."
  [[#"\d{4}[-_]\d{2}[-_]\d{2}|(?:19|20)\d{6}"                              "{DATE}"]
   [#"\d{4}[-_](?:0[1-9]|1[0-2])(?=$|[^0-9])"                              "{YYYY_MM}"]
   [#"(?<![0-9A-Za-z])(?=[a-fA-F]*\d)[0-9a-fA-F]{8,}(?![0-9A-Za-z])"       "{HEX}"]])

(defn- mask-name
  "`table-name` with its dates, year-months and hex strings replaced by placeholders."
  [table-name]
  (reduce (fn [s [regex placeholder]] (str/replace s regex placeholder)) table-name masks))

(defn- tokenize
  "The tokens of a masked name or of a Name Template: placeholders, runs of letters, runs of digits, and every other
  character alone. Joining the tokens gives the input again."
  [s]
  (vec (re-seq #"\{[A-Z_]+\}|[A-Za-z]+|\d+|[^A-Za-z0-9]" s)))

(def ^:private delimiters #{"_" "-" "."})

(defn- placeholder? [token] (str/starts-with? token "{"))
(defn- digits? [token] (boolean (re-matches #"\d+" token)))
(defn- alphabetic? [token] (boolean (re-matches #"[A-Za-z]+" token)))
(defn- alphanumeric? [token] (boolean (re-matches #"[A-Za-z0-9]+" token)))

(def ^:private var-slot-min-distinct
  "A position becomes `{VAR}` when it holds more than this number of distinct values."
  5)

(defn- collapse-slots
  "The Name Template of each of `token-lists`, the token lists of names with the same number of tokens and the same
  delimiter positions, by token list."
  [token-lists]
  (let [positions (apply map vector token-lists)
        constant? (some (fn [tokens] (and (apply = tokens) (alphabetic? (first tokens)))) positions)
        slots     (mapv (fn [tokens]
                          (let [n (count (distinct tokens))]
                            (cond
                              (some placeholder? tokens)                     nil
                              (and (every? digits? tokens) (>= n 2))         "{NUM}"
                              (and constant?
                                   (every? alphanumeric? tokens)
                                   (> n var-slot-min-distinct))              "{VAR}")))
                        positions)]
    (into {}
          (map (fn [tokens] [tokens (str/join (map #(or %1 %2) slots tokens))]))
          token-lists)))

(defn name-templates
  "A map from name to Name Template for `table-names`, the names of the active Tables of one Database that share a
  Field Signature."
  [table-names]
  (let [name->tokens (into {} (map (juxt identity (comp tokenize mask-name))) (set table-names))
        shape        (fn [tokens] [(count tokens) (keep-indexed #(when (delimiters %2) %1) tokens)])
        tokens->tmpl (into {}
                           (mapcat (comp collapse-slots distinct val))
                           (group-by shape (vals name->tokens)))]
    (update-vals name->tokens tokens->tmpl)))

(defn extract-name-template
  "The Name Template of `table-name` among `table-names`, the names of the active Tables with its Field Signature."
  [table-name table-names]
  (get (name-templates (conj (set table-names) table-name)) table-name))

(defn template-matches?
  "True if `table-name` fits the Name Template `template`: the same tokens, with digits in a `{NUM}` position and
  letters or digits in a `{VAR}` position."
  [template table-name]
  (let [template-tokens (tokenize template)
        name-tokens     (tokenize (mask-name table-name))]
    (and (= (count template-tokens) (count name-tokens))
         (every? true? (map (fn [template-token name-token]
                              (case template-token
                                "{NUM}" (digits? name-token)
                                "{VAR}" (alphanumeric? name-token)
                                (= template-token name-token)))
                            template-tokens
                            name-tokens)))))

(defn- shares-values?
  "True if the Tables of an `INTRA_SCHEMA` group with `template` share FieldValues. A `{VAR}` position can join Tables
  that hold different data, such as `dim_color` and `dim_size`, so those groups share fingerprints only."
  [template]
  (not (str/includes? template "{VAR}")))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Group Election                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(def intra-schema "The `schema_scope` of a group of Tables of one schema." "INTRA_SCHEMA")
(def cross-schema "The `schema_scope` of a group of Tables of more than one schema." "CROSS_SCHEMA")

(defn group-key
  "The `group_key` of a Conformance Group, unique in a Database."
  [schema-scope schema-name name-template sig]
  (sha-256-hex (str/join "\u0000" [schema-scope (if schema-name (str "s:" schema-name) "") name-template sig])))

(defn- elect
  "The Canonical Table among `candidates`, which are in the order of preference. The stored Canonical Table
  `stored-id` stays while it is a visible candidate, so that a new Table that fits a group is attached and not
  sampled. Else the first visible candidate is elected."
  [candidates stored-id]
  (or (some #(when (and (= stored-id (:id %)) (:visible? %)) %) candidates)
      (first (filter :visible? candidates))
      (first candidates)))

(defn- compare-name-desc
  "Comparator: the largest name first, so that the newest date shard is elected."
  [a b]
  (compare (:name b) (:name a)))

(defn- compare-schema-asc-name-desc
  "Comparator: the smallest schema first, then the largest name."
  [a b]
  (let [c (compare (str (:schema a)) (str (:schema b)))]
    (if (zero? c) (compare-name-desc a b) c)))

(defn- cluster-plan
  "The groups and Table pointers of one cluster: `tables` of one Database with the same Field Signature `sig` and Name
  Template `template`, two or more."
  [sig template tables key->stored-canonical]
  (let [schema->tables (group-by :schema tables)
        intra          (into {}
                             (keep (fn [[schema schema-tables]]
                                     (when (next schema-tables)
                                       (let [k (group-key intra-schema schema template sig)]
                                         [schema {:group_key          k
                                                  :schema_scope       intra-schema
                                                  :schema_name        schema
                                                  :name_template      template
                                                  :col_sig            sig
                                                  :member_count       (count schema-tables)
                                                  :canonical          (elect (sort compare-name-desc schema-tables)
                                                                             (key->stored-canonical k))}]))))
                             schema->tables)
        cross?         (next schema->tables)
        cross-key      (group-key cross-schema nil template sig)
        ;; one candidate for each schema: the Canonical Table of its INTRA_SCHEMA subgroup, or its only Table
        candidates     (for [[schema schema-tables] schema->tables]
                         (or (get-in intra [schema :canonical]) (first schema-tables)))
        global         (when cross?
                         (elect (sort compare-schema-asc-name-desc candidates) (key->stored-canonical cross-key)))
        share?         (shares-values? template)]
    {:groups (cond-> (mapv (fn [group] (-> group
                                           (assoc :canonical_table_id (:id (:canonical group)))
                                           (dissoc :canonical)))
                           (vals intra))
               cross? (conj {:group_key          cross-key
                             :schema_scope       cross-schema
                             :schema_name        nil
                             :name_template      template
                             :col_sig            sig
                             :member_count       (count tables)
                             :canonical_table_id (:id global)}))
     :tables (into {}
                   (map (fn [{:keys [id schema]}]
                          (let [canonical (get-in intra [schema :canonical])
                                fp-table  (:id (or global canonical))]
                            [id {:group_key    (if canonical (get-in intra [schema :group_key]) cross-key)
                                 :fp-table     (when (not= id fp-table) fp-table)
                                 ;; WARNING: `canonical` is a Table of the same schema. Never use `global` here.
                                 :values-table (when (and canonical share? (not= id (:id canonical)))
                                                 (:id canonical))}])))
                   tables)}))

(defn plan-groups
  "The Conformance Groups of `tables`, the active Tables of one Database, each a map with `:id`, `:name`, `:schema`,
  `:sig` (its Field Signature, or nil) and `:visible?`. `key->stored-canonical` maps the `group_key` of each stored
  group to its Canonical Table id.

  Returns `:groups`, the group rows with no `:db_id`, and `:tables`, a map from the id of each Table in a group to
  `:group_key`, `:fp-table` (the Table whose Fields hold its fingerprints, or nil when it holds its own) and
  `:values-table` (the Table of the same schema whose FieldValues it shows, or nil)."
  [tables key->stored-canonical]
  (let [plans (for [[sig sig-tables]         (sort-by key (group-by :sig (filter :sig tables)))
                    :let                     [templates (name-templates (map :name sig-tables))]
                    [template cluster]       (sort-by key (group-by (comp templates :name) sig-tables))
                    :when                    (next cluster)]
                (cluster-plan sig template (sort-by :id cluster) key->stored-canonical))]
    {:groups (into [] (mapcat :groups) plans)
     :tables (into {} (map :tables) plans)}))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    Writing                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private tables-per-chunk
  "The number of Tables whose Fields are read and written at once."
  200)

(defn- table-sigs
  "A map from Table id to Field Signature for the active Tables of the Database with `database-id` that have Fields.
  Reads the Fields of one Table at a time."
  [database-id]
  (transduce (comp (map t2.realize/realize)
                   (partition-by :table_id)
                   (map (fn [fields] [(:table_id (first fields)) (col-sig fields)])))
             conj
             {}
             (sync.db/conformance-fields-reducible database-id)))

(defn- save-groups!
  "Create and update the group rows so that they are `desired`, and return a map from `group_key` to group id. The
  stale groups stay until [[delete-stale-groups!]]."
  [database-id stored desired]
  (let [key->stored (u/index-by :group_key stored)
        creates     (into [] (comp (remove (comp key->stored :group_key)) (map #(assoc % :db_id database-id))) desired)
        updates     (into []
                          (keep (fn [{:keys [group_key canonical_table_id member_count]}]
                                  (when-let [group (key->stored group_key)]
                                    (when (or (not= canonical_table_id (:canonical_table_id group))
                                              (not= member_count (:member_count group)))
                                      {:id                 (:id group)
                                       :canonical_table_id canonical_table_id
                                       :member_count       member_count}))))
                          desired)
        created     (when (seq creates)
                      (table-conformance-group/create-table-conformance-groups! creates))]
    (when (seq updates)
      (table-conformance-group/update-table-conformance-groups! updates))
    (into {}
          (map (juxt :group_key :id))
          (concat (filter (comp (into #{} (map :group_key) desired) :group_key) stored) created))))

(defn- delete-stale-groups!
  "Delete the `stored` groups that are not `desired`, and return their number."
  [stored desired]
  (let [desired-keys (into #{} (map :group_key) desired)
        ids          (into [] (comp (remove (comp desired-keys :group_key)) (map :id)) stored)]
    (when (seq ids)
      (table-conformance-group/delete-table-conformance-groups! ids))
    (count ids)))

(defn- copy-fingerprints!
  "Give each new Field of `pairs`, `[new-field-id old-canonical-field-id]`, the fingerprint of its old Canonical Field,
  when that Field still has one. Runs no warehouse query."
  [pairs]
  (when (seq pairs)
    (let [id->old (u/index-by :id (sync.db/field-fingerprints (mapv second pairs)))]
      (sync.updates/update-fields!
       (for [[new-id old-id] pairs
             :let            [{:keys [fingerprint fingerprint_version last_analyzed]} (id->old old-id)]
             :when           fingerprint]
         {:id new-id :fingerprint fingerprint :fingerprint_version fingerprint_version :last_analyzed last_analyzed})))))

(defn- copy-field-values!
  "Give each new Field of `pairs`, `[new-field-id old-source-field-id]`, a copy of the full FieldValues of its old
  source Field, when it has some. WARNING: the two Fields of a pair are always in the same schema, because
  `values_source_field_id` is set only inside an `INTRA_SCHEMA` group."
  [pairs]
  (when (seq pairs)
    (let [field-id->values (u/index-by :field_id (sync.db/full-field-values (mapv second pairs)))
          changes          (into []
                                 (keep (fn [[new-id old-id]]
                                         (when-let [{:keys [values has_more_values human_readable_values]}
                                                    (field-id->values old-id)]
                                           {:create {:field_id              new-id
                                                     :type                  :full
                                                     :has_more_values       (boolean has_more_values)
                                                     :values                values
                                                     :human_readable_values human_readable_values}})))
                                 pairs)]
      (when (seq changes)
        (sync.updates/save-field-values-changes! (mapv (comp :field_id :create) changes) changes)))))

(defn- chunk-field-changes
  "The pointer changes of the Fields of the Tables with `table-ids`: `:rows` to write, `:fingerprints` and `:values`,
  the pairs of a Field that stops being a Member Field and its old Canonical Field."
  [{:keys [id->table id->sig id->stored-group plan]} table-ids]
  (let [table-plan  (fn [table-id] (get-in plan [:tables table-id]))
        targets     (into #{} (mapcat (comp (juxt :fp-table :values-table) table-plan)) table-ids)
        id->fields  (group-by :table_id (sync.db/conformance-fields-of-tables
                                         (vec (disj (into targets table-ids) nil))))
        path->id    (fn [table-id]
                      (when table-id
                        (let [fields (id->fields table-id)
                              paths  (field-paths fields)]
                          (into {} (map (fn [{:keys [id]}] [(paths id) id])) fields))))]
    (apply merge-with into
           {:rows [] :fingerprints [] :values []}
           (for [table-id table-ids
                 :let     [fields       (id->fields table-id)
                           paths        (field-paths fields)
                           fp-ids       (path->id (:fp-table (table-plan table-id)))
                           value-ids    (path->id (:values-table (table-plan table-id)))
                           ;; a Table keeps the analysis of its old group only when its columns did not change
                           unchanged?   (= (id->sig table-id)
                                           (:col_sig (id->stored-group (:conformance_group_id (id->table table-id)))))]
                 {:keys [id canonical_field_id values_source_field_id is_customized fingerprint_version]} fields
                 :let     [path         (paths id)
                           canonical-id (get fp-ids path)
                           source-id    (when-not is_customized (get value-ids path))]]
             {:rows         (when (or (not= canonical-id canonical_field_id)
                                      (not= source-id values_source_field_id))
                              [{:id id :canonical_field_id canonical-id :values_source_field_id source-id}])
              :fingerprints (when (and unchanged? canonical_field_id (nil? canonical-id)
                                       (zero? (or fingerprint_version 0)))
                              [[id canonical_field_id]])
              :values       (when (and unchanged? values_source_field_id (nil? source-id) (not is_customized))
                              [[id values_source_field_id]])}))))

(defn- sync-field-pointers!
  "Set `canonical_field_id` and `values_source_field_id` of the Fields of the Tables with `table-ids`, a chunk of
  Tables at a time, and return the number of Fields changed."
  [context table-ids]
  (transduce (map (fn [chunk]
                    (let [{:keys [rows fingerprints values]} (chunk-field-changes context (vec chunk))]
                      (copy-fingerprints! fingerprints)
                      (copy-field-values! values)
                      (field/set-conformance-pointers! rows)
                      (count rows))))
             +
             0
             (partition-all tables-per-chunk table-ids)))

(mu/defn sync-conformance-groups!
  "Group the active Tables of `database` into Conformance Groups and set the pointers of their Tables and Fields.

  Handles these changes since the last sync, with no warehouse query:

  1. The Canonical Table is dropped or hidden: the next visible Table, largest name first, is elected, takes the
     fingerprints and FieldValues of the old Canonical Fields, and the other Member Fields point to its Fields.
  2. A new Table has more columns than the group: its Field Signature differs, so it stays alone until a second
     Table has the same signature.
  3. The columns of a Member Table change: the Table leaves the group, its pointers are cleared, and analysis
     fingerprints it.
  4. A group has one Table left: the Table keeps the fingerprints and FieldValues, and the group is deleted."
  [database :- i/DatabaseInstance]
  (let [database-id (u/the-id database)
        tables      (sync.db/conformance-tables database-id)
        id->sig     (table-sigs database-id)
        stored      (sync.db/conformance-groups database-id)
        plan        (plan-groups (map (fn [{:keys [id visibility_type] :as table}]
                                        (assoc table :sig (id->sig id) :visible? (nil? visibility_type)))
                                      tables)
                                 (into {} (map (juxt :group_key :canonical_table_id)) stored))
        key->id     (save-groups! database-id stored (:groups plan))
        group-id    (fn [table-id] (some-> (get-in plan [:tables table-id :group_key]) key->id))
        table-rows  (into []
                          (keep (fn [{:keys [id conformance_group_id]}]
                                  (when (not= conformance_group_id (group-id id))
                                    {:id id :conformance_group_id (group-id id)})))
                          tables)
        ;; the Tables that are in a group now, were in a group, or still have Fields with pointers
        affected    (sort (into (sync.db/table-ids-with-conformance-pointers database-id)
                                (comp (filter (some-fn :conformance_group_id (comp (:tables plan) :id))) (map :id))
                                tables))
        fields      (sync-field-pointers! {:id->table        (u/index-by :id tables)
                                           :id->sig          id->sig
                                           :id->stored-group (u/index-by :id stored)
                                           :plan             plan}
                                          affected)]
    (table/set-conformance-groups! table-rows)
    (let [deleted (delete-stale-groups! stored (:groups plan))]
      (log/debugf "Conformance groups of Database %d: %d groups, %d deleted, %d Tables and %d Fields changed"
                  database-id (count (:groups plan)) deleted (count table-rows) fields)
      {:total-groups   (count (:groups plan))
       :deleted-groups deleted
       :updated-tables (count table-rows)
       :updated-fields fields})))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Attaching One New Table                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- matching-group
  "The stored group that the new `table` with the Field Signature `sig` fits: the `INTRA_SCHEMA` group of its schema,
  else the `CROSS_SCHEMA` group. A Table of a new schema that fits only an `INTRA_SCHEMA` group of another schema is
  left for the next full sync, which creates the `CROSS_SCHEMA` group."
  [table sig]
  (let [groups (filter (fn [{:keys [col_sig name_template canonical_table_id]}]
                         (and (= sig col_sig)
                              canonical_table_id
                              (not= canonical_table_id (:id table))
                              (template-matches? name_template (:name table))))
                       (sync.db/conformance-groups (:db_id table)))]
    (or (some #(when (and (= intra-schema (:schema_scope %)) (= (:schema table) (:schema_name %))) %) groups)
        (some #(when (= cross-schema (:schema_scope %)) %) groups))))

(mu/defn attach-table! :- :boolean
  "Attach the new `table`, whose Fields are synced, to the stored Conformance Group it fits: set its pointers and copy
  the semantic type and `has_field_values` of the Canonical Fields. Returns true if the Table is attached, in which
  case it needs no analysis. Runs no warehouse query."
  [table :- i/TableInstance]
  (let [table-id (u/the-id table)
        fields   (sync.db/conformance-fields-of-tables [table-id])
        sig      (col-sig fields)
        group    (when sig (matching-group table sig))]
    (if-not group
      false
      (let [intra?       (= intra-schema (:schema_scope group))
            paths        (field-paths fields)
            canonical    (sync.db/conformance-fields-of-tables [(:canonical_table_id group)])
            canon-paths  (field-paths canonical)
            path->canon  (into {} (map (fn [canon] [(canon-paths (:id canon)) canon])) canonical)
            rows         (for [{:keys [id]} fields
                               :let         [canon (path->canon (paths id))]
                               :when        canon]
                           {:id                     id
                            ;; one pointer only: the Canonical Field of an INTRA_SCHEMA subgroup can itself point to
                            ;; the global Canonical Field
                            :canonical_field_id     (or (:canonical_field_id canon) (:id canon))
                            :values_source_field_id (when (and intra? (shares-values? (:name_template group)))
                                                      (:id canon))})]
        (field/set-conformance-pointers! (vec rows))
        (table/set-conformance-groups! [{:id table-id :conformance_group_id (:id group)}])
        (table-conformance-group/update-table-conformance-groups!
         [{:id (:id group) :member_count (inc (:member_count group))}])
        (sync.updates/update-fields-by-id-unless-user-set!
         (into {}
               (map (fn [{:keys [id semantic_type has_field_values]}]
                      [id {:semantic_type semantic_type :has_field_values has_field_values}]))
               (sync.db/classification-to-propagate-for-tables [table-id])))
        true))))
