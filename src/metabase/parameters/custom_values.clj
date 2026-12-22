(ns metabase.parameters.custom-values
  "Custom values for Parameters.

  A parameter with custom values will need to define a source:
  - static-list: the values is pre-defined and stored inside parameter's config
  - card: the values is a column from a saved question
  "
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.models.interface :as mi]
   [metabase.parameters.db :as parameters.db]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.query-processor :as qp]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.performance :as perf]
   [toucan2.core :as t2]))

;;; ------------------------------------------------- source=static-list --------------------------------------------------

(mu/defn- normalize-query :- :string
  "Normalize a `query` to lower-case."
  [query :- :string]
  (u/lower-case-en (str/trim query)))

(defn- query-matches
  "Filters for values that match `query`.

  Values could have 2 shapes
  - [[value1], [value2]]
  - [[value2, label2], [value2, label2]] - we search using label in this case"
  [query values]
  (let [normalized-query (normalize-query query)]
    (filter (fn [v] (str/includes? (normalize-query (if (= (count v) 1)
                                                      (first v)
                                                      (second v)))
                                   normalized-query)) values)))

(defn- static-list-values
  [{values-source-options :values_source_config :as _param} query]
  (when-let [values (:values values-source-options)]
    (let [wrapped-values (map (fn [v] (if-not (sequential? v) [v] v)) values)]
      {:values          (if query
                          (query-matches query wrapped-values)
                          wrapped-values)
       :has_more_values false})))

;;; ---------------------------------------------------- source=card ------------------------------------------------------

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *max-rows*
  "Maximum number of rows returned when running a card.
  It's 1000 because it matches with the limit for chain-filter.
  Maybe we should lower it for the sake of displaying a parameter dropdown."
  1000)

(mr/def ::values-from-card-query.options
  [:map {:closed true}
   [:query-string {:optional true} [:maybe ms/FieldValue]]
   ;; when present, the matching column is added as a second breakout so that each row becomes a
   ;; [value label] pair used for remapping
   [:label-field {:optional true} [:maybe [:or :mbql.clause/field :mbql.clause/expression]]]
   ;; when present, restrict the values to an exact match on the value column (used to fetch the
   ;; remapped label for a single selected value)
   [:exact-value {:optional true} [:maybe [:or ms/FieldValue [:sequential ms/FieldValue]]]]
   [:stage-number {:optional true} [:maybe :int]]])

(mu/defn- card-query :- [:maybe ::lib.schema/query]
  "Build the lib query for the value-source Card identified by `card-id`. `query` is the Card's own `:dataset_query`,
  which is metadata-providerable, so we resolve the Card as a Lib `:metadata/card` through it. Bulk-loads the metadata
  it references up front so the column resolution that follows ([[lib/visible-columns]] etc.) hits the provider cache
  instead of fetching one entity at a time."
  [card-id :- ::lib.schema.id/card
   query   :- [:maybe ::lib.schema/query]]
  (when (seq query)
    (let [value-source-query (lib/query query (lib.metadata/card query card-id))]
      (lib-be/bulk-load-query-metadata! query
                                        (lib/all-referenced-entity-ids [value-source-query]
                                                                       {:include-implicitly-joinable? true}))
      value-source-query)))

(mu/defn- values-from-card-query :- [:maybe ::lib.schema/query]
  [query     :- [:maybe ::lib.schema/query]
   field-ref :- [:or :mbql.clause/field :mbql.clause/expression]
   {:keys [query-string label-field exact-value] :as _opts} :- [:maybe ::values-from-card-query.options]]
  (when query
    (let [card-id (lib/primary-source-card-id query)]
      (when-let [visible-columns (or (not-empty (lib/visible-columns query))
                                     (log/warnf "Cannot get values from Card %d: Card query has no visible columns"
                                                card-id))]
        (when-let [value-column (or (lib/find-matching-column query -1 field-ref visible-columns)
                                    (log/warnf "Cannot get values from Card %d: failed to find matching column for ref"
                                               card-id))]
          (let [label-column    (when label-field
                                  (or (lib/find-matching-column query -1 label-field visible-columns)
                                      (log/warnf "Cannot get labels from Card %d: failed to find matching column for ref"
                                                 card-id)))
                search-column   (or label-column value-column)
                value-textual?  (lib.types.isa/string? value-column)
                search-textual? (lib.types.isa/string? search-column)
                nonempty        ((if value-textual? lib/not-empty lib/not-null) value-column)
                query-filter    (cond
                                  (some? exact-value) (lib/= value-column exact-value)
                                  query-string        (if search-textual?
                                                        (lib/ignore-case (lib/contains search-column query-string))
                                                        (lib/= search-column query-string)))]
            (-> query
                (lib/limit *max-rows*)
                (lib/filter nonempty)
                (cond-> query-filter (lib/filter query-filter))
                (lib/breakout value-column)
                ;; add the label as a second breakout so each row is a [value label] pair
                (cond-> label-column (lib/breakout label-column)))))))))

(defn- result->rows
  "Extract rows from a QP result, dropping values for any display columns the QP injected for
  remapped breakouts. Those columns are referenced by a `:remapped_to` entry on their source
  column; when none are present the raw rows are returned as-is."
  [result]
  (let [cols       (get-in result [:data :cols])
        rows       (get-in result [:data :rows])
        drop-names (into #{} (keep :remapped_to) cols)]
    (if (empty? drop-names)
      rows
      (let [keep-idxs (into [] (keep-indexed (fn [i c] (when-not (drop-names (:name c)) i))) cols)]
        (perf/mapv (fn [row] (perf/mapv #(nth row %) keep-idxs)) rows)))))

(defn- run-values-query
  "Run a value-source `query` through the QP. Permission errors raised by the QP (e.g. the user cannot read a Card the
  value-source Card's query nests) carry no HTTP status, so surface them as a 403 rather than a 500."
  [query]
  (try
    (qp/process-query query)
    (catch clojure.lang.ExceptionInfo e
      (if (:permissions-error? (ex-data e))
        (throw (ex-info (ex-message e) {:status-code 403} e))
        (throw e)))))

(mu/defn- values-from-card* :- ms/FieldValuesResult
  "Core of [[values-from-card]], working off a prebuilt value-source `query`."
  [query     :- [:maybe ::lib.schema/query]
   field-ref :- [:or :mbql.clause/field :mbql.clause/expression]
   opts      :- [:maybe ::values-from-card-query.options]]
  (let [mbql-query (values-from-card-query query field-ref opts)
        result     (some-> mbql-query run-values-query)
        values     (some-> result result->rows)]
    {:values          (or values [])
     ;; If the row_count returned = the limit we specified, then it's probably has more than that.
     ;; If the query has its own limit smaller than *max-rows*, then there's no more values.
     :has_more_values (= (:row_count result) *max-rows*)}))

(mu/defn values-from-card
  "Get distinct values of a field from a card.

  (values-from-card 1 [:field \"name\" nil] \"red\")
  ;; will execute a mbql that looks like
  ;; {:source-card card-id
  ;;  :fields      [value-field]
  ;;  :breakout    [value-field]
  ;;  :filters     [[:contains {} [:lower {} value-field] \"red\"]]
  ;;  :limit       *max-rows*}
  =>
  {:values          [[\"Red Medicine\"]]
  :has_more_values false}
  "
  ([card      :- :metabase.queries.schema/card
    field-ref :- [:or :mbql.clause/field :mbql.clause/expression]]
   (values-from-card card field-ref nil))

  ([card      :- :metabase.queries.schema/card
    field-ref :- [:or :mbql.clause/field :mbql.clause/expression]
    opts      :- [:maybe ::values-from-card-query.options]]
   (values-from-card* (card-query (:id card) (some-> (:dataset_query card) not-empty lib-be/normalize-query)) field-ref opts)))

(defn- can-get-card-values?
  "Whether the prebuilt value-source `query` exposes the `value-field` column."
  [query value-field]
  (boolean
   (and query
        (some? (lib/find-matching-column query -1 (lib/->mbql5 value-field)
                                         (lib/visible-columns query))))))

(mu/defn- card-values :- ms/FieldValuesResult
  "Given a prebuilt value-source `query`, the parameter's `config`, and a `query-string`, return the values."
  [query        :- [:maybe ::lib.schema/query]
   config       :- ::parameters.schema/values-source-config
   query-string :- [:maybe ms/NonBlankString]]
  (values-from-card* query
                     (lib/->mbql5 (:value_field config))
                     (cond-> {:query-string query-string}
                       (:label_field config) (assoc :label-field (lib/->mbql5 (:label_field config))))))

;;; --------------------------------------------- Putting it together ----------------------------------------------

(defn- card-source
  "Whether a filter takes its values from `card`: `{:query q}`, the prebuilt value-source query, when it does; else
  `{:fallback reason}`, `:archived` or `:no-value-column` when the Card's query no longer returns the column
  `value-field`. Then the filter uses its connected columns."
  [card value-field]
  (if (:archived card)
    {:fallback :archived}
    (let [query (card-query (:id card) (some-> (:dataset_query card) not-empty lib-be/normalize-query))]
      (if (can-get-card-values? query value-field)
        {:query query}
        {:fallback :no-value-column}))))

(mu/defn card-source-status :- [:map {:closed true}
                                [:card     [:maybe [:map {:closed true}
                                                    [:name          :string]
                                                    [:collection_id [:maybe ::lib.schema.id/collection]]]]]
                                [:fallback [:maybe [:enum :not-found :archived :no-value-column]]]]
  "The source Card of a filter with the values source `config`: `:card`, its `:name` and `:collection_id`, or nil when
  it does not exist, and `:fallback`, why the filter does not take its values from the Card, or nil when it does:
  `:not-found` when the Card does not exist, `:archived` when it is in the trash, `:no-value-column` when its query no
  longer returns the column of the values source. For the last two the filter uses its connected columns instead. Reads
  the app DB only, and does not run the Card."
  [config :- ::parameters.schema/values-source-config]
  (let [card (some-> (:card_id config) parameters.db/card)]
    {:card     (some-> card (select-keys [:name :collection_id]))
     :fallback (cond
                 (nil? card)                  :not-found
                 (nil? (:value_field config)) (if (:archived card) :archived :no-value-column)
                 :else                        (:fallback (card-source card (:value_field config))))}))

(def ^:private input-box-by-default-types
  "Parameter types whose widget is an Input box unless `values_query_type` says otherwise.
  Mirrors `getDefaultQueryType` in `parameter-source.ts`."
  #{:string/contains :string/does-not-contain :string/starts-with :string/ends-with
    :number/<= :number/>= :number/between})

(defn input-box?
  "Is `parameter`'s widget an Input box (`values_query_type` `none`), the setting that says to offer no list of values?
  The frontend never asks for values for such a widget, so the values routes should not hand them out either."
  [parameter]
  (let [query-type (some-> (:values_query_type parameter) keyword)]
    (or (= query-type :none)
        (and (nil? query-type)
             (contains? input-box-by-default-types (some-> (:type parameter) keyword))))))

(mu/defn parameter->values :- ms/FieldValuesResult
  "Given a parameter with a custom-values source, return the values. A parameter whose widget is an Input box offers
  no values, whatever its source.

  `default-case-thunk` is a 0-arity function that returns values list when:
  - :values_source_type = card but the card is archived or the card no longer contains the value-field.
  - :values_source_type = nil."
  [parameter          :- ::parameters.schema/resolved-parameter
   query-string       :- [:maybe ms/NonBlankString]
   default-case-thunk :- [:=> [:cat :any] [:map {:closed true}
                                           [:has_more_values :boolean]
                                           [:values ms/FieldValuesList]]]]
  (if (input-box? parameter)
    {:values [], :has_more_values false}
    (case (:values_source_type parameter)
      :static-list (static-list-values parameter query-string)
      :card        (let [config (:values_source_config parameter)
                         card   (parameters.db/card (:card_id config))]
                     (when-not (mi/can-read? (t2/hydrate card :can_read))
                       (throw (ex-info "You don't have permissions to do that." {:status-code 403})))
                     (or (when-let [query (:query (card-source card (:value_field config)))]
                           (card-values query config query-string))
                         (default-case-thunk)))
      nil          (default-case-thunk)
      (throw (ex-info (tru "Invalid parameter source {0}" (:values_source_type parameter))
                      {:status-code 400
                       :parameter   parameter})))))

(defn pk-of-fk-pk-field-ids
  "Check if the collection `field-ids` contains the IDs of FK fields pointing to the same PK and
  optionally the ID of that PK field and nothing else.
  Return the PK field ID if `field-ids` is such a group."
  [field-ids]
  (when (and (seq field-ids) (every? pos-int? field-ids))
    (let [field-id-set (set field-ids)
          fields (parameters.db/fields-fk-info field-id-set)]
      ;; when every field could be found and all are keys
      (when (and (= (count field-id-set) (count fields))
                 (every? (fn [{:keys [semantic_type fk_target_field_id]}]
                           (or (isa? semantic_type :type/PK)
                               (and (isa? semantic_type :type/FK)
                                    fk_target_field_id)))
                         fields))
        ;; pk->fks maps PK field IDs to FK field IDs pointing to them,
        ;; plus nil to the field IDs in `field-ids` that are not FKs
        (let [pk->fks (-> fields
                          (->> (group-by :fk_target_field_id))
                          (update-vals #(into #{} (map :id) %)))]
          (case (count pk->fks)
            ;; there is a single group so it's either one PK mapped to its FKs, or nil mapped to non-FKs
            1 (-> pk->fks first key)
            ;; two groups can be a match if one group is nil mapped to a singleton set with a PK,
            ;; and the other group is the PK mapped to all the other field IDs in the input
            2 (when-let [pk (first (pk->fks nil))]
                (when (= (into #{pk} (pk->fks pk)) field-id-set)
                  pk))
            ;; more than two groups are always ambiguous, so no match
            nil))))))

(mu/defn- card-remapped-value
  "For a card source configured with a `:label_field`, fetch the [value label] pair for a single
  `value` by querying the card filtered to that exact value. Returns nil when there is no label
  field, the card is unreadable/archived, or no matching row is found."
  [{config :values_source_config :as _param} :- ::parameters.schema/parameter
   value                                     :- [:or ms/FieldValue [:sequential ms/FieldValue]]]
  (when-let [label-field (:label_field config)]
    (when-let [card (parameters.db/card (:card_id config))]
      (when (and (not (:archived card)) (mi/can-read? (t2/hydrate card :can_read)))
        (when-let [query (card-query (:id card) (some-> (:dataset_query card) not-empty lib-be/normalize-query))]
          (when (can-get-card-values? query (:value_field config))
            (first (:values (values-from-card* query
                                               (lib/->mbql5 (:value_field config))
                                               {:exact-value value
                                                :label-field (lib/->mbql5 label-field)})))))))))

(mu/defn parameter-remapped-value
  "Fetch the remapped value for the given `value` of parameter `param` with default values provided by
  the function `default-case-thunk`.

  `default-case-thunk` is a 0-arity function that returns values list when :values_source_type = nil."
  [param              :- ::parameters.schema/resolved-parameter
   value              :- [:or ms/FieldValue [:sequential ms/FieldValue]]
   default-case-thunk :- [:=> [:cat] :any]]
  (case (:values_source_type param)
    :static-list (m/find-first #(and (vector? %) (= (count %) 2) (= (first %) value))
                               (get-in param [:values_source_config :values]))
    :card        (card-remapped-value param value)
    nil          (default-case-thunk)
    (throw (ex-info (tru "Invalid parameter source {0}" (:values_source_type param))
                    {:status-code 400
                     :parameter   param}))))
