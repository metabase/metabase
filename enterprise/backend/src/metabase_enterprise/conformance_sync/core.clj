(ns metabase-enterprise.conformance-sync.core
  "Conformance-aware metadata sync. Groups the structurally identical Tables of a Database into Conformance Groups so
  that analysis samples one Table for each group. The OSS entry points are the `defenterprise` stubs of
  [[metabase.sync.sync-metadata.conformance]] and [[metabase.warehouse-schema.table]].

  Terms:

  - Field Signature (`col_sig`): the SHA-256 hex digest of the active columns of a Table, sorted by lower-case path and
    base type.
  - Name Template (`name_template`): a Table name with its date, number, UUID and hex tokens replaced by `{DATE}`,
    `{YYYY_MM}`, `{HEX}` or `{NUM}`. A word that differs between names is never replaced: Tables such as `dim_color`
    and `dim_size` can have the same columns and hold different data.
  - Conformance Group: the active Tables of one Database that share a Name Template and a Field Signature. An
    `INTRA_SCHEMA` group holds the Tables of one schema. A `CROSS_SCHEMA` group holds one Table for each schema.
  - Canonical Table: the Table that analysis samples for a group. A Member Table is any other Table of the group.
  - Canonical Field: the Field that holds the fingerprint. A Member Field points to it with `canonical_field_id`.

  Pointers on a Member Field:

  - `canonical_field_id` points to the Field that holds the fingerprint. It always points to a Field that has no
    `canonical_field_id` itself, so that a reader follows one pointer only. In a `CROSS_SCHEMA` group, the Member Fields
    of an `INTRA_SCHEMA` subgroup point to the global Canonical Field.
  - `values_source_field_id` points to the Field whose FieldValues the Member Field shows. WARNING: it is set only
    between Tables of the same schema and the same `INTRA_SCHEMA` group, or for a Shared Field. FieldValues are never
    shared across schemas unless a user marked the Field as a Shared Field.

  Axis (`axis`) of a group: why its Tables are copies. `PARTITION` for the partitions of one Table in one schema, `SHARD`
  for one Table for each schema.

  Declaration (`:model/TableGroupDeclaration`): an admin's statement that some Tables of one schema are the partitions
  of one Table (`PARTITION`), or that some schemas are shards (`SHARD`). Sync makes the groups of the declarations
  first, then groups the other Tables by itself; see [[claim-declarations]].

  Shared Field (`is_shared`): a Field that a user marked as the same in all Tables of a `SHARD` group. All Fields of the
  group with its path have the mark, show the FieldValues of the Field of the Canonical Table of the group, and have
  the same presentation ([[metabase.sync.core/presentation-columns]]). Sync never sets the mark; it copies the mark of
  the Canonical Table to the Tables that join the group.

  Closed Table (`metabase_table.closed_at`): a Table of a `PARTITION` group that a close rule (`:model/TableCloseRule`,
  one for each Database and Name Template) leaves out of the open set. Sync does not read it; see
  [[open-table-ids]].

  The first part of this namespace is pure. [[sync-conformance-groups!]] and [[attach-table!]] write the result."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.string :as str]
   [metabase-enterprise.conformance-sync.db :as conformance-sync.db]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.sync.core :as sync]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-conformance-group :as table-conformance-group]
   [toucan2.realize :as t2.realize])
  (:import
   (java.time DateTimeException LocalDate OffsetDateTime YearMonth ZoneOffset)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Field Signature                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- sha-256-hex
  "The lower-case hex SHA-256 digest of the string `s`."
  [^String s]
  (codecs/bytes->hex (buddy-hash/sha256 s)))

(defn cased-field-paths
  "A map from Field id to path for `fields`, the active Fields of one Table. The path of a nested Field is the names
  of its parents and its own name joined with `.`."
  [fields]
  (let [id->field (u/index-by :id fields)
        path      (fn path [{:keys [parent_id] field-name :name}]
                    (let [parent (some-> parent_id id->field)]
                      (if parent (str (path parent) "." field-name) (str field-name))))]
    (into {} (map (juxt :id path)) fields)))

(defn field-paths
  "[[cased-field-paths]] in lower case."
  [fields]
  (update-vals (cased-field-paths fields) u/lower-case-en))

(defn- path->field
  "A map from path to Field for `fields`, the active Fields of one Table; see [[field-paths]]."
  [fields]
  (let [paths (field-paths fields)]
    (into {} (map (juxt (comp paths :id) identity)) fields)))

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
  "The regex masks of [[mask-name]], applied in this order. A date with no delimiters is 8 digits that no other digit
  touches, with a month and a day that exist, so that a number such as `20000001` or `120260101` stays a number. A
  hex token must contain a digit and a letter and must not touch another letter or digit, so that a word such as
  `feedback` or `decade` and a number such as `10000000` are not hex tokens."
  [[#"\d{4}[-_]\d{2}[-_]\d{2}|(?<!\d)(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])(?!\d)" "{DATE}"]
   [#"\d{4}[-_](?:0[1-9]|1[0-2])(?=$|[^0-9])"                                                    "{YYYY_MM}"]
   [#"(?<![0-9A-Za-z])(?=[a-fA-F]*\d)(?=\d*[a-fA-F])[0-9a-fA-F]{8,}(?![0-9A-Za-z])"              "{HEX}"]])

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

(defn- collapse-slots
  "The Name Template of each of `token-lists`, the token lists of names with the same number of tokens and the same
  delimiter positions, by token list."
  [token-lists]
  (let [positions (apply map vector token-lists)
        slots     (mapv (fn [tokens]
                          (when (and (not-any? placeholder? tokens)
                                     (every? digits? tokens)
                                     (>= (count (distinct tokens)) 2))
                            "{NUM}"))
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

(defn template-matches?
  "True if `table-name` fits the Name Template `template`: the same tokens, with digits in a `{NUM}` position."
  [template table-name]
  (let [template-tokens (tokenize template)
        name-tokens     (tokenize (mask-name table-name))]
    (and (= (count template-tokens) (count name-tokens))
         (every? true? (map (fn [template-token name-token]
                              (if (= "{NUM}" template-token)
                                (digits? name-token)
                                (= template-token name-token)))
                            template-tokens
                            name-tokens)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Closed Tables                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private parameter-regexes
  "For each ordered parameter, the regex of its value in a Table name, as [[masks]] and [[tokenize]] find it."
  {"DATE"    "(\\d{4}[-_]\\d{2}[-_]\\d{2}|(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01]))"
   "YYYY_MM" "(\\d{4}[-_](?:0[1-9]|1[0-2]))"
   "NUM"     "(\\d+)"})

(declare pattern-key-kind pattern-regex)

(defn ordered-parameter
  "The ordered parameter of the Name Template `template`, `\"DATE\"`, `\"YYYY_MM\"` or `\"NUM\"`, when it has exactly one
  placeholder and that placeholder is `{DATE}`, `{YYYY_MM}` or `{NUM}`; else nil, and no close rule applies to it."
  [template]
  (#{"DATE" "YYYY_MM" "NUM"} (pattern-key-kind template)))

(defn parameter-value
  "The value of the ordered parameter of `template` in `table-name`: a `java.time.LocalDate` for `{DATE}`, a
  `java.time.YearMonth` for `{YYYY_MM}`, a `BigInteger` for `{NUM}`. Nil when `template` has no ordered parameter, the
  name does not fit it, or the date is not a real date."
  [template table-name]
  (when-let [kind (ordered-parameter template)]
    (let [regex (pattern-regex "PARTITION" template)]
      (when-let [[_ value] (re-matches regex table-name)]
        (let [digits (str/replace value #"[-_]" "")
              part   (fn [from to] (parse-long (subs digits from to)))]
          (try
            (case kind
              "DATE"    (LocalDate/of (int (part 0 4)) (int (part 4 6)) (int (part 6 8)))
              "YYYY_MM" (YearMonth/of (int (part 0 4)) (int (part 4 6)))
              "NUM"     (biginteger digits))
            (catch DateTimeException _
              nil)))))))

(defn valid-close-rule?
  "True if the close rule `{:mode :value}` can apply to a Name Template with the ordered parameter `kind`: `LAST_N` to
  any kind, `LOOKBACK` to `DATE` and `YYYY_MM` only, with a positive `value`."
  [{:keys [mode value]} kind]
  (boolean (and kind
                (pos-int? value)
                (case mode
                  "LAST_N"   true
                  "LOOKBACK" (contains? #{"DATE" "YYYY_MM"} kind)
                  false))))

(defn open-table-ids
  "The ids of the open Tables among `tables`, the Tables (each with `:id` and `:name`) of one `PARTITION` group with the
  Name Template `template`, under the close rule `rule`, `{:mode :value}`, on the UTC date `today`:

  - `LAST_N`: the Tables with the `value` largest distinct parameter values.
  - `LOOKBACK`: the Tables whose date is on or after `today` minus `value` days, for `{DATE}`, or whose month is on or
    after the month of `today` minus `value` months, for `{YYYY_MM}`.

  A Table whose name gives no parameter value stays open. When `LOOKBACK` leaves no Table open, the Tables with the
  largest parameter value stay open, so that sync has a Table to sample. All Tables are open when `rule` is nil or
  cannot apply to `template`; see [[valid-close-rule?]]."
  [rule template tables ^LocalDate today]
  (let [kind      (ordered-parameter template)
        id->value (into {} (map (juxt :id #(parameter-value template (:name %)))) tables)]
    (if-not (valid-close-rule? rule kind)
      (into #{} (map :id) tables)
      (let [open? (case (:mode rule)
                    ;; a set of the newest values
                    "LAST_N"   (into #{} (take (:value rule)) (sort #(compare %2 %1) (distinct (keep val id->value))))
                    "LOOKBACK" (let [cutoff (case kind
                                              "DATE"    (.minusDays today (long (:value rule)))
                                              "YYYY_MM" (.minusMonths (YearMonth/from today) (long (:value rule))))]
                                 (fn [value] (not (neg? (compare value cutoff))))))]
        (or (not-empty (into #{}
                             (keep (fn [[id value]] (when (or (nil? value) (open? value)) id)))
                             id->value))
            (let [newest (first (sort #(compare %2 %1) (keep val id->value)))]
              (into #{} (keep (fn [[id value]] (when (= newest value) id))) id->value)))))))

(defn- closed-ids-fn
  "The function of a Name Template and the Tables of one `PARTITION` group that gives the ids of those Tables to close,
  under `template->rule`, the close rules of a Database by Name Template, on the UTC date `today`."
  [template->rule today]
  (fn [template tables]
    (when-let [rule (template->rule template)]
      (let [open (open-table-ids rule template tables today)]
        (into #{} (comp (map :id) (remove open)) tables)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               Declared patterns                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private key-regex
  "The regex of the value of `{KEY}` in a Table name: one word of letters and digits."
  "([A-Za-z0-9]+)")

(defn pattern-key-kind
  "The placeholder of the `PARTITION` pattern `pattern`, `\"DATE\"`, `\"YYYY_MM\"`, `\"NUM\"` or `\"KEY\"`, when the
  pattern has exactly one placeholder and it is one of these; else nil."
  [pattern]
  (let [s        (str pattern)
        [_ kind] (re-find #"\{([A-Z_]+)\}" s)]
    (when (and (= 1 (count (re-seq #"\{" s)))
               (= 1 (count (re-seq #"\}" s)))
               (contains? #{"DATE" "YYYY_MM" "NUM" "KEY"} kind))
      kind)))

(defn- valid-shard-pattern?
  "True if `pattern` is a schema name with exactly one `*` and at least one other character."
  [pattern]
  (let [s (str pattern)]
    (and (= 1 (count (filter #{\*} s))) (> (count s) 1))))

(defn pattern-error
  "Nil when `pattern` is a valid pattern of a declaration of `kind`, `\"PARTITION\"` or `\"SHARD\"`; else the message
  to show."
  [kind pattern]
  (case kind
    "PARTITION" (when-not (pattern-key-kind pattern)
                  (tru "A table name pattern needs exactly one of {0}, {1}, {2} or {3}."
                       "{DATE}" "{YYYY_MM}" "{NUM}" "{KEY}"))
    "SHARD"     (when-not (valid-shard-pattern? pattern)
                  (tru "A schema pattern needs exactly one {0} and another character." "*"))))

(defn- pattern-regex
  "The regex that a name matches when it fits the valid `pattern` of a declaration of `kind`, with one group for the
  value of the placeholder; nil for a pattern that is not valid."
  ^Pattern [kind pattern]
  (when (and pattern (nil? (pattern-error kind pattern)))
    (let [[placeholder value-regex] (if (= "PARTITION" kind)
                                      (let [k (pattern-key-kind pattern)]
                                        [#"\{[A-Z_]+\}" (get parameter-regexes k key-regex)])
                                      [#"\*" "(.+)"])
          [before after]            (str/split pattern placeholder 2)]
      (re-pattern (str (Pattern/quote (str before)) value-regex (Pattern/quote (str after)))))))

(defn pattern-key
  "The value of the placeholder of the `pattern` of a declaration of `kind` in `a-name`, a Table name for `PARTITION`
  and a schema name for `SHARD`, or nil when the name does not fit the pattern."
  [kind pattern a-name]
  (when-let [regex (pattern-regex kind pattern)]
    (second (re-matches regex (str a-name)))))

(defn- pattern-matcher
  "A predicate of a name: true when it fits the `pattern` of a declaration of `kind`. Always false for no pattern."
  [kind pattern]
  (if-let [regex (pattern-regex kind pattern)]
    (fn [a-name] (boolean (re-matches regex (str a-name))))
    (constantly false)))

(def ^:private word-regex
  "A word of a masked name: a run of characters that are not delimiters, placeholders included, or one delimiter."
  #"(?:\{[A-Z_]+\}|[^_.\-{}])+|[_.\-{}]")

(defn- suggest-partition-pattern
  "The `PARTITION` pattern of the Table names `names`, or nil. The names must have the same words except in one
  position, which becomes `{NUM}` when it holds digits only and `{KEY}` otherwise, or the same words with one date,
  year-month or hex placeholder."
  [names]
  (let [word-lists (mapv (comp vec #(re-seq word-regex %) mask-name) names)]
    (when (and (seq word-lists) (apply = (map count word-lists)))
      (let [positions (apply map vector word-lists)
            varying   (keep-indexed (fn [i words] (when (next (distinct words)) i)) positions)
            words     (case (count varying)
                        0 (first word-lists)
                        1 (let [i      (first varying)
                                values (nth positions i)]
                            (when (not-any? #(or (str/includes? % "{") (delimiters %)) values)
                              (assoc (first word-lists) i (if (every? digits? values) "{NUM}" "{KEY}"))))
                        nil)
            pattern   (some-> words str/join (str/replace "{HEX}" "{KEY}"))
            fits?     (pattern-matcher "PARTITION" pattern)]
        (when (and pattern (every? fits? names))
          pattern)))))

(defn common-prefix
  "The longest common prefix of the strings `strs`."
  [strs]
  (reduce (fn [prefix s]
            (subs prefix 0 (count (take-while true? (map = prefix s)))))
          (first strs)
          (rest strs)))

(defn- suggest-shard-pattern
  "The `SHARD` pattern of the schema names `schemas`: their common prefix, `*`, and their common suffix, when the
  prefix and the suffix have 2 or more characters together; else nil."
  [schemas]
  (let [names    (map str schemas)
        shortest (apply min (map count names))
        ;; the `*` stands for one character or more in each name
        prefix   (let [p (common-prefix names)] (subs p 0 (min (count p) (max 0 (dec shortest)))))
        suffix   (let [s (str/reverse (common-prefix (map str/reverse names)))]
                   (subs s (- (count s) (min (count s) (max 0 (- shortest (count prefix) 1))))))
        pattern  (str prefix "*" suffix)
        fits?    (pattern-matcher "SHARD" pattern)]
    (when (and (next (distinct names))
               (>= (+ (count prefix) (count suffix)) 2)
               (every? fits? names))
      pattern)))

(defn suggest-pattern
  "The pattern to suggest for a declaration of `kind` with the members `names`, Table names for `PARTITION` and schema
  names for `SHARD`, or nil when there is none."
  [kind names]
  (when (seq names)
    (case kind
      "PARTITION" (suggest-partition-pattern names)
      "SHARD"     (suggest-shard-pattern names))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Group Election                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(def intra-schema "The `schema_scope` of a group of Tables of one schema." "INTRA_SCHEMA")
(def cross-schema "The `schema_scope` of a group of Tables of more than one schema." "CROSS_SCHEMA")

(def partition-axis "The `axis` of a group of the partitions of one Table in one schema." "PARTITION")
(def shard-axis "The `axis` of a group of one Table for each schema." "SHARD")

(defn group-key
  "The `group_key` of a Conformance Group that sync found by itself, unique in a Database."
  [schema-scope schema-name name-template sig]
  (sha-256-hex (str/join "\u0000" [schema-scope (if schema-name (str "s:" schema-name) "") name-template sig])))

(defn declared-group-key
  "The `group_key` of a Conformance Group made from the declaration with `declaration-id`. It differs from every
  [[group-key]], and stays the same while the declaration and the columns of its Tables do."
  [declaration-id schema-scope schema-name name-template sig]
  (sha-256-hex (str/join "\u0000" ["declaration" (str declaration-id) schema-scope (str schema-name) name-template sig])))

(defn- group-row
  "The columns of an `INTRA_SCHEMA` group with the `group_key` `k` of the Tables `members` of the schema
  `schema-name`, without its Canonical Table."
  [k schema-name template sig members declaration-id]
  {:group_key      k
   :schema_scope   intra-schema
   :schema_name    schema-name
   :name_template  template
   :col_sig        sig
   :member_count   (count members)
   :axis           partition-axis
   :declaration_id declaration-id})

(defn- elect
  "The Canonical Table among `candidates`, which are in the order of preference. Prefers a visible, open candidate
  (one with no `:closed?`), then a visible one, then any. Among the candidates of one preference, the stored Canonical
  Table `stored-id` stays, so that a new Table that fits a group is attached and not sampled; else the first one is
  elected."
  [candidates stored-id]
  (let [pick (fn [pred]
               (or (some #(when (and (= stored-id (:id %)) (pred %)) %) candidates)
                   (first (filter pred candidates))))]
    (or (pick (every-pred :visible? (complement :closed?)))
        (pick :visible?)
        (first candidates))))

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
  Template `template`, two or more. `closed-ids` gives the ids of the Tables of one `PARTITION` group to close.

  For the Tables of a `SHARD` declaration, `opts` holds its `:declaration-id`, which every group of the cluster carries,
  and its `:sample-schema`, whose Table is the Canonical Table of the `SHARD` group when it can be. `opts` also holds
  `:partitions`, a map from `[template schema]` to all the Tables with that Name Template in that schema, whatever
  their Field Signature: a close rule counts them all, so that `LAST_N` keeps N Tables open after a column change."
  [sig template tables key->stored-canonical closed-ids {:keys [declaration-id sample-schema partitions]}]
  (let [in-cluster?    (into #{} (map :id) tables)
        closed         (into #{}
                             (comp (filter (comp next val))
                                   (mapcat (fn [[schema schema-tables]]
                                             (closed-ids template (get partitions [template schema] schema-tables))))
                                   (filter in-cluster?))
                             (group-by :schema tables))
        tables         (map #(cond-> % (closed (:id %)) (assoc :closed? true)) tables)
        schema->tables (group-by :schema tables)
        intra          (into {}
                             (keep (fn [[schema schema-tables]]
                                     (when (next schema-tables)
                                       (let [k (group-key intra-schema schema template sig)]
                                         [schema (assoc (group-row k schema template sig schema-tables declaration-id)
                                                        :canonical (elect (sort compare-name-desc schema-tables)
                                                                          (key->stored-canonical k)))]))))
                             schema->tables)
        cross?         (next schema->tables)
        cross-key      (if declaration-id
                         (declared-group-key declaration-id cross-schema nil template sig)
                         (group-key cross-schema nil template sig))
        ;; one candidate for each schema: the Canonical Table of its INTRA_SCHEMA subgroup, or its only Table
        candidates     (for [[schema schema-tables] schema->tables]
                         (or (get-in intra [schema :canonical]) (first schema-tables)))
        sample         (when sample-schema
                         (some #(when (= sample-schema (:schema %)) %) candidates))
        global         (when cross?
                         (elect (sort compare-schema-asc-name-desc candidates)
                                (if sample (:id sample) (key->stored-canonical cross-key))))]
    {:closed closed
     :groups (cond-> (mapv (fn [group] (-> group
                                           (assoc :canonical_table_id (:id (:canonical group)))
                                           (dissoc :canonical)))
                           (vals intra))
               cross? (conj (assoc (group-row cross-key nil template sig tables declaration-id)
                                   :schema_scope       cross-schema
                                   :axis               shard-axis
                                   :canonical_table_id (:id global))))
     :tables (into {}
                   (map (fn [{:keys [id schema]}]
                          (let [canonical (get-in intra [schema :canonical])
                                fp-table  (:id (or global canonical))]
                            [id {:group_key    (if canonical (get-in intra [schema :group_key]) cross-key)
                                 :fp-table     (when (not= id fp-table) fp-table)
                                 ;; WARNING: `canonical` is a Table of the same schema. Never use `global` here.
                                 :values-table (when (and canonical (not= id (:id canonical)))
                                                 (:id canonical))
                                 ;; the Table of the `SHARD` group whose Fields hold the marks and the FieldValues
                                 ;; of the Shared Fields; for the Canonical Table, itself
                                 :shared-table (when cross? (:id global))}])))
                   tables)}))

(def ^:private max-name-template-length
  "The length of the `name_template` column of a TableConformanceGroup."
  254)

(defn- automatic-plans
  "The plans of [[cluster-plan]] for `tables`: the clusters of the Tables with the same Field Signature and Name
  Template, two or more. `opts` goes to [[cluster-plan]]."
  [tables key->stored-canonical closed-ids opts]
  (let [sig->tables    (group-by :sig (filter :sig tables))
        sig->templates (update-vals sig->tables #(name-templates (map :name %)))
        template-of    (fn [{:keys [sig] table-name :name}] (get-in sig->templates [sig table-name]))
        opts           (assoc opts :partitions (group-by (juxt template-of :schema) (mapcat val sig->tables)))]
    (for [[sig sig-tables]   (sort-by key sig->tables)
          [template cluster] (sort-by key (group-by template-of sig-tables))
          ;; a Name Template can be longer than a Table name; one that does not fit its column makes no group
          :when              (and (next cluster) (<= (count template) max-name-template-length))]
      (cluster-plan sig template (sort-by :id cluster) key->stored-canonical closed-ids opts))))

(defn- partition-claim
  "The Tables among `tables` that the `PARTITION` declaration `declaration` names: its members, and, when `auto_add`
  is set, the Tables of its schema whose name fits its pattern."
  [{:keys [schema_name pattern auto_add members]} tables]
  (let [member? (set members)
        fits?   (if auto_add (pattern-matcher "PARTITION" pattern) (constantly false))]
    (filterv (fn [{:keys [id schema] table-name :name}]
               (and (= schema_name schema)
                    (or (member? id) (fits? table-name))))
             tables)))

(defn- shard-claim
  "The schemas among `schemas` that the `SHARD` declaration `declaration` names: its members, and, when `auto_add` is
  set, the schemas whose name fits its pattern."
  [{:keys [pattern auto_add members]} schemas]
  (let [member? (set members)
        fits?   (if auto_add (pattern-matcher "SHARD" pattern) (constantly false))]
    (filterv (fn [schema] (or (member? schema) (fits? schema))) schemas)))

(defn claim-declarations
  "A map from the id of each of `declarations` to the Tables among `tables` that it claims, which automatic grouping
  leaves out. The `PARTITION` declarations claim first, in id order, then the `SHARD` declarations, in id order, the
  Tables of their schemas that no `PARTITION` declaration claimed. A Table or a schema that an earlier declaration
  claimed is not claimed again."
  [declarations tables]
  (let [sorted          (sort-by :id declarations)
        [claims taken]  (reduce (fn [[claims taken] declaration]
                                  (let [claimed (into [] (remove (comp taken :id)) (partition-claim declaration tables))]
                                    [(assoc claims (:id declaration) claimed) (into taken (map :id) claimed)]))
                                [{} #{}]
                                (filter #(= "PARTITION" (:kind %)) sorted))
        free            (remove (comp taken :id) tables)
        schemas         (distinct (keep :schema free))
        [claims _]      (reduce (fn [[claims taken-schemas] declaration]
                                  (let [claimed (set (remove taken-schemas (shard-claim declaration schemas)))]
                                    [(assoc claims (:id declaration) (filterv (comp claimed :schema) free))
                                     (into taken-schemas claimed)]))
                                [claims #{}]
                                (filter #(= "SHARD" (:kind %)) sorted))]
    claims))

(defn- most-common-sig
  "The Field Signature of the most `tables`; on a tie, the one of the Table with the largest name."
  [tables]
  (let [freq (frequencies (map :sig tables))]
    (:sig (first (sort-by (comp - freq :sig) (sort compare-name-desc tables))))))

(defn suggest-sample
  "The Table among `tables`, each with `:id`, `:name`, `:sig` and `:visible?`, to suggest as the sample of a
  declaration: one with the most common Field Signature, visible when it can be, with the largest name; nil when no
  Table has a Field Signature."
  [tables]
  (let [tables (filter :sig tables)
        sig    (most-common-sig tables)]
    (elect (sort compare-name-desc (filter #(= sig (:sig %)) tables)) nil)))

(defn declaration-tables
  "The Tables among `tables` that `declaration` names, whether or not an earlier declaration claims them (see
  [[claim-declarations]]): for `PARTITION`, its members and, with `auto_add`, the Tables of its schema that fit its
  pattern; for `SHARD`, the Tables of its schemas and, with `auto_add`, of the schemas that fit its pattern."
  [declaration tables]
  (if (= "PARTITION" (:kind declaration))
    (partition-claim declaration tables)
    (let [schemas (set (shard-claim declaration (distinct (keep :schema tables))))]
      (filterv (comp schemas :schema) tables))))

(defn- declared-partition-plan
  "The plan of the `PARTITION` declaration `declaration` over `tables`, the Tables it claims: one `INTRA_SCHEMA` group
  of the Tables with the Field Signature of the sample, two or more, else nothing. The sample is the
  `sample_table_id` of the declaration when it is a visible Table among `tables`, else the Table with the most common
  Field Signature and the largest name."
  [{:keys [id pattern sample_table_id schema_name] declaration-name :name} tables key->stored-canonical closed-ids]
  (let [tables   (filter :sig tables)
        sample   (some #(when (and (= sample_table_id (:id %)) (:visible? %)) %) tables)
        sig      (or (:sig sample) (most-common-sig tables))
        members  (sort-by :id (filter #(= sig (:sig %)) tables))
        template (or pattern declaration-name)]
    (when (next members)
      (let [k         (declared-group-key id intra-schema schema_name template sig)
            closed    (set (closed-ids template members))
            members   (map #(cond-> % (closed (:id %)) (assoc :closed? true)) members)
            canonical (:id (elect (sort compare-name-desc members) (or (:id sample) (key->stored-canonical k))))]
        {:closed closed
         :groups [(assoc (group-row k schema_name template sig members id) :canonical_table_id canonical)]
         :tables (into {}
                       (map (fn [{table-id :id}]
                              (let [source (when (not= table-id canonical) canonical)]
                                [table-id {:group_key k :fp-table source :values-table source :shared-table nil}])))
                       members)}))))

(defn- declared-plans
  "The plans of the declaration `declaration` over `tables`, the Tables it claims. A `SHARD` declaration groups its
  Tables as automatic grouping does, with its id on every group."
  [declaration tables key->stored-canonical closed-ids]
  (if (= "PARTITION" (:kind declaration))
    (some-> (declared-partition-plan declaration tables key->stored-canonical closed-ids) vector)
    (automatic-plans tables key->stored-canonical closed-ids {:declaration-id (:id declaration)
                                                              :sample-schema  (:sample_schema declaration)})))

(defn plan-groups
  "The Conformance Groups of `tables`, the active Tables of one Database, each a map with `:id`, `:name`, `:schema`,
  `:sig` (its Field Signature, or nil) and `:visible?`. `key->stored-canonical` maps the `group_key` of each stored
  group to its Canonical Table id. `closed-ids`, a function of a Name Template and the Tables of one `PARTITION` group,
  gives the ids of those Tables to close; by default none. `declarations`, the TableGroupDeclarations of the
  Database, make their groups first; the Tables they claim are left out of automatic grouping (see
  [[claim-declarations]]).

  Returns `:groups`, the group rows with no `:db_id`; `:tables`, a map from the id of each Table in a group to
  `:group_key`, `:fp-table` (the Table whose Fields hold its fingerprints, or nil when it holds its own),
  `:values-table` (the Table of the same schema whose FieldValues it shows, or nil) and `:shared-table` (the Canonical
  Table of its `SHARD` group, or nil); and `:closed`, the set of the ids of the Tables to close. A Table to close is
  the Canonical Table of a group only when the group has no open, visible Table."
  ([tables key->stored-canonical]
   (plan-groups tables key->stored-canonical (constantly nil)))
  ([tables key->stored-canonical closed-ids]
   (plan-groups tables key->stored-canonical closed-ids []))
  ([tables key->stored-canonical closed-ids declarations]
   (let [id->declaration (u/index-by :id declarations)
         claims          (claim-declarations declarations tables)
         claimed         (into #{} (comp (mapcat val) (map :id)) claims)
         plans           (concat
                          (mapcat (fn [[declaration-id claimed-tables]]
                                    (declared-plans (id->declaration declaration-id) claimed-tables
                                                    key->stored-canonical closed-ids))
                                  (sort-by key claims))
                          (automatic-plans (remove (comp claimed :id) tables) key->stored-canonical closed-ids {}))]
     {:groups (into [] (mapcat :groups) plans)
      :tables (into {} (map :tables) plans)
      :closed (into #{} (mapcat :closed) plans)})))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    Writing                                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- key-type?
  "True if `semantic-type` is a primary key or a foreign key, which sync sets from the constraints of each Table."
  [semantic-type]
  (boolean (and semantic-type (or (isa? semantic-type :type/PK) (isa? semantic-type :type/FK)))))

(defn- presentation-changes
  "The values of `columns` of the Field `source` that the Field `target` does not hold."
  [source target columns]
  (into {}
        (keep (fn [column]
                (when (and (not= (get source column) (get target column))
                           (not (and (= :semantic_type column)
                                     (or (key-type? (:semantic_type source)) (key-type? (:semantic_type target))))))
                  [column (get source column)])))
        columns))

(defenterprise share-presentation!
  "Give each target Field of `pairs`, `[target-field-id source-field-id]`, the values of `columns`, some of
  [[sync/presentation-columns]], of its source Field, as user values, so that sync does not change them. Writes only
  the values that differ."
  :feature :conformance-sync
  :fallback :oss
  [pairs columns]
  (when (and (seq pairs) (seq columns))
    (let [id->field (u/index-by :id (conformance-sync.db/fields-with-ids (into [] (comp cat (distinct)) pairs)))]
      (field-user-settings/upsert-field-user-settings-for-fields!
       (into []
             (keep (fn [[target-id source-id]]
                     (let [target  (id->field target-id)
                           source  (id->field source-id)
                           changes (when (and target source) (presentation-changes source target columns))]
                       (when (seq changes)
                         [target changes]))))
             pairs))))
  nil)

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
             (conformance-sync.db/conformance-fields-reducible database-id)))

(defn- save-groups!
  "Create and update the group rows so that they are `desired`, and return a map from `group_key` to group id. The
  stale groups stay until [[delete-stale-groups!]]."
  [database-id stored desired]
  (let [key->stored (u/index-by :group_key stored)
        creates     (into [] (comp (remove (comp key->stored :group_key)) (map #(assoc % :db_id database-id))) desired)
        updates     (into []
                          (keep (fn [{:keys [group_key canonical_table_id member_count axis declaration_id]}]
                                  (when-let [group (key->stored group_key)]
                                    (when (or (not= canonical_table_id (:canonical_table_id group))
                                              (not= member_count (:member_count group))
                                              (not= axis (:axis group))
                                              (not= declaration_id (:declaration_id group)))
                                      {:id                 (:id group)
                                       :canonical_table_id canonical_table_id
                                       :member_count       member_count
                                       :axis               axis
                                       :declaration_id     declaration_id}))))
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
    (let [id->old (u/index-by :id (conformance-sync.db/field-fingerprints (mapv second pairs)))]
      (sync/update-fields!
       (for [[new-id old-id] pairs
             :let            [{:keys [fingerprint fingerprint_version last_analyzed]} (id->old old-id)]
             :when           fingerprint]
         {:id new-id :fingerprint fingerprint :fingerprint_version fingerprint_version :last_analyzed last_analyzed})))))

(defn- copy-field-values!
  "Give each new Field of `pairs`, `[new-field-id old-source-field-id]`, a copy of the full FieldValues of its old
  source Field, when it has some. WARNING: the two Fields of a pair are in the same schema, or the new Field is a
  Shared Field; see [[chunk-field-changes]]."
  [pairs]
  (when (seq pairs)
    (let [field-id->values (u/index-by :field_id (conformance-sync.db/full-field-values (mapv second pairs)))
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
        (sync/save-field-values-changes! (mapv (comp :field_id :create) changes) changes)))))

(defn- chunk-field-changes
  "The pointer changes of the Fields of the Tables with `table-ids`: `:rows` to write, `:fingerprints` and `:values`,
  the pairs of a Field that stops being a Member Field and its old Canonical Field, and `:presentation`, the pairs of
  a Field that becomes a Shared Field and the Field of the Canonical Table with its path."
  [{:keys [id->table id->sig id->stored-group plan]} table-ids]
  (let [table-plan  (fn [table-id] (get-in plan [:tables table-id]))
        targets     (into #{} (mapcat (comp (juxt :fp-table :values-table :shared-table) table-plan)) table-ids)
        id->fields  (group-by :table_id (conformance-sync.db/conformance-fields-of-tables
                                         (vec (disj (into targets table-ids) nil))))
        path->id    (fn [table-id] (update-vals (path->field (id->fields table-id)) :id))
        ;; the marks are read from the Canonical Table of the `SHARD` group: a Table that joins the group takes them
        path->shared (fn [table-id]
                       (into {}
                             (keep (fn [[path {:keys [id is_shared]}]] (when is_shared [path id])))
                             (path->field (id->fields table-id))))]
    (apply merge-with into
           {:rows [] :fingerprints [] :values [] :presentation []}
           (for [table-id table-ids
                 :let     [fields       (id->fields table-id)
                           paths        (field-paths fields)
                           fp-ids       (path->id (:fp-table (table-plan table-id)))
                           value-ids    (path->id (:values-table (table-plan table-id)))
                           shared-ids   (path->shared (:shared-table (table-plan table-id)))
                           ;; a Table keeps the analysis of its old group only when its columns did not change
                           unchanged?   (= (id->sig table-id)
                                           (:col_sig (id->stored-group (:conformance_group_id (id->table table-id)))))]
                 {:keys [id canonical_field_id values_source_field_id is_customized is_shared fingerprint_version]} fields
                 :let     [path         (paths id)
                           canonical-id (get fp-ids path)
                           shared-id    (get shared-ids path)
                           shared?      (some? shared-id)
                           ;; WARNING: only a Shared Field takes a source of another schema
                           source-id    (cond
                                          shared?       (when (not= shared-id id) shared-id)
                                          is_customized nil
                                          :else         (get value-ids path))]]
             {:rows         (when (or (not= canonical-id canonical_field_id)
                                      (not= source-id values_source_field_id)
                                      (not= shared? (boolean is_shared)))
                              [{:id                     id
                                :canonical_field_id     canonical-id
                                :values_source_field_id source-id
                                :is_shared              shared?}])
              :fingerprints (when (and unchanged? canonical_field_id (nil? canonical-id)
                                       (zero? (or fingerprint_version 0)))
                              [[id canonical_field_id]])
              ;; a Field that leaves its `SHARD` group does not keep the list of the Shared Field: the list holds
              ;; values of other schemas
              :values       (when (and unchanged? values_source_field_id (nil? source-id) (not is_customized)
                                       (or shared? (not is_shared)))
                              [[id values_source_field_id]])
              :presentation (when (and shared? (not is_shared) (not= shared-id id))
                              [[id shared-id]])}))))

(defn- sync-field-pointers!
  "Set `canonical_field_id` and `values_source_field_id` of the Fields of the Tables with `table-ids`, a chunk of
  Tables at a time, and return the number of Fields changed."
  [context table-ids]
  (transduce (map (fn [chunk]
                    (let [{:keys [rows fingerprints values presentation]} (chunk-field-changes context (vec chunk))]
                      (copy-fingerprints! fingerprints)
                      (copy-field-values! values)
                      (field/set-conformance-pointers! rows)
                      (share-presentation! presentation sync/presentation-columns)
                      (count rows))))
             +
             0
             (partition-all tables-per-chunk table-ids)))

(defn- set-closed-at!
  "Give `closed_at` = now to each of `tables` whose id is in `closed` and that has none, and clear it on the others,
  and return the number of Tables changed.

  This runs in the last step of metadata sync, so a Table that closes now had its last metadata read earlier in this
  run. Its analysis and FieldValues were already the ones of the Canonical Table of its group (see [[elect]]), which
  stays open."
  [tables closed]
  (let [now  (OffsetDateTime/now ZoneOffset/UTC)
        rows (into []
                   (keep (fn [{:keys [id closed_at]}]
                           (cond
                             (and (closed id) (nil? closed_at))       {:id id :closed_at now}
                             (and (not (closed id)) (some? closed_at)) {:id id :closed_at nil})))
                   tables)]
    (table/set-conformance-columns! rows)
    (count rows)))

(defenterprise sync-conformance-groups!
  "Group the active Tables of `database` into Conformance Groups and set the pointers of their Tables and Fields.

  Handles these changes since the last sync, with no warehouse query:

  1. The Canonical Table is dropped or hidden: the next visible Table, largest name first, is elected, takes the
     fingerprints and FieldValues of the old Canonical Fields, and the other Member Fields point to its Fields.
  2. A new Table has more columns than the group: its Field Signature differs, so it stays alone until a second
     Table has the same signature.
  3. The columns of a Member Table change: the Table leaves the group, its pointers are cleared, and analysis
     fingerprints it.
  4. A group has one Table left: the Table keeps the fingerprints and FieldValues, and the group is deleted.
  5. A Table of a `PARTITION` group leaves the open set of the close rule of its Name Template: it gets `closed_at`,
     and the next syncs do not read it. A Table in the open set, or with no rule, loses `closed_at`. The Canonical
     Table of a group is an open Table whenever the group has one; see [[open-table-ids]].
  6. A declaration is created, changed or deleted: its groups are made, changed or deleted, and its Tables join or
     leave automatic grouping; see [[plan-groups]]."
  :feature :conformance-sync
  :fallback :oss
  [database]
  (let [database-id (u/the-id database)
        tables      (conformance-sync.db/conformance-tables database-id)
        id->sig     (table-sigs database-id)
        stored      (conformance-sync.db/conformance-groups database-id)
        rules       (u/index-by :name_template (conformance-sync.db/close-rules database-id))
        plan        (plan-groups (map (fn [{:keys [id visibility_type] :as table}]
                                        (assoc table :sig (id->sig id) :visible? (nil? visibility_type)))
                                      tables)
                                 (into {} (map (juxt :group_key :canonical_table_id)) stored)
                                 (closed-ids-fn rules (LocalDate/now ZoneOffset/UTC))
                                 (conformance-sync.db/declarations database-id))
        key->id     (save-groups! database-id stored (:groups plan))
        group-id    (fn [table-id] (some-> (get-in plan [:tables table-id :group_key]) key->id))
        table-rows  (into []
                          (keep (fn [{:keys [id conformance_group_id]}]
                                  (when (not= conformance_group_id (group-id id))
                                    {:id id :conformance_group_id (group-id id)})))
                          tables)
        ;; the Tables that are in a group now, were in a group, or still have Fields with pointers
        affected    (sort (into (conformance-sync.db/table-ids-with-conformance-pointers database-id)
                                (comp (filter (some-fn :conformance_group_id (comp (:tables plan) :id))) (map :id))
                                tables))
        fields      (sync-field-pointers! {:id->table        (u/index-by :id tables)
                                           :id->sig          id->sig
                                           :id->stored-group (u/index-by :id stored)
                                           :plan             plan}
                                          affected)]
    (table/set-conformance-columns! table-rows)
    (let [deleted (delete-stale-groups! stored (:groups plan))
          closed  (set-closed-at! tables (:closed plan))]
      (log/debugf "Conformance groups of Database %d: %d groups, %d deleted, %d Tables and %d Fields changed, %d Tables closed or opened"
                  database-id (count (:groups plan)) deleted (count table-rows) fields closed)
      {:total-groups   (count (:groups plan))
       :deleted-groups deleted
       :updated-tables (+ (count table-rows) closed)
       :updated-fields fields})))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Attaching One New Table                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- matching-group
  "The stored group that the new `table` with the Field Signature `sig` fits: the `INTRA_SCHEMA` group of its schema,
  else the `CROSS_SCHEMA` group. A Table of a new schema that fits only an `INTRA_SCHEMA` group of another schema is
  left for the next full sync, which creates the `CROSS_SCHEMA` group. So is a Table that a declaration claims, and
  no Table joins a group made from a declaration here."
  [table sig]
  (let [groups (filter (fn [{:keys [col_sig name_template canonical_table_id declaration_id]}]
                         (and (= sig col_sig)
                              (nil? declaration_id)
                              canonical_table_id
                              (not= canonical_table_id (:id table))
                              (template-matches? name_template (:name table))))
                       (conformance-sync.db/conformance-groups (:db_id table)))
        claimed? (seq (mapcat val (claim-declarations (conformance-sync.db/declarations (:db_id table)) [table])))]
    (when-not claimed?
      (or (some #(when (and (= intra-schema (:schema_scope %)) (= (:schema table) (:schema_name %))) %) groups)
          (some #(when (= cross-schema (:schema_scope %)) %) groups)))))

(defn- propagate-field-classification!
  "Copy the semantic type and `has_field_values` in `rows`, each the `:id` of a Member Field with the values of its
  Canonical Field, onto the Member Fields, leaving the columns a user set."
  [rows]
  (when (seq rows)
    (sync/update-fields-by-id-unless-user-set!
     (into {} (map (fn [{:keys [id semantic_type has_field_values]}]
                     [id {:semantic_type semantic_type :has_field_values has_field_values}]))
           rows))))

(defenterprise attach-table!
  "Attach the new `table`, whose Fields are synced, to the stored Conformance Group it fits: set its pointers and copy
  the semantic type and `has_field_values` of the Canonical Fields. Returns true if the Table is attached, in which
  case it needs no analysis. Runs no warehouse query."
  :feature :conformance-sync
  :fallback :oss
  [table]
  (let [table-id (u/the-id table)
        fields   (conformance-sync.db/conformance-fields-of-tables [table-id])
        sig      (col-sig fields)
        group    (when sig (matching-group table sig))]
    (if-not group
      false
      (let [intra?       (= intra-schema (:schema_scope group))
            paths        (field-paths fields)
            path->canon  (path->field (conformance-sync.db/conformance-fields-of-tables [(:canonical_table_id group)]))
            rows         (for [{:keys [id]} fields
                               :let         [canon (path->canon (paths id))]
                               :when        canon]
                           (let [global-id (or (:canonical_field_id canon) (:id canon))
                                 shared?   (boolean (:is_shared canon))]
                             {:id                     id
                              ;; one pointer only: the Canonical Field of an INTRA_SCHEMA subgroup can itself point
                              ;; to the global Canonical Field
                              :canonical_field_id     global-id
                              ;; a Shared Field shows the FieldValues of the Canonical Field of the `SHARD` group
                              :values_source_field_id (cond
                                                        shared? global-id
                                                        intra?  (:id canon))
                              :is_shared              shared?}))]
        (field/set-conformance-pointers! (vec rows))
        (share-presentation! (into [] (comp (filter :is_shared) (map (juxt :id :values_source_field_id))) rows)
                             sync/presentation-columns)
        (table/set-conformance-columns! [{:id table-id :conformance_group_id (:id group)}])
        (table-conformance-group/update-table-conformance-groups!
         [{:id (:id group) :member_count (inc (:member_count group))}])
        (propagate-field-classification! (conformance-sync.db/classification-to-propagate-for-tables [table-id]))
        true))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      Analysis and FieldValues of a group                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(defenterprise propagate-classification!
  "Copy the semantic type and `has_field_values` of the Canonical Fields onto the Member Fields of the Tables with
  `table-ids`, or of all the Tables of the Database with `database-id` when `table-ids` is nil, leaving the columns a
  user set."
  :feature :conformance-sync
  :fallback :oss
  [database-id table-ids]
  (propagate-field-classification! (if table-ids
                                     (conformance-sync.db/classification-to-propagate-for-tables (vec table-ids))
                                     (conformance-sync.db/classification-to-propagate-for-database database-id)))
  nil)

(defenterprise propagate-entity-types!
  "Copy the entity type of the Canonical Table of each Conformance Group of the Database with `database-id` onto its
  Member Tables, unless a user set it."
  :feature :conformance-sync
  :fallback :oss
  [database-id]
  (when-let [rows (seq (conformance-sync.db/entity-types-to-propagate database-id))]
    (sync/update-tables-unless-user-set!
     (mapv (fn [{:keys [entity_type] :as table}] [table {:entity_type entity_type}]) rows)))
  nil)

(defenterprise member-table-ids
  "The ids, among `table-ids`, of the Member Tables: the Tables of a group that are not its Canonical Table."
  :feature :conformance-sync
  :fallback :oss
  [table-ids]
  (conformance-sync.db/member-table-ids (vec table-ids)))

(def ^:private shard-scan-limit
  "The number of Tables of an `INTRA_SCHEMA` Conformance Group, largest names first, that the FieldValues scan of its
  Canonical Fields reads. Also the number of Tables of other schemas that the scan of its Shared Fields reads."
  3)

(defenterprise scan-sources
  "The Tables to scan for the FieldValues of the Canonical Tables among `tables`, by Canonical Table id: for the
  Canonical Table of an `INTRA_SCHEMA` Conformance Group, the [[shard-scan-limit]] newest Tables of the group, each a
  map of the `:table` and the `:fields` that show the FieldValues of the Fields in `table-id->fields`. For the
  Canonical Table of a `SHARD` group with Shared Fields, also itself and [[shard-scan-limit]] Tables of other schemas,
  with their Shared Fields only. A Table that is not such a Canonical Table has no entry and is scanned alone."
  :feature :conformance-sync
  :fallback :oss
  [tables table-id->fields]
  (let [scanned? (comp seq table-id->fields :id)
        tables   (filterv scanned? tables)]
    (if (empty? tables)
      {}
      (let [intra       (conformance-sync.db/intra-schema-scan-tables (mapv :id tables) shard-scan-limit)
            shared      (conformance-sync.db/shared-field-scan-tables (mapv :id tables) shard-scan-limit)
            id->table   (u/index-by :id tables)
            listed?     (into #{} (map (juxt :id :canonical_table_id)) intra)
            ;; the Canonical Table itself, when the Tables of other schemas are its only other sources
            own         (into []
                              (comp (map :canonical_table_id)
                                    (distinct)
                                    (remove #(listed? [% %]))
                                    (map #(assoc (id->table %) :canonical_table_id %)))
                              shared)
            scan-tables (concat own intra shared)
            others      (remove #(= (:id %) (:canonical_table_id %)) scan-tables)
            id->fields  (group-by :table_id
                                  (conformance-sync.db/fields-delegating-values-to
                                   (mapv :id others)
                                   (into [] (comp (mapcat (comp table-id->fields :canonical_table_id)) (map :id)) others)))]
        (update-vals (group-by :canonical_table_id scan-tables)
                     (fn [group-tables]
                       (mapv (fn [table] {:table (dissoc table :canonical_table_id) :fields (id->fields (:id table))})
                             group-tables)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Shared Fields                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn cluster
  "The Database, Name Template, Field Signature and declaration of `group`: the groups of one cluster share them. The
  `CROSS_SCHEMA` group of a cluster stands over its `INTRA_SCHEMA` groups."
  [group]
  ((juxt :db_id :name_template :col_sig :declaration_id) group))

(defenterprise shared-field-scope
  "What a mark of `field` as a Shared Field reaches, or nil when its Table is in no `SHARD` Conformance Group: the
  `:group`, its `:tables`, the `:field-ids` of the Fields of those Tables with the path of `field`, and the
  `:canonical-field-id`, the one of them in the Canonical Table of the group. Runs no warehouse query."
  :feature :conformance-sync
  :fallback :oss
  [field]
  (let [table  (conformance-sync.db/conformance-table (:table_id field))
        groups (when (:conformance_group_id table) (conformance-sync.db/conformance-groups (:db_id table)))
        own    (some #(when (= (:id %) (:conformance_group_id table)) %) groups)
        same?  (fn [group] (= (cluster own) (cluster group)))
        group  (when own
                 (some #(when (and (= shard-axis (:axis %)) (same? %)) %) groups))]
    (when group
      (let [tables      (conformance-sync.db/tables-of-conformance-groups (into [] (comp (filter same?) (map :id)) groups))
            id->fields  (group-by :table_id (conformance-sync.db/conformance-fields-of-tables (mapv :id tables)))
            path        (get (field-paths (id->fields (:table_id field))) (:id field))
            field-at    (fn [table-id] (:id (get (path->field (id->fields table-id)) path)))
            canonical   (field-at (:canonical_table_id group))]
        (when (and path canonical)
          {:group              group
           :tables             tables
           :field-ids          (into [] (keep (comp field-at :id)) tables)
           :canonical-field-id canonical})))))

(defenterprise set-field-shared!
  "Mark the Fields of `scope`, from [[shared-field-scope]], as one Shared Field, or as Per-Table Fields when `shared?`
  is false. A Shared Field shows the FieldValues of the Canonical Field of the `SHARD` group and is not customized.
  A Per-Table Field shows again the FieldValues of the Canonical Field of the `INTRA_SCHEMA` group of its own schema,
  when it has one. Runs no warehouse query.

  WARNING: a mark shares FieldValues across schemas. The caller checks that the current user can manage the metadata
  of every Table of `scope`."
  :feature :conformance-sync
  :fallback :oss
  [{:keys [group tables field-ids canonical-field-id]} shared?]
  (if shared?
    (field/set-conformance-pointers!
     (mapv (fn [id] {:id                     id
                     :is_shared              true
                     :is_customized          false
                     :values_source_field_id (when (not= id canonical-field-id) canonical-field-id)})
           field-ids))
    (let [id->group     (u/index-by :id (conformance-sync.db/conformance-groups (:db_id group)))
          fields        (conformance-sync.db/conformance-fields-of-tables (mapv :id tables))
          id->field     (u/index-by :id fields)
          table->fields (group-by :table_id fields)
          path-of       (memoize (fn [table-id] (field-paths (table->fields table-id))))
          at-path       (memoize (fn [table-id] (path->field (table->fields table-id))))
          id->table     (u/index-by :id tables)
          ;; the Field with the path of `field` in the Canonical Table of the `INTRA_SCHEMA` group of its Table
          intra-source  (fn [{:keys [id table_id]}]
                          (let [{:keys [schema_scope canonical_table_id]}
                                (id->group (:conformance_group_id (id->table table_id)))
                                path (get (path-of table_id) id)]
                            (when (and (= intra-schema schema_scope)
                                       canonical_table_id
                                       (not= canonical_table_id table_id))
                              (:id (get (at-path canonical_table_id) path)))))]
      (field/set-conformance-pointers!
       (mapv (fn [id] {:id id :is_shared false :values_source_field_id (intra-source (id->field id))})
             field-ids))))
  nil)

(defenterprise shared-field-ids
  "The ids, among `field-ids`, of the Shared Fields."
  :feature :conformance-sync
  :fallback :oss
  [field-ids]
  (conformance-sync.db/shared-field-ids (vec field-ids)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Group summaries                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- group-summary
  [group]
  (select-keys group [:id :schema_scope :axis :member_count :canonical_table_id :declaration_id]))

(defn conformance-group-summaries
  "For each of the TableConformanceGroups with `group-ids`, by id: its `:id`, `:schema_scope`, `:axis`,
  `:member_count`, `:canonical_table_id` and `:declaration_id`, and under `:tenant_group` the same of the `SHARD` group
  of its Tables, which is the group itself or the `CROSS_SCHEMA` group over it, or nil. Two queries."
  [group-ids]
  (if (empty? group-ids)
    {}
    (let [groups  (conformance-sync.db/groups-with-ids (set group-ids))
          shards  (when (seq groups)
                    (conformance-sync.db/shard-groups-with-signatures (into #{} (map :db_id) groups)
                                                                      (into #{} (map :col_sig) groups)))
          shard   (u/index-by cluster shards)]
      (into {}
            (map (fn [group]
                   [(:id group) (assoc (group-summary group) :tenant_group (some-> (shard (cluster group)) group-summary))]))
            groups))))

(defenterprise hydrate-conformance-groups
  "`tables` with, for each Table in a Conformance Group, its summary under `:conformance_group`; see
  [[conformance-group-summaries]]. No query runs when no Table is in a group."
  :feature :conformance-sync
  :fallback :oss
  [tables]
  (let [id->group (conformance-group-summaries (into #{} (keep :conformance_group_id) tables))]
    (if (empty? id->group)
      tables
      (mapv (fn [table]
              (if-let [group (some-> (:conformance_group_id table) id->group)]
                (assoc table :conformance_group group)
                table))
            tables))))
