(ns metabase.lib.required-filter
  "A Table's required filter and default segment: finding a query whose first stage has no filter on the required field,
  and adding the defaults to a new query."
  (:require
   #?@(:clj  ([java-time.api :as t]
              [metabase.util.date-2 :as u.date])
       :cljs ([metabase.util.time :as u.time]))
   [metabase.lib.fe-util :as lib.fe-util]
   [metabase.lib.filter :as lib.filter]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.remove-replace :as lib.remove-replace]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.literal :as lib.schema.literal]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.temporal-bucket :as lib.temporal-bucket]
   [metabase.lib.util :as lib.util]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.util.performance :as perf]))

(mr/def ::violation
  "A query that starts from `:table` has no first-stage filter on `:field`, the Table's required field."
  [:map
   [:table ::lib.schema.metadata/table]
   [:field ::lib.schema.metadata/column]])

(defn- starting-table
  "The metadata of the Table that the first stage of `query` reads from, or nil when it does not read from a Table."
  [query]
  (when-let [table-id (lib.util/source-table-id query)]
    (lib.metadata.protocols/table (lib.metadata/->metadata-provider query) table-id)))

(defn- required-field
  "The required field of `table`, or nil when the Table has none or the field is inactive, sensitive, retired or a field
  of another Table."
  [query table]
  (when-let [field-id (:required-filter-field-id table)]
    (when-let [field (lib.metadata/field query field-id)]
      (when (and (= (:table-id field) (:id table))
                 ((lib.metadata.protocols/active-column-pred) field))
        field))))

(defn- refers-to-field?
  "Whether `filter-clause` has a `:field` ref anywhere inside it to `field` as a column of the starting Table. A ref
  with a `:join-alias` or a `:source-field` is to a joined copy of the field."
  [filter-clause field]
  (let [own-column? (fn [opts] (not (or (:join-alias opts) (:source-field opts))))
        field-key?  #{(:id field) (:name field)}]
    (boolean (match/match-one filter-clause
               [:field (_ :guard own-column?) (_ :guard field-key?)] true))))

(mu/defn required-filter-violation :- [:maybe ::violation]
  "Returns the starting Table and its required field when `query` starts from a Table whose required filter is in
  effect and no first-stage filter refers to the field. Returns nil otherwise."
  [query :- ::lib.schema/query]
  (when-let [table (starting-table query)]
    (when-let [field (required-field query table)]
      (when-not (perf/some #(refers-to-field? % field) (lib.filter/filters query 0))
        {:table table, :field field}))))

(mu/defn required-filter-clause? :- :boolean
  "Whether `filter-clause`, a filter of stage `stage-number` of `query`, is the required filter: `query` has no
  violation, and removing the clause gives one."
  [query         :- ::lib.schema/query
   stage-number  :- :int
   filter-clause :- ::lib.schema.expression/boolean]
  (boolean
   (and (zero? (lib.util/canonical-stage-index query stage-number))
        ;; Only a clause on the required field can be the one that satisfies the rule, and a query that has one has no
        ;; violation. Checking that first keeps the removal below off every other clause, and off every query on a
        ;; Table with no rule.
        (some->> (starting-table query) (required-field query) (refers-to-field? filter-clause))
        (required-filter-violation (lib.remove-replace/remove-clause query stage-number filter-clause)))))

#?(:clj
   (defn- ->instant
     "`timestamp`, an ISO-8601 string or a `java.time` value, as an `Instant`. A value with no offset is read as UTC."
     ^java.time.Instant [timestamp]
     (let [timestamp (cond-> timestamp (string? timestamp) (u.date/parse "UTC"))]
       (if (instance? java.time.LocalDateTime timestamp)
         (.toInstant ^java.time.LocalDateTime timestamp java.time.ZoneOffset/UTC)
         (t/instant timestamp)))))

(defn- before?
  "Whether `a` is before `b`, two ISO-8601 timestamps, or on the JVM also `java.time` values. A timestamp with no offset
  is read as UTC."
  [a b]
  #?(:clj  (.isBefore (->instant a) (->instant b))
     :cljs (.isBefore ^js (u.time/coerce-to-timestamp a) (u.time/coerce-to-timestamp b))))

(defn pre-existing-for-table?
  "Whether a saved question is pre-existing for `table`, the Lib metadata of a Table: its stored query's first stage
  reads from `table` (`stored-source-table-id`), and it was created at `created-at`, before the Table's
  `:required-filter-set-at`."
  [{set-at :required-filter-set-at, table-id :id} created-at stored-source-table-id]
  (boolean
   (and set-at
        created-at
        (before? created-at set-at)
        (= table-id stored-source-table-id))))

(mu/defn pre-existing-question? :- :boolean
  "Whether a saved question created at `created-at`, with the stored query `stored-query`, is pre-existing for the
  Table that the first stage of `query`, an edit of the question, reads from. See [[pre-existing-for-table?]]."
  [query        :- ::lib.schema/query
   created-at   :- [:maybe :string]
   stored-query :- ::lib.schema/query]
  (boolean
   (when-let [table (starting-table query)]
     (pre-existing-for-table? table created-at (lib.util/source-table-id stored-query)))))

(mu/defn required-filter-violation-error
  "A 400 that names the Table of `violation`, and names its field in the message and ex-data only when
  `field-visible?`."
  [{:keys [table field]} :- ::violation
   field-visible?        :- :boolean]
  (let [table-name (or (:display-name table) (:name table))]
    (ex-info (if field-visible?
               (i18n/tru "Queries on {0} need a filter on {1}." table-name (or (:display-name field) (:name field)))
               (i18n/tru "Queries on {0} need a filter on a column you cannot access." table-name))
             (cond-> {:status-code 400
                      :type        ::missing-required-filter
                      :table-id    (:id table)}
               field-visible? (assoc :field-id (:id field))))))

(mu/defn- string-type? :- :boolean
  [effective-type :- :keyword]
  (or (isa? effective-type :type/Text)
      (isa? effective-type :type/TextLike)))

(mu/defn- valid-temporal-literal? :- :boolean
  [effective-type :- :keyword
   value          :- [:or :string number? :boolean]]
  (boolean
   (and (string? value)
        (cond
          (isa? effective-type :type/Time)     (mr/validate ::lib.schema.literal/string.time value)
          (isa? effective-type :type/DateTime) (or (mr/validate ::lib.schema.literal/string.datetime value)
                                                   (mr/validate ::lib.schema.literal/string.date value))
          (isa? effective-type :type/Date)     (mr/validate ::lib.schema.literal/string.date value)
          :else                                false))))

(mu/defn- valid-ordered-default-args? :- :boolean
  [effective-type :- :keyword
   operator       :- :string
   args           :- [:sequential [:or :string number? :boolean]]]
  (cond
    (isa? effective-type :type/Number)
    (perf/every? number? args)

    (or (isa? effective-type :type/Time)
        (isa? effective-type :type/HasDate))
    (and (contains? #{">" "<" "between"} operator)
         (perf/every? #(valid-temporal-literal? effective-type %) args))

    :else
    false))

(mu/defn- valid-equality-default-args? :- :boolean
  [effective-type :- :keyword
   operator       :- :string
   args           :- [:sequential [:or :string number? :boolean]]]
  (cond
    (isa? effective-type :type/Boolean) (and (= "=" operator)
                                             (= 1 (count args))
                                             (boolean? (first args)))
    (isa? effective-type :type/Number)  (perf/every? number? args)
    (string-type? effective-type)       (perf/every? string? args)
    (isa? effective-type :type/Time)    false
    (isa? effective-type :type/HasDate) (and (= "=" operator)
                                             (= 1 (count args))
                                             (valid-temporal-literal? effective-type (first args)))
    :else                               (perf/every? string? args)))

(mu/defn valid-required-filter-default-for-type? :- :boolean
  "Whether `default`, a `::lib.schema.metadata/table.required-filter-default` map, fits a Field with `effective-type`."
  [effective-type :- [:maybe :keyword]
   default        :- [:maybe :map]]
  (boolean
   (when (and effective-type
              (mr/validate ::lib.schema.metadata/table.required-filter-default default))
     (let [{:keys [operator args]} default]
       (case operator
         ("time-interval" "relative-time-interval")                (isa? effective-type :type/HasDate)
         ("contains" "does-not-contain" "starts-with" "ends-with") (isa? effective-type :type/Text)
         ("is-empty" "not-empty")                                  (string-type? effective-type)
         ("is-null" "not-null")                                    true
         (">" ">=" "<" "<=" "between")
         (valid-ordered-default-args? effective-type operator args)
         ("=" "!=" "in" "not-in")
         (valid-equality-default-args? effective-type operator args)
         false)))))

(mu/defn required-filter-default-clause :- [:maybe ::lib.schema.expression/boolean]
  "The MBQL 5 filter clause for `default` on `field`, or nil when `default` does not fit `field`."
  [field   :- ::lib.schema.metadata/column
   default :- [:maybe :map]]
  (let [effective-type (or (:effective-type field) (:base-type field))]
    (when (valid-required-filter-default-for-type? effective-type default)
      (let [{:keys [operator args options]} default]
        (case operator
          "time-interval"
          (let [[value unit] args]
            (lib.fe-util/relative-date-filter-clause field value (keyword unit) nil nil options))

          "relative-time-interval"
          (let [[value unit offset-value offset-unit] args]
            (lib.fe-util/relative-date-filter-clause
             field value (keyword unit) offset-value (keyword offset-unit) {}))

          (let [with-time? (and (isa? effective-type :type/DateTime)
                                (seq args)
                                (perf/some #(mr/validate ::lib.schema.literal/string.datetime %) args))
                target     (cond-> field
                             with-time? (lib.temporal-bucket/with-temporal-bucket :minute))]
            (lib.fe-util/expression-clause-with-in (keyword operator) (into [target] args) (or options {}))))))))

(mr/def ::rule
  "The parts of a Table's rule that are in effect: the required field, the filter of its default value, and the default
  segment."
  [:map
   [:field          {:optional true} ::lib.schema.metadata/column]
   [:default-filter {:optional true} ::lib.schema.expression/boolean]
   [:segment        {:optional true} ::lib.schema.metadata/segment]])

(mu/defn required-filter-rule :- [:maybe ::rule]
  "The parts of the rule of the Table that `query` starts from that are in effect, or nil when none is. A required field
  that is inactive, sensitive, retired or of another Table, and a default value that does not fit the field, are left
  out. The Table's metadata already leaves out a default segment that is archived or of another Table."
  [query :- ::lib.schema/query]
  (when-let [table (starting-table query)]
    (let [field   (required-field query table)
          clause  (when field (required-filter-default-clause field (:required-filter-default table)))
          segment (some->> (:default-segment-id table) (lib.metadata/segment query))]
      (perf/not-empty (cond-> {}
                        field   (assoc :field field)
                        clause  (assoc :default-filter clause)
                        segment (assoc :segment segment))))))

(mr/def ::defaults-result
  "The query with the defaults added, and the violation under `:needs-value` when the rule has no default value that
  fits the field."
  [:map
   [:query ::lib.schema/query]
   [:needs-value {:optional true} ::violation]])

(mu/defn apply-required-filter-default :- ::defaults-result
  "Adds the required filter with its default value to the first stage of `query` when the query starts from a Table
  whose rule is in effect and has no filter on the required field. Adds no segment. When there is no default value
  that fits the field, adds no filter and returns the violation under `:needs-value`."
  [query :- ::lib.schema/query]
  (if-let [{:keys [table field] :as violation} (required-filter-violation query)]
    (if-let [clause (required-filter-default-clause field (:required-filter-default table))]
      {:query (lib.filter/filter query 0 clause)}
      {:query query, :needs-value violation})
    {:query query}))

(mu/defn- has-segment? :- :boolean
  "Whether the first stage of `query` already has a `:segment` filter for `segment-id`."
  [query      :- ::lib.schema/query
   segment-id :- ::lib.schema.id/segment]
  (boolean
   (perf/some (fn [clause]
                (and (lib.util/clause-of-type? clause :segment)
                     (= segment-id (nth clause 2 nil))))
              (lib.filter/atomic-filters query 0))))

(mu/defn apply-new-query-defaults :- ::defaults-result
  "Adds the default segment and the required filter with its default value to the first stage of a `query` that starts
  from a Table. Returns `{:query query}`. When the rule is in effect and has no default value that fits the field, adds
  no filter and also returns the violation under `:needs-value`. A query that already has the default segment or the
  required filter gets no second one."
  [query :- ::lib.schema/query]
  (let [segment (some->> (starting-table query) :default-segment-id (lib.metadata/segment query))]
    (apply-required-filter-default (cond-> query
                                     (and segment (not (has-segment? query (:id segment))))
                                     (lib.filter/filter 0 segment)))))
