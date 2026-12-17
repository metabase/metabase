(ns metabase.lib.required-filter
  "A Table's required filter and default segment: finding a query whose first stage has no filter on the required field,
  and adding the defaults to a new query."
  (:require
   [metabase.lib.fe-util :as lib.fe-util]
   [metabase.lib.filter :as lib.filter]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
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
  "The required field of `table`, or nil when the Table has none or the field is inactive, sensitive or retired."
  [query table]
  (when-let [field-id (:required-filter-field-id table)]
    (when-let [field (lib.metadata/field query field-id)]
      (when ((lib.metadata.protocols/active-column-pred) field)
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

(mu/defn required-filter-violation-error
  "Returns an exception with status code 400 that names the Table and the field of `violation`. With `field-visible?`
  false, for a user who cannot see the field, the message and the ex-data leave the field out."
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

(defn- default-filter-clause
  "The filter clause for the Table's default value on `field`, or nil when there is no default value that fits."
  [{:keys [table field]}]
  (let [{default-type :type
         :keys [value unit offset_value offset_unit include_current]} (:required-filter-default table)]
    (when (and (= default-type "relative-date")
               (isa? (:effective-type field) :type/HasDate))
      (lib.fe-util/relative-date-filter-clause
       field
       value
       (keyword unit)
       offset_value
       (some-> offset_unit keyword)
       (when (some? include_current) {:include-current include_current})))))

(mr/def ::rule
  "The parts of a Table's rule that are in effect: the required field, the filter of its default value, and the default
  segment."
  [:map
   [:field          {:optional true} ::lib.schema.metadata/column]
   [:default-filter {:optional true} ::lib.schema.expression/boolean]
   [:segment        {:optional true} ::lib.schema.metadata/segment]])

(mu/defn required-filter-rule :- [:maybe ::rule]
  "The parts of the rule of the Table that `query` starts from that are in effect, or nil when none is. A required field
  that is inactive, sensitive or retired, a default value that does not fit the field, and an archived default segment
  are left out."
  [query :- ::lib.schema/query]
  (when-let [table (starting-table query)]
    (let [field   (required-field query table)
          clause  (when field (default-filter-clause {:table table, :field field}))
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
  (if-let [violation (required-filter-violation query)]
    (if-let [clause (default-filter-clause violation)]
      {:query (lib.filter/filter query 0 clause)}
      {:query query, :needs-value violation})
    {:query query}))

(mu/defn apply-new-query-defaults :- ::defaults-result
  "Adds the default segment and the required filter with its default value to the first stage of a `query` that starts
  from a Table. Returns `{:query query}`. When the rule is in effect and has no default value that fits the field, adds
  no filter and also returns the violation under `:needs-value`. A query that already has the required filter gets no
  second one."
  [query :- ::lib.schema/query]
  (let [segment (some->> (starting-table query) :default-segment-id (lib.metadata/segment query))]
    (apply-required-filter-default (cond-> query
                                     segment (lib.filter/filter 0 segment)))))
