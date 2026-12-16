(ns metabase.query-processor.parameters.values
  "These functions build a map of information about the types and values of the params used in a query. (These functions
  don't parse the query itself, but instead look at the values of `:template-tags` and `:parameters` passed along with
  the query.)

    (stage->params-map metadata-providerable query-stage)
    ;; -> {\"checkin_date\" {:field {:name \"date\", :parent_id nil, :table_id 1375}
                             :param {:type   \"date/range\"
                                     :target [\"dimension\" [\"template-tag\" \"checkin_date\"]]
                                     :value  \"2015-01-01~2016-09-01\"}}}"
  (:refer-clojure :exclude [every? some mapv not-empty get-in])
  (:require
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.parameters.parse.types :as params.types]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.template-tag :as lib.schema.template-tag]
   [metabase.model-persistence.core :as model-persistence]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.error-type :as qp.error-type]
   ;; per-run cache of referenced card compiles, the same legacy usage as the impersonation lookups
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.util.persisted-cache :as qp.persistence]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :refer [every? get-in mapv not-empty some]])
  (:import
   (clojure.lang ExceptionInfo)
   (java.sql SQLException)
   (java.util UUID)))

(set! *warn-on-reflection* true)

(defmulti ^:private parse-tag
  "Parse a tag by its `:type`, returning one of the parsed types in [[metabase.lib.parameters.parse.types]]."
  {:arglists '([metadata-providerable tag params])}
  (fn [_metadata-providerable {tag-type :type, :as _tag} _params]
    (keyword tag-type)))

(defmethod parse-tag :default
  [_metadata-providerable {tag-type :type, :as tag} _params]
  (throw (ex-info (tru "Don''t know how to parse parameter of type {0}" (pr-str tag-type))
                  {:tag tag})))

;; various schemas are used to check that various functions return things in expected formats

;; TAGS in this case are simple params like {{x}} that get replaced with a single value ("ABC" or 1) as opposed to a
;; "FieldFilter" clause like FieldFilters
;;
;; Since 'FieldFilter' are considered their own `:type` (confusingly enough, called `:dimension`), to *actually* store
;; the type of a FieldFilter look at the key `:widget-type`. This applies to things like the default value for a
;; FieldFilter as well.

(mr/def ::single-value
  "Schema for a valid *single* value for a param."
  [:or
   ::params.types/field-filter
   ::params.types/date
   number?
   :string
   :boolean])

(mr/def ::parsed-param-value
  "Schema for valid param value(s). Params can have one or more values."
  [:maybe
   [:or
    {:error/message "Valid param value(s)"}
    ::params.types/no-value
    ::single-value
    [:sequential ::single-value]
    ::params.types/referenced-card-query
    ::params.types/referenced-table-query
    ::params.types/referenced-query-snippet
    ::params.types/temporal-unit]])

(mu/defn- tag-targets
  "Given a template tag, returns a set of `target` structures that can be used to target the tag.
  Potential targets look something like:

     [:dimension [:template-tag {:id <param-id>}]
     [:dimension [:template-tag <param-name>]]     ; for Field Filters

     [:variable  [:template-tag {:id <param-id>}]]
     [:variable  [:template-tag <param-name>]]     ; for other types of params

  Targeting template tags by ID is preferable (as of version 44) but targeting by name is supported for backwards
  compatibility."
  [tag :- ::lib.schema.template-tag/template-tag]
  (let [target-type (case (:type tag)
                      (:dimension :temporal-unit) :dimension
                      :variable)]
    #{[target-type [:template-tag (:name tag)]]
      [target-type [:template-tag {:id (:id tag)}]]}))

(defn- tag-target-pred
  "Returns a predicate recognizing parameter targets pointing to `tag`."
  [tag]
  (let [targets (tag-targets tag)]
    (fn tag-target? [param-target]
      (and (vector? param-target)
           (> (count param-target) 1)
           (targets (subvec param-target 0 2))
           ;; legacy dimension params come without stage-number, 0 is the default
           (= (get-in param-target [2 :stage-number] 0)
              ;; Currently, we have no multi-stage native queries, so the stage-number is always 0.
              ;; If in the future we introduce such queries, we can specify the stage-number of tags
              ;; and they should match the stage-number of the parameter target.
              (get tag :stage-number 0))))))

(mu/defn- tag-params
  "Return params from the provided `params` list targeting the provided `tag`."
  [tag    :- ::lib.schema.template-tag/template-tag
   params :- [:maybe [:sequential ::lib.schema.parameter/parameter]]]
  (let [tag-target? (tag-target-pred tag)]
    (seq (for [param params
               :when (tag-target? (:target param))]
           param))))

;;; FieldFilter Params (Field Filters) (e.g. WHERE {{x}})

(defn- missing-required-param-exception [param-display-name]
  (ex-info (tru "You''ll need to pick a value for ''{0}'' before this query can run."
                param-display-name)
           {:type qp.error-type/missing-required-parameter}))

(defn- multiple-conflicting-param-values-exception [param-display-name]
  (ex-info (tru "Multiple conflicting values were given for ''{0}''" param-display-name)
           {:type qp.error-type/multiple-conflicting-parameter-values}))

(defn- multiple-conflicting-default-values-exception [param-display-name]
  (ex-info (tru "No value was given for ''{0}'' and multiple filters have conflicting default values"
                param-display-name)
           {:type qp.error-type/multiple-conflicting-default-values}))

(mu/defn- field-filter-value
  "Get parameter value(s) for a Field filter. Returns map if there is a normal single value, or a vector of maps for
  multiple values."
  [tag    :- ::lib.schema.template-tag/template-tag
   params :- [:maybe [:sequential ::lib.schema.parameter/parameter]]]
  (let [matching-params  (tag-params tag params)
        tag-opts         (:options tag)
        normalize-params (fn [params]
                           ;; remove `:target` which is no longer needed after this point
                           ;; and add any tag options that are compatible with the new type
                           (let [params (map (fn [param]
                                               (let [tag-opts (if (and (contains? tag-opts :case-sensitive)
                                                                       (not (contains? #{:string/contains
                                                                                         :string/does-not-contain
                                                                                         :string/ends-with
                                                                                         :string/starts-with}
                                                                                       (:type param))))
                                                                (dissoc tag-opts :case-sensitive)
                                                                tag-opts)]
                                                 (cond-> (dissoc param :target)
                                                   (seq tag-opts)
                                                   (assoc :options tag-opts))))
                                             params)]
                             (if (= (count params) 1)
                               (first params)
                               params)))
        nil-value?        (and (seq matching-params)
                               (every? (fn [{:keys [value], :as _param}]
                                         (or (nil? value)
                                             (and (sequential? value)
                                                  (every? nil? value))))
                                       matching-params))]
    (cond
      ;; if we have matching parameter(s) with at least one actual value, return them.
      (and (seq matching-params)
           (some (comp some? :value) matching-params)
           (not nil-value?))
      (normalize-params (filter (comp some? :value) matching-params))
      ;; If a FieldFilter has value=nil, return a [[lib/parsed-param-no-value-placeholder]]
      ;; so that this filter can be substituted with "1 = 1" regardless of whether or not this tag has default value
      (and (not (:required tag)) nil-value?)
      lib/parsed-param-no-value-placeholder
      ;; When a FieldFilter has value=nil and is required, use the default value or throw an exception
      (and (:required tag) nil-value?)
      (if-let [tag-default (:default tag)]
        (cond-> {:type    (:widget-type tag :dimension) ; widget-type is the actual type of the default value if set
                 :value   tag-default}
          tag-opts (assoc :options tag-opts))
        (throw (missing-required-param-exception (:display-name tag))))
      ;; otherwise, attempt to fall back to the default value specified as part of the template tag.
      (some? (:default tag))
      (cond-> {:type    (:widget-type tag :dimension) ; widget-type is the actual type of the default value if set
               :value   (:default tag)}
        tag-opts (assoc :options tag-opts))
      ;; if that doesn't exist, see if the matching parameters specified default values This can be the case if the
      ;; parameters came from a Dashboard -- Dashboard parameter mappings can specify their own defaults -- but we want
      ;; the defaults specified in the template tag to take precedence if both are specified
      (and (seq matching-params) (every? :default matching-params))
      (normalize-params matching-params)
      ;; otherwise there is no value for this Field filter ("dimension"), throw Exception if this param is required,
      (:required tag)
      (throw (missing-required-param-exception (:display-name tag)))
      ;; otherwise return [[lib/parsed-param-no-value-placeholder]] to signify that this filter can be substituted
      ;; with "1 = 1"
      :else
      lib/parsed-param-no-value-placeholder)))

(mu/defmethod parse-tag :dimension :- ::params.types/field-filter
  [metadata-providerable              :- ::lib.schema.metadata/metadata-providerable
   {:keys [field-id alias], :as tag} :- ::lib.schema.template-tag/template-tag
   params                            :- [:maybe [:sequential ::lib.schema.parameter/parameter]]]
  (let [field    (or (some->> field-id (lib.metadata/field metadata-providerable))
                     (throw (ex-info (tru "Can''t find field with ID: {0}" field-id)
                                     {:field-id field-id, :type qp.error-type/invalid-parameter})))
        value    (field-filter-value tag params)]
    (lib/parsed-field-filter-param field value alias)))

(defn- persisted-cache-allowed-for-current-user?
  "Whether the current user may read directly from a persisted Model cache table. The cache holds the Model's full,
  unfiltered results as seen through the Database's own connection, so it must never be substituted for a user whose
  queries would otherwise be rewritten by sandboxing or connection impersonation, or routed to a Destination Database.
  Substituting the cache here skips [[qp.compile/compile]] (and thus preprocessing) for the referenced Model entirely,
  so we cannot rely on the [[metabase.query-processor.middleware.persistence/substitute-persisted-query]] middleware
  to disable it for us."
  [database-id]
  (not (and api/*current-user-id*
            (or (perms/sandboxed-user-for-db? database-id)
                (perms/impersonation-enforced-for-db? database-id)
                (perms/routing-token-for-db database-id)))))

(defn- param-error-type
  "Return the error `:type` for the failure `e` while Metabase resolves a parameter.

    (ex-info \"x\" {:type :missing-required-parameter})  ;; -> :missing-required-parameter
    (ex-info \"x\" {} (SQLException. \"no such column\")) ;; -> :qp
    (NumberFormatException. \"abc\")                     ;; -> :invalid-parameter

  If the failure has a `:type`, return it. If the failure has no `:type` and a `SQLException` is in its cause
  chain, return `:qp`. Return `:invalid-parameter` for all other failures."
  [e]
  (or (:type (ex-data e))
      ;; The other parameter steps read only the app DB. The compile of a referenced question adds a `:type` to
      ;; its own failures, warehouse errors too. So an untyped `SQLException` here comes from the app DB or a
      ;; connection.
      (when (some #(instance? SQLException %) (u/full-exception-chain e))
        qp.error-type/qp)
      qp.error-type/invalid-parameter))

(defn- with-referenced-card-cache
  "Calls `thunk` once per referenced Card within a query processor run, or every time outside one. Questions that
  reference the same Card through several paths, such as `A -> {B, C} -> D`, would otherwise compile `D` once per
  path, and each compile repeats its app DB work.

  The cache is the QP store, which holds one run including the compiles of the Cards it references, so the result
  never outlives the permissions it was compiled under. A caller that binds the store itself can run several queries
  in it, so the key also holds the bindings that change the compiled query: the user, whose sandboxes and impersonation
  shape the query and which [[metabase.request.core/as-admin]] can change, whether persisted models may be
  substituted, and whether parameters are inlined."
  [card-id thunk]
  (if (qp.store/initialized?)
    ;; the store is the cache whose lifetime is one run
    #_{:clj-kondo/ignore [:deprecated-var]}
    (qp.store/cached-fn [::referenced-card-query
                         card-id
                         ;; the store's keys hold no nil or booleans
                         (or api/*current-user-id* :no-user)
                         (if api/*is-superuser?* :superuser :not-superuser)
                         (if (model-persistence/allow-persisted-substitution?) :persisted-allowed :persisted-disabled)
                         (if driver/*compile-with-inline-parameters* :inline-parameters :prepared-parameters)]
                        thunk)
    (thunk)))

(mu/defmethod parse-tag :card :- ::params.types/referenced-card-query
  [metadata-providerable      :- ::lib.schema.metadata/metadata-providerable
   {:keys [card-id], :as tag} :- ::lib.schema.template-tag/template-tag
   _params]
  (when-not card-id
    (throw (ex-info (tru "Invalid :card parameter: missing `:card-id`")
                    {:tag tag, :type qp.error-type/invalid-parameter})))
  (let [card           (lib.metadata/card metadata-providerable card-id)
        persisted-info (when (= (:type card) :model)
                         (:lib/persisted-info card))
        query          (or (:dataset-query card)
                           (throw (ex-info (tru "Card {0} not found." card-id)
                                           {:card-id card-id, :tag tag, :type qp.error-type/invalid-parameter})))]
    (try
      (log/tracef "Compiling referenced query for Card %d" card-id)
      (let [query                  (assoc query :info {:card-id card-id})
            database-id            (u/the-id (lib.metadata/database metadata-providerable))
            {:keys [query params]} (with-referenced-card-cache
                                     card-id
                                     #(or (when (and (qp.persistence/can-substitute? card persisted-info)
                                                     (persisted-cache-allowed-for-current-user? database-id))
                                            {:query (qp.persistence/persisted-info-native-query database-id persisted-info)})
                                          (qp.compile/compile (-> query
                                                                  qp/disable-max-results
                                                                  (assoc-in [:middleware :card-reference?] true)))))]
        (lib/parsed-referenced-card-query-param card-id query params))
      (catch ExceptionInfo e
        (throw (ex-info
                (tru "The sub-query from referenced question #{0} failed with the following error: {1}"
                     (str card-id) (pr-str (.getMessage e)))
                {:card-query-error? true
                 :card-id           card-id
                 :tag               tag
                 :type              (param-error-type e)}
                e))))))

(mu/defmethod parse-tag :table :- ::params.types/referenced-table-query
  [_metadata-providerable                            :- ::lib.schema.metadata/metadata-providerable
   {:keys [table-id source-filters emit-alias name]} :- ::lib.schema.template-tag/template-tag
   _params]
  (when (seq source-filters)
    (when-let [op (some #(when-not (lib.schema.template-tag/allowed-source-filter-ops (:op %)) %) source-filters)]
      (throw (ex-info (tru "Invalid source-filter operator: {0}. Allowed operators: {1}"
                           (pr-str op) (pr-str lib.schema.template-tag/allowed-source-filter-ops))
                      {:op op :allowed-ops lib.schema.template-tag/allowed-source-filter-ops}))))
  (lib/parsed-referenced-table-query-param
   table-id
   (not-empty source-filters)
   (when emit-alias name)))

(mu/defmethod parse-tag :snippet :- ::params.types/referenced-query-snippet
  [metadata-providerable                      :- ::lib.schema.metadata/metadata-providerable
   {:keys [snippet-name snippet-id], :as tag} :- ::lib.schema.template-tag/template-tag
   _params]
  (let [snippet-id (or snippet-id
                       (throw (ex-info (tru "Unable to resolve Snippet: missing `:snippet-id`")
                                       {:tag tag, :type qp.error-type/invalid-parameter})))
        snippet    (or (lib.metadata/native-query-snippet metadata-providerable snippet-id)
                       (throw (ex-info (tru "Snippet {0} {1} not found." snippet-id (pr-str snippet-name))
                                       {:snippet-id   snippet-id
                                        :snippet-name snippet-name
                                        :tag          tag
                                        :type         qp.error-type/invalid-parameter})))]
    (lib/parsed-referenced-query-snippet-param (:id snippet) (:content snippet))))

(mu/defmethod parse-tag :temporal-unit :- ::params.types/temporal-unit
  [metadata-providerable                      :- ::lib.schema.metadata/metadata-providerable
   {:keys [required field-id alias] :as tag} :- ::lib.schema.template-tag/template-tag
   params                                    :- [:maybe [:sequential ::lib.schema.parameter/parameter]]]
  (let [matching-param       (when-let [matching-params (not-empty (tag-params tag params))]
                               (when (> (count matching-params) 1)
                                 (throw (ex-info (tru "Error: multiple values specified for parameter; non-Field Filter parameters can only have one value.")
                                                 {:type
                                                  qp.error-type/invalid-parameter
                                                  :template-tag        tag
                                                  :matching-parameters params})))
                               (first matching-params))
        param-value          (:value matching-param)
        nil-value?           (and matching-param
                                  (nil? param-value))
        valid-temporal-units (into #{}
                                   (map name)
                                   (lib/available-temporal-units))]
    (when-not (or (nil? param-value) (valid-temporal-units param-value))
      (throw (ex-info (tru "Error: invalid value specified for temporal-unit parameter.")
                      {:value param-value
                       :expected valid-temporal-units})))
    (let [field (or (some->> field-id (lib.metadata/field metadata-providerable))
                    (throw (ex-info (tru "Can''t find field with ID: {0}" field-id)
                                    {:field-id field-id, :type qp.error-type/invalid-parameter})))
          value (or (:value matching-param)
                    (when (and nil-value? (not required))
                      lib/parsed-param-no-value-placeholder)
                    (:default tag)
                    (if required
                      (throw (missing-required-param-exception (:display-name tag)))
                      lib/parsed-param-no-value-placeholder))]
      (lib/parsed-temporal-unit-param field value alias))))

;;; Non-FieldFilter Params (e.g. WHERE x = {{x}})

(mu/defn- param-value-for-raw-value-tag
  "Get the value that should be used for a raw value (i.e., non-Field filter) template tag from `params`."
  [tag    :- ::lib.schema.template-tag/template-tag
   params :- [:maybe [:sequential ::lib.schema.parameter/parameter]]]
  (let [matching-params (tag-params tag params)
        real-values     (into #{} (keep :value)   matching-params)
        defaults        (into #{} (keep :default) matching-params)]
    (cond
      ;; Multiple parameters with different values set does not make sense.
      (> (count real-values) 1)
      (throw (multiple-conflicting-param-values-exception (:display-name tag)))

      ;; A single real value wins.
      (= (count real-values) 1)   (first real-values)
      ;; If some parameters matched, but none have values, AND this tag is not required, then return a blank value.
      (and (seq matching-params)
           (not (:required tag))) lib/parsed-param-no-value-placeholder

      ;; Prefer the default value of the tag over those of the parameters.
      (:default tag)              (:default tag)
      ;; If there are conflicting default values among the parameters, throw.
      (> (count defaults) 1)
      (throw (multiple-conflicting-default-values-exception (:display-name tag)))
      ;; If there is exactly one (distinct) default value among the matching parameters, use it.
      (= (count defaults) 1)      (first defaults)
      ;; No value at all - throw if this tag was required.
      (:required tag)             (throw (missing-required-param-exception (:display-name tag)))
      ;; Fall back to no value.
      :else                       lib/parsed-param-no-value-placeholder)))

(doseq [tag-type [:number :text :date :boolean]]
  (defmethod parse-tag tag-type
    [_metadata-providerable tag params]
    (param-value-for-raw-value-tag tag params)))

(mu/defn- current-user-id-param-value :- [:maybe ::lib.schema.id/user]
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable]
  (or (when (map? metadata-providerable)
        (get-in metadata-providerable [:info :executed-by]))
      api/*current-user-id*))

;;; Parsing Values

(mu/defn- parse-number :- number?
  "Parse a string like `1` or `2.0` into a valid number. Done mostly to keep people from passing in
  things that aren't numbers, like SQL identifiers. When the value is an integer outside the Long range, BigInteger
  is returned."
  [s :- :string]
  (if (re-find #"\." s)
    (Double/parseDouble s)
    (or (parse-long s) (biginteger s))))

(mu/defn- value->number :- [:or number? [:sequential {:min 1} number?]]
  "Parse a 'numeric' param value. Normally this returns an integer or floating-point number, but as a somewhat
  undocumented feature it also accepts comma-separated lists of numbers. This was a side-effect of the old parameter
  code that unquestioningly substituted any parameter passed in as a number directly into the SQL. This has long been
  changed for security purposes (avoiding SQL injection), but since users have come to expect comma-separated numeric
  values to work we'll allow that (with validation) and return a vector to be converted to a list in the native query."
  [value :- [:or number? :string [:sequential [:or number? :string]]]]
  (cond
    ;; already parsed
    (number? value)
    value
    ;; newer operators use vectors as their arguments even if there's only one
    (vector? value)
    (u/many-or-one (mapv value->number value))
    ;; if the value is a string, then split it by commas in the string. Usually there should be none.
    ;; Parse each part as a number.
    (string? value)
    (u/many-or-one (mapv parse-number (str/split value #",")))))

(mu/defn- parse-value-for-field-type :- :any
  "Do special parsing for value for a (presumably textual) FieldFilter (`:type` = `:dimension`) param (i.e., attempt
  to parse it as appropriate based on the base type and semantic type of the Field associated with it). These are
  special cases for handling types that do not have an associated parameter type (such as `date` or `number`), such as
  UUID fields."
  [effective-type :- ::lib.schema.common/base-type
   value          :- :string]
  (cond
    (isa? effective-type :type/UUID)
    (UUID/fromString value)

    (isa? effective-type :type/Number)
    (value->number value)

    :else
    value))

(mu/defn- update-filter-for-field-type :- ::parsed-param-value
  "Update a Field Filter with a textual, or sequence of textual, values. The base type and semantic type of the field
  are used to determine what 'semantic' type interpretation is required (e.g. for UUID fields)."
  [{field :field, {value :value} :value, :as field-filter} :- ::params.types/field-filter]
  (let [effective-type ((some-fn :effective-type :base-type) field)
        new-value (cond
                    (string? value)
                    (parse-value-for-field-type effective-type value)

                    (and (sequential? value)
                         (every? string? value))
                    (mapv (partial parse-value-for-field-type effective-type) value))]
    (when (not= value new-value)
      (log/tracef "updated filter value for base-type: %s"
                  (pr-str effective-type)))
    (cond-> field-filter
      new-value (assoc-in [:value :value] new-value))))

(mu/defn- parse-value-for-type :- ::parsed-param-value
  "Parse a `value` based on the type chosen for the param, such as `text` or `number`. (Depending on the type of param
  created, `value` here might be a raw value or a map including information about the Field it references as well as a
  value.) For numbers, dates, and the like, this will parse the string appropriately; for `text` parameters, this will
  additionally attempt handle special cases based on the base type of the Field, for example, parsing params for UUID
  base type Fields as UUIDs."
  [param-type :- ::lib.schema.template-tag/type
   value      :- ::parsed-param-value]
  (cond
    (= value lib/parsed-param-no-value-placeholder)
    value

    (= param-type :number)
    (value->number value)

    (= param-type :date)
    (lib/parsed-date-param value)

    ;; Field Filters
    (and (= param-type :dimension)
         (= (get-in value [:value :type]) :number))
    (update-in value [:value :value] value->number)

    (sequential? value)
    (mapv (partial parse-value-for-type param-type) value)

    ;; Field Filters with "special" base types
    (and (= param-type :dimension)
         (get-in value [:field :base-type]))
    (update-filter-for-field-type value)

    :else
    value))

(mu/defn- value-for-tag :- ::parsed-param-value
  "Given a map `tag` (a value in the `:template-tags` dictionary) return the corresponding value from the `params`
   sequence. The `value` is something that can be compiled to SQL via `->replacement-snippet-info`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   tag                   :- ::lib.schema.template-tag/template-tag
   params                :- [:maybe [:sequential ::lib.schema.parameter/parameter]]]
  (try
    (parse-value-for-type (:type tag) (if (lib/current-user-id-template-tag? tag)
                                        (current-user-id-param-value metadata-providerable)
                                        (parse-tag metadata-providerable tag params)))
    (catch Throwable e
      (throw (ex-info (tru "Error determining value for parameter {0}: {1}"
                           (pr-str (:name tag))
                           (ex-message e))
                      {:tag    tag
                       :type   (param-error-type e)
                       :params params}
                      e)))))

(mu/defn stage->params-map :- [:map-of ::lib.schema.common/non-blank-string ::parsed-param-value]
  "Extract parameters info from `query`. Return a map of parameter name -> value.

    (stage->params-map metadata-provider stage)
    ->
    {:checkin_date #t \"2019-09-19T23:30:42.233-07:00\"}

  Note that this takes a `metadata-providerable` plus `stage` rather than the more typical `query` plus `stage-number`
  because it ultimately called for all stages of a query (even ones inside joins) by
  [[metabase.query-processor.middleware.parameters/expand-stage]]. "
  [metadata-providerable                                 :- ::lib.schema.metadata/metadata-providerable
   {tags :template-tags, params :parameters, :as _stage} :- ::lib.schema/stage]
  (log/tracef "Building params map out of %d tag(s) and %d param(s)" (count tags) (count params))
  (try
    (into {} (for [{tag-name :name, :as tag} tags
                   :let                      [v (value-for-tag metadata-providerable tag params)]]
               (do
                 (log/tracef "Resolved value for tag %s" (pr-str tag-name))
                 (let [k' (or (lib/match-and-normalize-tag-name tag-name) tag-name)]
                   [k' v]))))
    (catch Throwable e
      (throw (ex-info (tru "Error building query parameter map: {0}" (ex-message e))
                      {:type   (param-error-type e)
                       :tags   tags
                       :params params}
                      e)))))

(mu/defn referenced-card-ids :- [:set ::lib.schema.id/card]
  "Return a set of all Card IDs referenced in the parameters in `params-map`. This should be added to the (inner) query
  under the `:query-permissions/referenced-card-ids` key when doing parameter expansion."
  [params-map :- [:map-of ::lib.schema.common/non-blank-string ::parsed-param-value]]
  (into #{}
        (keep (fn [param]
                (when (lib/parsed-referenced-card-query-param? param)
                  (:card-id param))))
        (vals params-map)))
