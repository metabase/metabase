(ns metabase.actions.execution
  (:require
   [clojure.set :as set]
   [medley.core :as m]
   [metabase.actions.actions :as actions]
   [metabase.actions.args :as actions.args]
   [metabase.actions.audit :as actions.audit]
   [metabase.actions.db :as actions.db]
   [metabase.actions.http-action :as actions.http-action]
   [metabase.actions.models :as action]
   [metabase.actions.schema :as actions.schema]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.driver.connection :as driver.conn]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.model-persistence.core :as model-persistence]
   [metabase.models.interface :as mi]
   [metabase.parameters.schema :as parameters.schema]
   [metabase.queries.models.query :as query]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2]))

(def ^:private RequestParameters
  "Parameters as passed in from an endpoint, of shape `{<parameter-id> <value>}`. A value may be any JSON value, which
  [[execute-action!]] checks, so that a bad one gets a 400 that names its parameter."
  [:maybe [:map-of ::lib.schema.parameter/id ::actions.schema/execute-parameter-value]])

(defn- check-parameter-values
  "Throws a 400 `invalid-parameters` whose `:errors` name, by parameter id, each value of `request-parameters` that is
  neither a scalar nor a list of scalars."
  [request-parameters]
  (when-let [errors (not-empty
                     (into {}
                           (keep (fn [[id value]]
                                   (when-not (mr/validate ::lib.schema.parameter/parameter.value value)
                                     [id (tru "This value must be a string, a number, a boolean, null or a list of them.")])))
                           request-parameters))]
    (let [message (tru "The parameters are invalid: {0}" (actions.http-action/errors-summary errors))]
      ;; the message in the data too, since the API's error handling sends only the `:errors` of an error that has them
      (throw (ex-info message {:status-code 400 :error-code "invalid-parameters" :message message :errors errors})))))

(def ^:private ExecuteActionOpts
  [:map {:closed true}
   [:context             {:optional true} [:maybe :keyword]]
   [:dashboard-id        {:optional true} [:maybe ms/PositiveInt]]
   ;; any keyword, so that a grant no endpoint gives is refused by the HTTP branch rather than by this schema, which
   ;; production doesn't check
   [:http-grant          {:optional true} [:maybe :keyword]]
   [:data-app            {:optional true} [:maybe [:map
                                                   [:id        {:optional true} ms/PositiveInt]
                                                   [:slug      {:optional true} [:maybe :string]]
                                                   [:entity_id {:optional true} [:maybe :string]]]]]
   [:client-request-id   {:optional true} [:maybe :string]]
   ;; an HTTP action's call only: a superuser's skip of the stored result, and a read hook's call
   [:fresh?              {:optional true} [:maybe :boolean]]
   [:read?               {:optional true} [:maybe :boolean]]])

(defn- check-action-read-perms
  "Throws a permissions error unless the current user, when there is one, can read `action`."
  [action]
  (when (and api/*current-user-id* (not (mi/can-read? (t2/hydrate action :can_read))))
    (throw (ex-info (tru "You do not have permissions to run this action.")
                    {:type qp.error-type/missing-required-permissions, :status-code 403}))))

(mu/defn query-with-parameter-values :- ::lib.schema/query
  "The query of `action`, a query action, with `parameter-values`, of shape `{<parameter-id> <value>}`, as the values of
  the action's parameters."
  [{query :dataset_query, :as action} :- ::actions.schema/action.executable
   parameter-values                   :- RequestParameters]
  (lib/with-parameters
    query
    (vec (for [parameter (:parameters action)]
           ;; the query gets the parameter values, not the frontend's widget settings
           (-> parameter
               (select-keys [:id :type :target :slug :name :default :required :options])
               (assoc :value (get parameter-values (:id parameter))))))))

(mu/defn- execute-query-action!
  "Execute a `QueryAction` with parameters as passed in from an
  endpoint of shape `{<parameter-id> <value>}`.

  `action` should already be hydrated with its `:card`. `opts` carries the audit attribution from the endpoint."
  [{query :dataset_query, action-id :id, :as action} :- ::actions.schema/action.executable
   request-parameters :- RequestParameters
   opts                :- [:maybe ExecuteActionOpts]]
  (log/tracef "Executing action %d" action-id)
  (driver.conn/with-write-connection
    (try
      (let [substituted-query (query-with-parameter-values action request-parameters)
            parameters        (:parameters substituted-query)
            ;; the routed destination database and the impersonation flag are only knowable from inside the
            ;; writeback QP's middleware stack
            execution-context (volatile! nil)]
        (actions.audit/with-audited-execution
          {:action       :query/execute
           :action-id    action-id
           :dashboard-id (:dashboard-id opts)
           :database-id  (:database substituted-query)
           :user-id      api/*current-user-id*
           :context      (:context opts :action-execute)
           :native?      true
           :template     (dissoc query :parameters :info)
           :inputs       (filterv (comp some? :value) parameters)}
          (fn [result]
            (merge {:result_rows (or (:rows-affected result) 0)} @execution-context))
          (do
            (check-action-read-perms action)
            (qp/do-with-captured-execution-context #(qp/execute-write-query! substituted-query)
                                                   #(vreset! execution-context %)))))
      (catch Throwable e
        (if (= (:type (u/all-ex-data e)) qp.error-type/missing-required-permissions)
          (api/throw-403 e)
          (throw (ex-info (format "Error executing Action: %s" (ex-message e))
                          {:action     action
                           :parameters request-parameters}
                          e)))))))

(mu/defn- implicit-action-table
  "The Table, with its Fields, that the implicit `action` writes to: its model's source Table when it has a model."
  [{model-id :model_id, table-id :table_id} :- ::actions.schema/action.executable]
  (let [table-id (if model-id
                   (:table-id (query/query->database-and-table-ids (actions.db/card-query model-id)))
                   table-id)]
    (first (when table-id (actions.db/tables-with-fields [table-id])))))

(defn- execute-custom-action! [action request-parameters opts]
  (actions/check-actions-enabled action)
  (try
    (execute-query-action! action request-parameters opts)
    (catch Exception e
      (log/errorf "Error executing action: %s" (ex-message e))
      (if-let [ed (ex-data e)]
        (let [ed (cond-> ed
                   (and (nil? (:status-code ed))
                        (= (:type ed) :missing-required-permissions))
                   (assoc :status-code 403)

                   (nil? (:message ed))
                   (assoc :message (ex-message e)))]
          (if (= (ex-data e) ed)
            (throw e)
            (throw (ex-info (ex-message e) ed e))))
        {:body {:message (or (ex-message e) (tru "Error executing action."))}
         :status 500}))))

(defn- check-no-extra-parameters
  "Check that the given request parameters do not contain any parameters that are not in the given set of destination parameter ids"
  [request-parameters destination-param-ids]
  (let [extra-parameters (set/difference (set (keys request-parameters))
                                         (set destination-param-ids))]
    (api/check (empty? extra-parameters)
               400
               {:status-code            400
                :message                (tru "No destination parameter found for {0}. Found: {1}"
                                             (pr-str extra-parameters)
                                             (pr-str destination-param-ids))
                :type                   qp.error-type/invalid-parameter
                :parameters             request-parameters
                :destination-parameters destination-param-ids})))

(def ^:private legacy->current
  {:row/create :model.row/create
   :row/update :model.row/update
   :row/delete :model.row/delete})

(def ^:private ImplicitActionKind
  [:enum :model.row/create :model.row/update :model.row/delete])

(mu/defn- build-implicit-action-args :- [:map
                                         [:arg-map             [:or
                                                                ::actions.args/model.row.common
                                                                ::actions.args/model.row.delete]]
                                         [:row-parameters      ::actions.args/row]
                                         [:pk-column           :string]
                                         [:pk-field-id         ::lib.schema.id/field]
                                         [:prefetch-parameters {:optional true} [:maybe ::parameters.schema/parameters]]]
  [{:keys [parameters] :as action} :- ::actions.schema/action.executable
   implicit-action                           :- ImplicitActionKind
   request-parameters                        :- RequestParameters]
  (let [{database-id :db_id
         table-id    :id :as table} (implicit-action-table action)
        table-fields             (if (:model_id action)
                                   (:fields table)
                                   (action/table-action-fields table))
        pk-fields                (filterv #(isa? (:semantic_type %) :type/PK) table-fields)
        slug->field-name         (->> table-fields
                                      (map (juxt (comp u/slugify :name) :name))
                                      (into {})
                                      (m/filter-keys (set (map :id parameters))))
        _                        (api/check (action/unique-field-slugs? table-fields)
                                            400
                                            (tru "Cannot execute implicit action on a table with ambiguous column names."))
        _                        (api/check (= (count pk-fields) 1)
                                            400
                                            (tru "Must execute implicit action on a table with a single primary key."))
        _                        (check-no-extra-parameters request-parameters (keys slug->field-name))
        pk-field                 (first pk-fields)
        ;; Ignore params with nil values; the client doesn't reliably omit blank, optional parameters from the
        ;; request. See discussion at #29049
        simple-parameters        (->> (update-keys request-parameters slug->field-name)
                                      (filter (fn [[_k v]] (some? v)))
                                      (into {}))
        pk-field-name            (:name pk-field)
        row-parameters           (cond-> simple-parameters
                                   (not= implicit-action :model.row/create) (dissoc pk-field-name))
        requires-pk?             (contains? #{:model.row/delete :model.row/update} implicit-action)]
    (api/check (or (not requires-pk?)
                   (some? (get simple-parameters pk-field-name)))
               400
               (tru "Missing primary key parameter: {0}"
                    (pr-str (u/slugify (:name pk-field)))))
    (cond-> {:arg-map        {:database database-id
                              :table-id table-id}
             :row-parameters row-parameters
             :pk-column      pk-field-name
             :pk-field-id    (:id pk-field)}

      requires-pk?
      (assoc-in [:arg-map :pk] {pk-field-name (get simple-parameters pk-field-name)})

      requires-pk?
      (assoc :prefetch-parameters [{:id     "metabase.actions.execution/prefetch-parameters-pk"
                                    :target [:dimension [:field (:id pk-field) nil]]
                                    :type   (if (isa? (:base_type pk-field) :type/Number)
                                              :number/=
                                              :string/=)
                                    :value  [(get simple-parameters pk-field-name)]}]))))

(defn- parse-implicit-action [action-instance]
  (let [k (keyword (:kind action-instance))]
    (legacy->current k k)))

(defn- with-parameter-columns-only
  "`result` of the implicit `action` with its `:created-row` limited to the primary key column `pk-column` and the
  columns the action has parameters for, as its form and prefill are, which leaves out the sensitive columns."
  [result {:keys [parameters]} pk-column]
  (let [columns (into #{(u/slugify pk-column)} (map :id) parameters)]
    (m/update-existing result :created-row #(m/filter-keys (comp columns u/slugify name) %))))

(defn- execute-implicit-action!
  [{model-id :model_id, :as action} request-parameters opts]
  (let [implicit-action (parse-implicit-action action)
        {:keys [arg-map row-parameters pk-column]} (build-implicit-action-args action implicit-action request-parameters)
        _               (api/check (or (= implicit-action :model.row/delete) (seq row-parameters))
                                   400
                                   (tru "Implicit parameters must be provided."))
        arg-map         (cond-> arg-map
                          (= implicit-action :model.row/create)
                          (assoc :create-row row-parameters)

                          (= implicit-action :model.row/update)
                          (assoc :update-row row-parameters))]
    (binding [qp.perms/*card-id* model-id]
      (-> (actions/perform-action! implicit-action arg-map {:scope        (if model-id
                                                                            {:model-id model-id}
                                                                            {:table-id (:table_id action)})
                                                            :policy       :model-action
                                                            :action-id    (:id action)
                                                            :dashboard-id (:dashboard-id opts)
                                                            :context      (:context opts :action-execute)
                                                            :check-access #(check-action-read-perms action)})
          (with-parameter-columns-only action pk-column)))))

(defn remap-parameter-keys
  "Translate incoming `parameters` keys to the destination parameter `:id` the
   downstream executor expects.

   Query-action parameters have UUID `:id`s with human-readable `:slug` aliases;
   the FE typically sends keys by `:slug` (that's what shows up in the typed
   schema export and in the action editor UI). Implicit-action parameters use
   a slug-form value as their `:id`, so the keys already match.

   Resolution order per incoming key:
     1. Already matches a destination `:id` → passed through.
     2. Matches a destination `:slug` → remapped to that parameter's `:id`.
     3. No match → passed through unchanged so the downstream validator still
        reports it as 'no destination parameter found'."
  [{action-params :parameters} parameters]
  (let [valid-ids (into #{} (map :id) action-params)
        slug->id  (into {} (keep (fn [p] (when-let [s (:slug p)] [s (:id p)]))) action-params)]
    (update-keys parameters
                 (fn [k]
                   (cond
                     (contains? valid-ids k) k
                     (contains? slug->id k)  (get slug->id k)
                     :else                   k)))))

(mu/defn- with-default-values :- RequestParameters
  "`request-parameters`, of shape `{<parameter-id> <value>}`, with the default value of each parameter of `action` that
  `request-parameters` leaves out and that has a default. Throws a 400 when `request-parameters` gives a value for a
  hidden parameter or for no parameter of `action`."
  [action             :- ::actions.schema/action.executable
   request-parameters :- RequestParameters]
  (let [;; if a value is supplied for a hidden parameter, it should raise an error
        field-settings         (get-in action [:visualization_settings :fields])
        hidden-param-ids       (->> (vals field-settings)
                                    (filter :hidden)
                                    (map :id))
        destination-param-ids  (set/difference (set (map :id (:parameters action))) (set hidden-param-ids))
        _ (check-no-extra-parameters request-parameters destination-param-ids)
        ;; add default values for missing parameters (including hidden ones)
        all-param-ids          (set (map :id (:parameters action)))
        provided-param-ids     (set (keys request-parameters))
        missing-param-ids      (set/difference all-param-ids provided-param-ids)
        missing-param-defaults (into {}
                                     (keep (fn [param-id]
                                             (when-let [default-value (get-in field-settings [param-id :defaultValue])]
                                               [param-id default-value])))
                                     missing-param-ids)]
    (merge missing-param-defaults request-parameters)))

(mu/defn parameter-values :- RequestParameters
  "Returns the values of the parameters of `action` for a run from an `/api/action` execute endpoint with
  `request-parameters`, keyed by parameter id. `request-parameters` maps a parameter's id or slug to its value, and a
  parameter it leaves out takes its default value; one with no default has no entry. Throws a 400 when
  `request-parameters` gives a value for a hidden parameter or for no parameter of `action`."
  [action             :- ::actions.schema/action.executable
   request-parameters :- RequestParameters]
  (with-default-values action (remap-parameter-keys action request-parameters)))

(mu/defn execute-action!
  "Execute the given action with the given parameters of shape `{<parameter-id> <value>}`. An HTTP action runs only
  under the grant an endpoint puts in `opts`, as [[actions.http-action/execute!]] says, and checks each value against
  its parameter's type. Any other action throws a 400 `invalid-parameters`, whose `:errors` name the parameters, for a
  value that is neither a scalar nor a list of scalars."
  ([action              :- ::actions.schema/action.executable
    request-parameters  :- RequestParameters]
   (execute-action! action request-parameters nil))
  ([action              :- ::actions.schema/action.executable
    request-parameters  :- RequestParameters
    opts                :- [:maybe ExecuteActionOpts]]
   (workspaces/check-not-in-workspace-mode! "Actions")
   (if (actions.http-action/http-type? action)
     ;; refused without a grant, so dashcards, public links and every other caller of this function are refused
     ;; without having to be found
     (actions.http-action/execute! action request-parameters opts)
     (let [_                  (check-parameter-values request-parameters)
           request-parameters (with-default-values action request-parameters)]
       (case (:type action)
         :implicit
         (execute-implicit-action! action request-parameters opts)
         :query
         (execute-custom-action! action request-parameters opts)
         (throw (ex-info (tru "Unknown action type {0}." (name (:type action :unknown))) action)))))))

(mu/defn execute-dashcard!
  "Execute the given action in the dashboard/dashcard context with the given parameters
   of shape `{<parameter-id> <value>}."
  ([dashboard-id       :- ::lib.schema.id/dashboard
    dashcard-id        :- ::lib.schema.id/dashcard
    request-parameters :- RequestParameters]
   (execute-dashcard! dashboard-id dashcard-id request-parameters nil))
  ([dashboard-id       :- ::lib.schema.id/dashboard
    dashcard-id        :- ::lib.schema.id/dashcard
    request-parameters :- RequestParameters
    opts               :- [:maybe ExecuteActionOpts]]
   (let [dashcard (api/check-404 (actions.db/dashcard-in-dashboard dashcard-id dashboard-id))
         action (api/check-404 (action/select-action :id (:action_id dashcard) :archived false))]
     (analytics/track-event! :snowplow/action
                             {:event     :action-executed
                              :source    :dashboard
                              :type      (:type action)
                              :action_id (:id action)})
     (execute-action! action request-parameters (assoc opts :dashboard-id dashboard-id)))))

(defn- pk-row-query
  "A query for the row with the primary key `pk` of the Table with `table-id`, whose primary key Field is
  `pk-field-id`."
  [{database-id :database, :keys [table-id pk]} pk-field-id]
  (let [mp (lib-be/application-database-metadata-provider database-id)]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/filter (lib/= (lib.metadata/field mp pk-field-id)
                           (val (first pk)))))))

(defn- fetch-implicit-action-values
  [action request-parameters]
  (api/check (contains? #{:model.row/update :model.row/delete} (parse-implicit-action action))
             400
             (tru "Values can only be fetched for actions that require a Primary Key."))
  (check-action-read-perms action)
  (let [implicit-action (parse-implicit-action action)
        {:keys [arg-map pk-field-id prefetch-parameters]} (build-implicit-action-args action implicit-action request-parameters)
        info {:executed-by api/*current-user-id*
              :context     :action
              :action-id   (:id action)}
        result (model-persistence/with-persisted-substituion-disabled
                 (qp/process-query
                  (qp/userland-query
                   (if-let [model-id (:model_id action)]
                     (qp.card/query-for-card (actions.db/card model-id) prefetch-parameters nil nil)
                     (pk-row-query arg-map pk-field-id))
                   info)))
        ;; only expose values for fields that are not hidden
        hidden-param-ids (keep #(when (:hidden %) (:id %))
                               (vals (get-in action [:visualization_settings :fields])))
        exposed-param-ids (-> (set (map :id (:parameters action)))
                              (set/difference (set hidden-param-ids)))]
    (m/filter-keys
     #(contains? exposed-param-ids %)
     (zipmap
      (map (comp u/slugify :name) (get-in result [:data :cols]))
      (first (get-in result [:data :rows]))))))

(defn fetch-values
  "Fetch values to pre-fill implicit action execution - custom actions will return no values.
  Must pass in parameters of shape `{<parameter-id> <value>}` for primary keys."
  [action request-parameters]
  (if (= :implicit (:type action))
    (fetch-implicit-action-values action request-parameters)
    {}))
