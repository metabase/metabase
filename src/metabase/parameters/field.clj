(ns metabase.parameters.field
  (:require
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.parameters.db :as parameters.db]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.parameters.field.search-values-query :as search-values-query]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.metadata-from-qp :as warehouse-schema.metadata-from-qp]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema])
  (:import
   (java.text NumberFormat)))

(set! *warn-on-reflection* true)

(defn follow-fks
  "Automatically follow the target IDs in an FK `field` until we reach the PK it points to, and return that. For
  non-FK Fields, returns them as-is. For example, with the Sample Database:

     (follow-fks <PEOPLE.ID Field>)        ;-> <PEOPLE.ID Field>
     (follow-fks <REVIEWS.REVIEWER Field>) ;-> <PEOPLE.ID Field>

  This is used below to seamlessly handle either PK or FK Fields without having to think about which is which in the
  `search-values` and `remapped-value` functions."
  [{semantic-type :semantic_type, fk-target-field-id :fk_target_field_id, :as field}]
  (if (and (isa? semantic-type :type/FK)
           fk-target-field-id)
    (parameters.db/field fk-target-field-id)
    field))

(def ^:private default-max-field-search-limit 1000)

(defn- log-search-failure
  "Log `e`, the failure of a field values search, at warn when a statement timeout canceled it, as search-as-you-type
  on a big unindexed column is expected to, and at error otherwise."
  [e]
  (if (some (comp :query/query-canceled? ex-data) (u/full-exception-chain e))
    (log/warnf "Field values search was canceled: %s" (ex-message e))
    (log/errorf "Error searching field values: %s" (ex-message e))))

(mu/defn search-values :- [:maybe ms/FieldValuesList]
  "Search for values of `search-field` that contain `value` (up to `limit`, if specified), and return pairs like

      [<value-of-field> <matching-value-of-search-field>].

   If `search-field` and `field` are the same, simply return 1-tuples like

      [<matching-value-of-field>].

   For example, with the Sample Database, you could search for the first three IDs & names of People whose name
  contains `Ma` as follows:

      (search-values <PEOPLE.ID Field> <PEOPLE.NAME Field> \"Ma\" 3)
      ;; -> ((14 \"Marilyne Mohr\")
             (36 \"Margot Farrell\")
             (48 \"Maryam Douglas\"))"
  ([field        :- ::warehouse-schema.schema/field
    search-field :- ::warehouse-schema.schema/field]
   (search-values field search-field nil nil))
  ([field        :- ::warehouse-schema.schema/field
    search-field :- ::warehouse-schema.schema/field
    value        :- [:maybe ms/NonBlankString]]
   (search-values field search-field value nil))
  ([field        :- ::warehouse-schema.schema/field
    search-field :- ::warehouse-schema.schema/field
    value        :- [:maybe ms/NonBlankString]
    maybe-limit  :- [:maybe ms/PositiveInt]]
   (try
     (let [field        (follow-fks field)
           search-field (follow-fks search-field)
           limit        (or maybe-limit default-max-field-search-limit)]
       (search-values-query/search-values-query field search-field value limit))
     (catch Throwable e
       (log-search-failure e)
       []))))

(defn- column-values
  "The values of the Field with `field-id` that contain `query-string`, up to the field search limit, read from the
  Field's own Table and named through its remapping, as a dashboard filter reads them."
  [field-id query-string]
  (if (str/blank? query-string)
    (chain-filter/chain-filter field-id nil :limit default-max-field-search-limit)
    (chain-filter/chain-filter-search field-id nil query-string :limit default-max-field-search-limit)))

(defn- column-values-or-none
  "The [[column-values]] of the Field with `field-id`, or no values once a failure to read them is logged."
  [field-id query-string]
  (try
    (column-values field-id query-string)
    (catch Throwable e
      (log-search-failure e)
      {:values [] :has_more_values false})))

(mu/defn field->values :- ms/FieldValuesResult
  "Fetch FieldValues, if they exist, for a `field` and return them in an appropriate format for public/embedded
  use-cases."
  [{has-field-values-type :has_field_values, field-id :id, :as field}
   :- [:merge
       ::warehouse-schema.schema/field
       [:map {:closed true}
        [:has_more_values {:optional true} [:maybe :boolean]]]]]
  ;; TODO: explain why using remapped fields is restricted to `has_field_values=list`
  (if (and (= has-field-values-type :list)
           (chain-filter/remapped-field-id field-id))
    (assoc (column-values-or-none field-id nil) :field_id field-id)
    (params.field-values/get-or-create-field-values-for-current-user! (api/check-404 field))))

(defn- check-field-readable
  "Throw unless the Field with `field-id` exists and, outside a `*param-values-query*` for a card or dashboard the
  caller can read, the current user may read it."
  [field-id]
  (if qp.perms/*param-values-query*
    (api/check-404 (parameters.db/field field-id))
    (api/read-check (parameters.db/field field-id))))

(mu/defn search-values-from-field-id :- ms/FieldValuesResult
  "Search for values of a field given by `field-id` that contain `query`.

  `:has_more_values` is `true` whenever a `query-string` narrowed the search or the values fill the underlying
  `default-max-field-search-limit` cap. Callers that must not claim more values for a search that returned everything,
  or that need fetch errors rather than `[]`, should use [[search-values-from-field-id-strict]]."
  [field-id     :- ::lib.schema.id/field
   query-string :- [:maybe :string]]
  (check-field-readable field-id)
  (let [{:keys [values has_more_values]} (column-values-or-none field-id query-string)]
    {:values          values
     :has_more_values (or (not (str/blank? query-string))
                          has_more_values)
     :field_id        field-id}))

(mu/defn search-values-from-field-id-strict :- ms/FieldValuesResult
  "Like [[search-values-from-field-id]], but different in two ways, for callers (the MCP `get_parameter_values` tool)
  that must not mislead an agent:

    1. `:has_more_values` is `true` exactly when the underlying query filled the `default-max-field-search-limit`
       cap. Unlike [[search-values-from-field-id]] it does NOT report `true` merely because a
       `query-string` narrowed the search — this fn runs the query itself and can count the rows, and claiming
       more exist when the search returned everything tells an agent to keep narrowing a list it already has
       in full.

    2. A fetch error propagates. Unlike [[search-values]], which logs and returns `[]` -- turning a warehouse timeout
       or sandbox error into an empty list that reads as \"no values\" -- this runs the search query directly, so the
       exception reaches the caller.

  For the field-backed source only; static-list and card sources already report `:has_more_values` truthfully via
  `custom-values`."
  [field-id     :- ::lib.schema.id/field
   query-string :- [:maybe :string]]
  (check-field-readable field-id)
  (assoc (column-values field-id query-string) :field_id field-id))

(defn parse-query-param-value-for-field
  "Parse a `value` passed as a URL query param in a way appropriate for the `field` it belongs to. E.g. for text Fields
  the value doesn't need to be parsed; for numeric Fields we should parse it as a number."
  [field ^String value]
  (if (isa? (:base_type field) :type/Number)
    (.parse (NumberFormat/getInstance) value)
    value))

(defn remapped-value
  "Search for one specific remapping where the value of `field` exactly matches `value`. Returns a pair like

      [<value-of-field> <value-of-remapped-field>]

   if a match is found.

   For example, with the Sample Database, you could find the name of the Person with ID 20 as follows:

      (remapped-value <PEOPLE.ID Field> <PEOPLE.NAME Field> 20)
      ;; -> [20 \"Peter Watsica\"]"
  [field remapped-field value]
  (try
    (let [field          (follow-fks field)
          field-col      (lib-be/instance->metadata field :metadata/column)
          remapped-col   (lib-be/instance->metadata remapped-field :metadata/column)
          query-xform    (fn [query]
                           (-> query
                               (lib/filter (lib/= field-col value))
                               (lib/with-fields [field-col remapped-col])
                               (lib/limit 1)))]
      (first (get-in (warehouse-schema.metadata-from-qp/table-query (u/the-id (:table_id field)) query-xform)
                     [:data :rows])))
    ;; as with fn above this error can usually be safely ignored which is why log level is log/debug
    (catch Throwable e
      (log/debugf "Error searching for remapping: %s" (ex-message e))
      nil)))
