(ns metabase-enterprise.sandbox.query-processor.middleware.sandboxing
  "Apply segmented a.k.a. sandboxing anti-permissions to the query, i.e. replace sandboxed Tables with the
  appropriate [[metabase-enterprise.sandbox.models.sandbox]]s (Sandboxes). See dox
  for [[metabase.permissions.models.permissions]] for a high-level overview of the Metabase permissions system."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.sandbox.api.util :as sandbox.api.util]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.analytics.settings :as analytics.settings]
   [metabase.api.common :as api :refer [*current-user* *current-user-id*]]
   [metabase.collections.core :as collections]
   ;; allowed (for now) since sandboxing needs to manipulate legacy metadata
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [metabase.legacy-mbql.schema :as mbql.s]
   [metabase.lib.core :as lib]
   [metabase.lib.field.util :as lib.field.util]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.result-metadata :as lib.metadata.result-metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.queries.models.card :as queries.card]
   [metabase.query-processor :as qp]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.util :as qp.util]
   [metabase.query-processor.util.persisted-cache :as qp.persisted]
   [metabase.request.core :as request]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

;;; TODO (Cam 9/9/25) -- we should probably kebab-case these when they come in
;;; from [[metabase-enterprise.sandbox.api.util/enforced-sandboxes-for-tables]] for consistency with all of the rest
;;; of the QP code. Or maybe add this to the Metadata Provider (or a special "Enterprise" Metadata Provider)?
(mr/def ::sandbox
  [:map {:closed true}
   [:id                   {:optional true} [:maybe :int]]
   [:group_id             {:optional true} [:maybe :int]]
   [:table_id             ::lib.schema.id/table]
   [:card_id              {:optional true} [:maybe ::lib.schema.id/card]]
   [:table                {:optional true} [:maybe :metabase.warehouse-schema.schema/table]]
   [:attribute_remappings {:optional true} [:maybe
                                            [:map-of
                                             #_attribute-name ::lib.schema.common/non-blank-string
                                             #_target         ::lib.schema.parameter/target]]]
   [:upgrade_failure      {:optional true} [:maybe ::sandbox.schema/upgrade-failure]]])

(mu/defn- query->all-table-ids :- [:maybe [:set ::lib.schema.id/table]]
  [query :- ::lib.schema/query]
  (u/prog1 (lib/all-source-table-ids query)
    (when (seq <>)
      (lib.metadata/bulk-metadata-or-throw query :metadata/table <>))))

(mu/defn assert-one-sandbox-per-table
  "Make sure all referenced Tables have at most one Sandbox."
  [sandboxes :- [:sequential ::sandbox]]
  (doseq [[table-id sandboxes] (group-by :table_id sandboxes)
          :when                (> (count sandboxes) 1)]
    (throw (ex-info (tru "Found more than one group table access policy for user ''{0}''"
                         (:email @*current-user*))
                    {:type                 qp.error-type/client
                     :access-policy-error? true
                     :table-id             table-id
                     :sandboxes            sandboxes
                     :user                 *current-user-id*
                     :group-ids            (map :group_id sandboxes)}))))

(mu/defn- tables->sandboxes :- [:maybe [:sequential ::sandbox]]
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   table-ids             :- [:maybe [:set ::lib.schema.id/table]]]
  (when (seq table-ids)
    (let [thunk (fn []
                  (let [sandboxes (sandbox.api.util/enforced-sandboxes-for-tables table-ids)]
                    (when (seq sandboxes)
                      (assert-one-sandbox-per-table sandboxes)
                      sandboxes)))
          ks    [::tables->sandboxes *current-user-id* table-ids]]
      (lib.metadata/general-cached-value metadata-providerable ks thunk))))

(mu/defn- query->table-id->sandbox :- [:maybe [:map-of ::lib.schema.id/table ::sandbox]]
  [query :- ::lib.schema/query]
  {:pre [(some? *current-user-id*)]}
  (let [table-ids (query->all-table-ids query)
        sandboxes (some->> table-ids (tables->sandboxes query))]
    (when (seq sandboxes)
      (m/index-by :table_id sandboxes))))

(mu/defn- target->field-id :- [:maybe ::lib.schema.id/field]
  "If a parameter `:target` contains a `:field` clause with an integer Field ID, return that ID."
  [target :- ::lib.schema.parameter/target]
  ;; parameter targets still use legacy field refs for whatever wacko reason
  (match/match-one target
    [:field (field-id :guard pos-int?) _opts] field-id))

(mu/defn- target-field->base-type :- [:maybe ::lib.schema.common/base-type]
  "If the `:target` of a parameter contains a `:field` clause, return the base type corresponding to the Field it
  references. Otherwise returns `nil`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   target-field-clause   :- ::lib.schema.parameter/target]
  (when-let [field-id (target->field-id target-field-clause)]
    (:base-type (lib.metadata/field metadata-providerable field-id))))

(defn- attr-value->param-value
  "Take an `attr-value` with a desired `target-type` and coerce to that type if need be. If not type is given or it's
  already correct, return the original `attr-value`"
  [target-type attr-value]
  (let [attr-string? (string? attr-value)]
    (cond
      ;; If the attr-value is a string and the target type is integer, parse it as a long
      (and attr-string? (isa? target-type :type/Integer))
      (parse-long attr-value)
      ;; If the attr-value is a string and the target type is float, parse it as a double
      (and attr-string? (isa? target-type :type/Float))
      (parse-double attr-value)
      ;; No need to parse it if the type isn't numeric or if it's already a number
      :else
      attr-value)))

(defn- attr-remapping->parameter [metadata-providerable login-attributes [attr-name target]]
  (let [attr-value      (get login-attributes attr-name)
        field-base-type (target-field->base-type metadata-providerable target)]
    (when (or (not attr-value)
              (and (coll? attr-value) (empty? attr-value))
              (and (string? attr-value) (str/blank? attr-value)))
      (throw (ex-info (tru "Query requires user attribute `{0}`" (name attr-name))
                      {:type                  qp.error-type/missing-required-parameter
                       :access-policy-error? true})))
    (when (coll? attr-value)
      (throw (ex-info (tru "User attribute `{0}` must be a single value" (name attr-name))
                      {:type                  qp.error-type/invalid-parameter
                       :access-policy-error? true
                       :attribute-name        attr-name})))
    (let [param-value (attr-value->param-value field-base-type attr-value)]
      (when (nil? param-value)
        ;; Without this a nil `param-value` propagates as `[nil]`, which
        ;; `parameters.mbql/expand` treats as "no value" and filter is dropped. (#81821)
        (throw (ex-info (tru "User attribute `{0}` value `{1}` cannot be coerced to column type {2}"
                             (name attr-name) attr-value field-base-type)
                        {:type                  qp.error-type/invalid-parameter
                         :access-policy-error? true
                         :attribute-name        attr-name
                         :attribute-value       attr-value
                         :field-base-type       field-base-type})))
      {:type   (if (and field-base-type (isa? field-base-type :type/Number))
                 :number/=
                 :string/=)
       :target target
       ;; :number/= and :string/= are variadic operators that require a sequential value
       :value  [param-value]})))

(mu/defn- sandbox->parameters :- [:maybe [:sequential ::lib.schema.parameter/parameter]]
  [metadata-providerable                        :- ::lib.schema.metadata/metadata-providerable
   {attribute-remappings :attribute_remappings} :- ::sandbox]
  (mapv (partial attr-remapping->parameter metadata-providerable (api/current-user-attributes))
        attribute-remappings))

(mu/defn- preprocess-query :- ::lib.schema/query
  [query :- ::lib.schema/query]
  (try
    (lib/without-cleaning
     (fn []
       (request/as-admin
         ;; preprocessing normally loses metadata attached to the last stage, since legacy MBQL syntax does not
         ;; support it and preprocessing roundtrips to legacy and back a few times... to make sure it's preserved,
         ;; append an extra dummy stage before preprocessing and then toss it when we're done.
         (-> query
             lib/append-stage
             qp.preprocess/preprocess
             (update :stages pop)))))
    (catch Throwable e
      (throw (ex-info (tru "Error preprocessing query when applying Sandbox: {0}" (ex-message e))
                      {:query query}
                      e)))))

(mu/defn card-id->underlying-query :- ::lib.schema/query
  "Return the source query info for Card with `card-id`. Pass true as the optional second arg `log?` to enable
  logging. (The circularity check calls this and will print more than desired)"
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card-id               :- ::lib.schema.id/card]
  (let [;; todo: we need to cache this. We are running this in preprocess, compile, and then again
        card           (or (lib.metadata/card metadata-providerable card-id)
                           (throw (ex-info (tru "Card {0} does not exist." card-id)
                                           {:card-id card-id})))
        persisted-info (:lib/persisted-info card)
        persisted?     (qp.persisted/can-substitute? card persisted-info)
        query          (lib/card->underlying-query metadata-providerable card)]
    (log/debugf "Fetched query from Card %s" card-id)
    (cond-> query
      ;; This will be applied, if still appropriate, by the persistence middleware
      persisted?
      (assoc :persisted-info/native
             (qp.persisted/persisted-info-native-query
              (u/the-id (lib.metadata/database metadata-providerable))
              persisted-info)))))

(mu/defn- card-sandbox->query :- ::lib.schema/query
  [metadata-providerable          :- ::lib.schema.metadata/metadata-providerable
   {card-id :card_id :as sandbox} :- ::sandbox]
  (update (card-id->underlying-query metadata-providerable card-id)
          :parameters
          concat
          (sandbox->parameters metadata-providerable sandbox)))

(mu/defn- table-sandbox->query :- ::lib.schema/query
  [metadata-providerable             :- ::lib.schema.metadata/metadata-providerable
   {table-id :table_id, :as sandbox} :- ::sandbox]
  (-> (lib/query metadata-providerable (lib.metadata/table metadata-providerable table-id))
      (assoc :parameters (sandbox->parameters metadata-providerable sandbox))))

(mu/defn- native-query-metadata :- [:maybe [:sequential {:min 1} ::mbql.s/legacy-column-metadata]]
  [query :- ::lib.schema/query]
  (let [result
        ;; Rebind *result* in case the outer query is being streamed back to the client. The streaming code binds this
        ;; to a custom handler, and we don't want to accidentally terminate the stream here!
        ;; This query gets its own cancellation channel too: finishing closes it, and the outer query has yet to run.
        (binding [qp.pipeline/*result* qp.pipeline/default-result-handler]
          (request/as-admin
            (qp.pipeline/do-with-own-canceled-chan #(qp/process-query query))))]
    (when-not (= (:status result) :completed)
      (throw (ex-info "Error running query to determine metadata"
                      {:query query, :result result})))
    (-> result :data :results_metadata :columns not-empty)))

(mu/defn- ensure-native-queries-have-metadata :- ::lib.schema/query
  "Add `:source-metadata` to a `source-query` if needed. If the source metadata had to be resolved (because Card with
  `card-id`) didn't already have it, save it so we don't have to resolve it again next time around."
  [query   :- ::lib.schema/query
   card-id :- [:maybe ::lib.schema.id/card]]
  (or (when (= (count (:stages query)) 1)
        (let [first-stage (lib/query-stage query 0)]
          (when (and (lib/native-stage? first-stage)
                     (empty? (get-in first-stage [:lib/stage-metadata :columns])))
            (when-let [cols (not-empty (native-query-metadata query))]
              (when card-id
                (log/infof "Saving results metadata for Sandbox Card %d" card-id)
                ;; TODO (Cam 9/9/25) -- we should switch to saving Lib-style metadata in the app DB instead of legacy
                ;; style in the near future
                (queries.card/update-cards! [{:id card-id :result_metadata cols}] {:writer :sync}))
              (lib/update-query-stage query 0 assoc :lib/stage-metadata (lib/->normalized-stage-metadata cols))))))
      query))

(defn- database-error?
  "Whether `e` or one of its causes comes from a database."
  [e]
  (some #(instance? SQLException %) (u/full-exception-chain e)))

(defn- do-marking-access-policy-errors
  "Call `thunk`, and add `:access-policy-error?` to the data of an exception that does not come from a database."
  [thunk]
  (try
    (thunk)
    (catch clojure.lang.ExceptionInfo e
      (throw (if (database-error? e)
               e
               (ex-info (ex-message e) (assoc (ex-data e) :access-policy-error? true) e))))))

(defn- bad-configuration
  [{sandbox-id :id, table-id :table_id} reason]
  (log/warnf "Sandbox %s on table %s is misconfigured. Access will be denied: %s" sandbox-id table-id reason)
  (ex-info (tru "Ask your admin for help - there is a problem with permissions configuration.")
           {:type                 qp.error-type/bad-configuration
            :access-policy-error? true
            :is-curated           true
            :sandbox-id           sandbox-id
            :table-id             table-id}))

(defn- check-not-failed
  "Throws a configuration error when `sandbox` failed its upgrade. A failed sandbox has no query, and is never read as
  attribute-only."
  [{failure :upgrade_failure, :as sandbox}]
  (when failure
    (throw (bad-configuration sandbox "it failed its upgrade"))))

(defn- reached-cards
  "The Card with `card-id` and every Card it reads at any depth, by id, nil for each that does not exist."
  [metadata-providerable card-id]
  (let [ids   (into #{card-id}
                    (some->> (lib.metadata/card metadata-providerable card-id)
                             :dataset-query
                             not-empty
                             (lib/query metadata-providerable)
                             lib/all-source-card-ids-recursive))
        found (m/index-by :id (lib.metadata/bulk-metadata metadata-providerable :metadata/card ids))]
    (zipmap ids (map found ids))))

(defn- live-reference?
  "Whether the query of `card` still reads a segment, a measure or a snippet, whose content is not part of the copy."
  [metadata-providerable {query :dataset-query}]
  (when-let [query (some->> (not-empty query) (lib/query metadata-providerable))]
    (boolean (or (lib/all-segment-ids query)
                 (lib/all-measure-ids query)
                 (some #(= :snippet (:type %)) (lib/all-template-tags query))))))

(defn- check-owned-questions
  "Throws a configuration error unless the card of `sandbox` and every Card it reads at any depth are sandbox questions
  that `sandbox` owns, and none of their queries reads a segment, a measure or a snippet."
  [metadata-providerable {sandbox-id :id, card-id :card_id, :as sandbox}]
  (lib.metadata/general-cached-value
   metadata-providerable
   [::owned-questions sandbox-id card-id]
   (fn []
     (let [cards         (reached-cards metadata-providerable card-id)
           collection-id (collections/sandbox-questions-collection-id)
           owned         (if (and collection-id sandbox-id)
                           (sandbox.db/owned-sandbox-question-ids sandbox-id collection-id (vec (keys cards)))
                           #{})]
       (when-let [card-id (first (sort (remove owned (keys cards))))]
         (throw (bad-configuration sandbox (format "card %d is not one of its sandbox questions" card-id))))
       (when-let [card (first (filter #(live-reference? metadata-providerable %) (vals cards)))]
         (throw (bad-configuration sandbox (format "card %d reads a segment, a measure or a snippet" (:id card)))))
       true))))

(mu/defn- sandbox->query :- ::lib.schema/query
  "Get the query associated with a `sandbox`."
  [metadata-providerable           :- ::lib.schema.metadata/metadata-providerable
   {card-id :card_id, :as sandbox} :- ::sandbox]
  (check-not-failed sandbox)
  (let [query      (do-marking-access-policy-errors
                    (fn []
                      (when card-id
                        (check-owned-questions metadata-providerable sandbox))
                      ((if card-id
                         card-sandbox->query
                         table-sandbox->query) metadata-providerable sandbox)))
        preprocess (fn [query]
                     (do-marking-access-policy-errors
                      #(preprocess-query (assoc-in query [:middleware :disable-remaps?] true))))]
    (preprocess
     (try
       (ensure-native-queries-have-metadata query card-id)
       (catch clojure.lang.ExceptionInfo e
         ;; This ran the sandbox's query, and not every driver reports a lost connection as an SQLException.
         ;; Preprocessing does not run it, so an error there is in the sandbox itself, and takes the place of `e`.
         (preprocess query)
         (throw e))))))

(defn- project-only-columns-from-original-table
  "A sandbox query is only allowed to return columns returned by the original table. If the sandbox query returns
  anything else, log a warning telling people this is officially unsupported, then add a new stage to the query with
  `:fields` to only select the allowed columns.

  We probably should have had this error from day 1 but now there are sandboxes in the wild that do this so I guess we
  just have to work around them going forward."
  [metadata-providerable sandbox-query {original-table-id :table_id, sandbox-id :id, card-id :card_id}]
  (let [sandbox-cols       (lib/returned-columns sandbox-query)
        table-cols         (lib.metadata/fields metadata-providerable original-table-id)
        ;; `dissoc nil` guards against the rare case of a table-col without `:id` shadowing the name lookup for
        ;; sandbox cols (e.g. native) that also have no `:id`.
        table-by-id        (dissoc (m/index-by :id table-cols) nil)
        table-by-name      (m/index-by :name table-cols)
        ;; For nested fields (e.g. Mongo objects), the sandbox col's `:name` comes from
        ;; `add-parent-column-metadata` as `parent.child.leaf`, while `table-cols` carry the raw leaf `:name`.
        ;; Index table-cols by their parent-qualified name so name-only matching (native sandboxes, no `:id`)
        ;; still finds nested fields. See #75305.
        table-by-flat-name (m/index-by #(lib.field.util/parent-qualified-name metadata-providerable %)
                                       table-cols)
        find-table-col     (fn [{col-id :id, col-name :name}]
                             (or (get table-by-id col-id)
                                 (get table-by-name col-name)
                                 (get table-by-flat-name col-name)))
        hidden-col?        (fn [{col-id :id, col-name :name}]
                             (some (fn [table-col]
                                     (and (= :sensitive (:visibility-type table-col))
                                          (or (and col-id (= col-id (:id table-col)))
                                              (= col-name (:name table-col))
                                              (= col-name (lib.field.util/parent-qualified-name
                                                           metadata-providerable table-col)))))
                                   (lib.metadata/active-fields metadata-providerable original-table-id
                                                               {:include-sensitive? true})))
        fixed-cols         (remove (fn [{:keys [table-id], :as sandbox-col}]
                                     (if (and table-id
                                              (not= table-id original-table-id))
                                       (do
                                         (log/warnf (str "Sandbox %s (Card %s) of Table %d returns column %s from Table %d."
                                                         " Sandboxes can only include columns from the original Table, so the"
                                                         " column is left out.")
                                                    sandbox-id
                                                    card-id
                                                    original-table-id
                                                    (pr-str (:name sandbox-col))
                                                    table-id)
                                         true)
                                       (if-let [matching-table-col (find-table-col sandbox-col)]
                                         (do
                                           ;; this will throw an exception if types don't match up
                                           (sandbox/check-column-types-match sandbox-col matching-table-col)
                                           false)
                                         (do
                                           (if (hidden-col? sandbox-col)
                                             (log/debugf (str "Sandbox %s (Card %s) of Table %d returns column %s, which is hidden"
                                                              " (\"Do not include\") in the Table metadata, so the column is left out.")
                                                         sandbox-id
                                                         card-id
                                                         original-table-id
                                                         (pr-str (:name sandbox-col)))
                                             (log/warnf (str "Sandbox %s (Card %s) of Table %d returns column %s, which that Table"
                                                             " does not have (it may have been removed from the database), so the"
                                                             " column is left out. To fix this, select only columns of the Table in"
                                                             " Card %s, or re-save it.")
                                                        sandbox-id
                                                        card-id
                                                        original-table-id
                                                        (pr-str (:name sandbox-col))
                                                        card-id))
                                           true))))
                                   sandbox-cols)]
    (if (= fixed-cols sandbox-cols)
      sandbox-query
      (do
        (log/debug "Adding additional stage to query to work around bad sandbox with extra columns")
        (-> sandbox-query
            lib/append-stage
            (lib/with-fields (map lib/update-keys-for-col-from-previous-stage fixed-cols)))))))

(defn- merge-original-table-metadata [native-cols original-table-cols]
  (into []
        (keep (fn [table-col]
                (when-let [native-col (m/find-first #(= (:name %) (:name table-col))
                                                    native-cols)]
                  (cond-> (merge native-col table-col)
                    ;; If the table column would have had a coercion strategy applied, add some metadata keys to
                    ;; ensure the strategy is propagated to the first MBQL stage.
                    (:coercion-strategy table-col)
                    (assoc :qp/native-sandbox-column.force-coercion-strategy (:coercion-strategy table-col)
                           :qp/native-sandbox-column.propagate-coercion?     true)))))
        original-table-cols))

(defn- sandbox-exposed-field-ids
  "Set of original-table field-ids the sandbox actually returns. MBQL GTAPs' returned columns carry `:id` from the
  original table, so we take those ids directly. Native GTAPs' columns have only `:name` (no id), so bridge through
  the original table's `:name → :id` mapping. The `:name` fallback is degenerate for tables with same-name columns —
  those are unreachable through normal sync but we accept any matching id."
  [sandbox-query original-table-id]
  (let [sandbox-cols      (lib/returned-columns sandbox-query)
        direct-ids        (into #{} (keep :id) sandbox-cols)
        unresolved-names  (into #{}
                                (comp (remove :id) (keep :name))
                                sandbox-cols)
        name-resolved-ids (when (seq unresolved-names)
                            (into #{}
                                  (keep (fn [{col-name :name id :id}]
                                          (when (and id (contains? unresolved-names col-name))
                                            id)))
                                  (lib.metadata/fields sandbox-query original-table-id)))]
    (into direct-ids name-resolved-ids)))

(defn- filter-stage-fields-to-sandbox
  "When wrapping a sandbox subquery with a stage that carries a `:fields` clause from before the swap, drop any
  field-id refs the sandbox no longer exposes (e.g., a native GTAP that omits a column). Field refs by string name
  refer to the previous stage's output and are preserved. See #73339."
  [stage sandbox-field-ids]
  (m/update-existing stage :fields
                     (fn [fields]
                       (filterv (fn [field-ref]
                                  (let [[tag _opts id-or-name] field-ref]
                                    (or (not= tag :field)
                                        (not (integer? id-or-name))
                                        (contains? sandbox-field-ids id-or-name))))
                                fields))))

(mu/defn- apply-sandbox-to-stage :- [:and
                                     [:sequential {:min 1} ::lib.schema/stage]
                                     ::lib.schema.util/unique-uuids]
  "Apply a Sandbox to a `stage`, returning a vector of replacement stages."
  [query                            :- ::lib.schema/query
   path                             :- ::lib.walk/path
   {:keys [source-table] :as stage} :- ::lib.schema/stage
   sandbox                          :- ::sandbox]
  (let [sandbox-query      (sandbox->query query sandbox)
        sandbox-query      (project-only-columns-from-original-table query sandbox-query sandbox)
        new-source-stages  (mapv (fn [stage]
                                   (-> stage
                                       (assoc :query-permissions/sandboxed-table source-table)
                                       lib/fresh-uuids))
                                 (:stages sandbox-query))
        ;; merge stage metadata in the last source stage if needed
        new-source-stages  (m/update-existing-in new-source-stages
                                                 [(dec (count new-source-stages)) :lib/stage-metadata :columns]
                                                 (fn [cols]
                                                   (merge-original-table-metadata
                                                    cols
                                                    (lib/returned-columns query (lib.metadata/table query source-table)))))
        is-stage-in-join?  (->> path          ; [:stages 0 :joins 0 :stages 0]
                                (drop-last 3) ; [:stages 0 :joins]
                                last
                                (= :joins))
        ;; don't add a new additional stage IF WE'RE RECURSING INTO A JOIN and it only contains `:fields` and the last
        ;; of the `new-source-stages` already contains `:fields` anyway... the `:fields` for the join will just
        ;; basically be `SELECT *`, so at best this is completely unnecessary and at worst it can cause query failures
        ;; because the stuff in `:fields` can be wrong if some of those fields have been filtered out by the
        ;; sandbox (see #66781)
        skip-final-stage?  (and is-stage-in-join?
                                (:fields (last new-source-stages))
                                (empty? (->> (keys stage)
                                             (remove #{:source-table :fields})
                                             (remove qualified-keyword?))))
        ;; #73339: an implicit-join sub-stage gets `:fields` populated by the post-implicit-joins
        ;; `add-implicit-clauses` pass *from the original table's column set*, then we land here and swap
        ;; `:source-table` for the sandbox subquery. Any field-id refs the sandbox doesn't expose (e.g., a column
        ;; the native GTAP drops) would compile to `SELECT __mb_source.<dropped>` and fail at the DB. Filter them out.
        wrapper-stage      (when-not skip-final-stage?
                             (filter-stage-fields-to-sandbox
                              (dissoc stage :source-table)
                              (sandbox-exposed-field-ids sandbox-query source-table)))
        replacement-stages (cond-> new-source-stages
                             wrapper-stage (conj wrapper-stage))]
    (log/trace "Applied Sandbox: replaced stage with sandboxed stages")
    replacement-stages))

(mr/def ::query-with-details
  "A query that has been through [[apply-sandboxing]]. Carries [[metabase.lib.schema/sandboxing.details]] under the
  `::details` key once at least one Sandbox has been applied; the key is absent otherwise.
  [[merge-sandboxing-metadata]] reads it back out during post-processing, and it never leaves the QP: it is an
  internal namespaced key, so [[metabase.lib.serialize/prepare-for-serialization]] drops it before a query is
  returned to the client or saved to the application database."
  [:and
   ::lib.schema/query
   ;; `:malli.core/default` because this conjunct constrains only the one key -- every other key of the query is
   ;; validated by `::lib.schema/query` above, which is where `::details` is declared and closed over
   [:map
    [::details {:optional true} ::lib.schema/sandboxing.details]
    [:malli.core/default :any]]])

(mu/defn- sandbox->details-entry :- ::lib.schema/sandboxing.details.entry
  "Build the [[metabase.lib.schema/sandboxing.details.entry]] for one applied Sandbox. The user's actual attribute
  values are included only when [[analytics.settings/analytics-pii-retention-enabled]] is set, mirroring how that
  setting gates other user-specific data in Usage Analytics."
  [{table-id   :table_id
    card-id    :card_id
    group-id   :group_id
    sandbox-id :id
    remappings :attribute_remappings} :- ::sandbox]
  (let [login-attributes (api/current-user-attributes)
        include-values?  (analytics.settings/analytics-pii-retention-enabled)]
    {:table_id   table-id
     :sandbox_id sandbox-id
     :group_id   group-id
     :card_id    card-id
     :attributes (into {}
                       (map (fn [[attr-name target]]
                              [attr-name (cond-> {:field_id (target->field-id target)}
                                           include-values? (assoc :value (get login-attributes attr-name)))]))
                       remappings)}))

(mu/defn- sandboxed-table-ids :- [:set ::lib.schema.id/table]
  "IDs of the Tables whose Sandboxes have been applied to `query`, read back from the
  `:query-permissions/sandboxed-table` markers that [[apply-sandbox-to-stage]] leaves on each replacement stage. (This
  is the same marker [[merge-sandboxing-metadata]] uses to compute `is_sandboxed`.)"
  [query :- ::lib.schema/query]
  (into #{} (match/match-many query {:query-permissions/sandboxed-table (table-id :guard pos-int?)} table-id)))

(mu/defn- attach-sandbox-details :- ::query-with-details
  "Attach audit-log details under `::details` for the Sandboxes that have been applied to `query`, merged by Table ID since
  sandboxing runs in multiple passes (e.g. again after JOINs are resolved) — markers whose Table has no entry in
  `table-id->sandbox` were applied (and recorded) in an earlier pass. [[merge-sandboxing-metadata]] copies the
  accumulated entries into the results metadata during post-processing."
  [query             :- ::query-with-details
   table-id->sandbox :- [:map-of ::lib.schema.id/table ::sandbox]]
  (let [sandboxes (keep table-id->sandbox (sandboxed-table-ids query))]
    (cond-> query
      (seq sandboxes) (update ::details merge (into {} (map (juxt :table_id sandbox->details-entry)) sandboxes)))))

(mu/defn- apply-sandboxes :- ::query-with-details
  "Replace `:source-table` entries that refer to Tables for which we have applicable Sandboxes with `:source-query`
  entries from their Sandboxes."
  [query             :- ::lib.schema/query
   table-id->sandbox :- [:map-of ::lib.schema.id/table ::sandbox]]
  ;; replace stages that have `:source-table` key and a matching entry in `table-id->sandbox`, but do not have
  ;; `::sandbox?` key
  (-> (lib.walk/walk-stages
       query
       (fn [query path stage]
         (when (and (= (:lib/type stage) :mbql.stage/mbql)
                    (:source-table stage)
                    (not (::sandbox? stage)))
           (when-let [sandbox (get table-id->sandbox (:source-table stage))]
             ;; add a `::sandbox?` key to each replacement stage that has `:source-table?` so when we do a second pass after
             ;; adding JOINs they don't get processed again
             (mapv (fn [stage]
                     (cond-> stage
                       (:source-table stage) (assoc ::sandbox? true)))
                   (apply-sandbox-to-stage query path stage sandbox))))))
      (attach-sandbox-details table-id->sandbox)))

(mu/defn- expected-cols :- [:sequential ::mbql.s/legacy-column-metadata]
  [query :- ::lib.schema/query]
  (mapv lib/lib-metadata-column->legacy-metadata-column
        (lib.metadata.result-metadata/returned-columns query)))

(defn- sandboxed-query
  "Apply Sandboxes to `query` and return the updated version of `query`."
  [original-query table-id->sandbox]
  (let [sandboxed-query (apply-sandboxes original-query table-id->sandbox)]
    (if (= sandboxed-query original-query)
      original-query
      (assoc sandboxed-query ::original-metadata (expected-cols original-query)))))

(mu/defn- apply-sandboxing* :- ::query-with-details
  [query :- ::lib.schema/query]
  (or (when (not api/*is-superuser?*)
        (when-let [table-id->sandbox (when *current-user-id*
                                       (query->table-id->sandbox query))]
          (premium-features/assert-has-feature :sandboxes (tru "Sandboxing"))
          (sandboxed-query query table-id->sandbox)))
      query))

(defenterprise apply-sandboxing
  "Pre-processing middleware. Replaces source tables a User was querying against with source queries that (presumably)
  restrict the rows returned, based on presence of sandboxes."
  ;; run this even when the `:sandboxes` feature is not enabled, so that we can assert that it *is* enabled if
  ;; sandboxing is configured. (Throwing here is better than silently ignoring the configured sandbox.)
  :feature :none
  [query]
  (apply-sandboxing* query))

;;;; Post-processing

(mu/defn- merge-metadata :- [:map
                             [:cols [:sequential ::mbql.s/legacy-column-metadata]]]
  "Merge column metadata from the non-sandboxed version of the query into the sandboxed results `metadata`. This way the
  final results metadata coming back matches what we'd get if the query was not running in a sandbox."
  [original-metadata :- [:sequential ::mbql.s/legacy-column-metadata]
   metadata          :- :metabase.query-processor.schema/metadata]
  (letfn [(merge-cols [cols]
            (let [col-name->expected-col (m/index-by :name original-metadata)]
              (for [col cols]
                (merge
                 col
                 (get col-name->expected-col (:name col))))))]
    (update metadata :cols merge-cols)))

(defenterprise merge-sandboxing-metadata
  "Post-processing middleware. Merges in column metadata from the original, unsandboxed version of the query."
  :feature :sandboxes
  [{::keys [original-metadata details] :as query} rff]
  (fn merge-sandboxing-metadata-rff* [metadata]
    (let [metadata (assoc metadata :is_sandboxed (boolean (match/match-one query
                                                            {:query-permissions/sandboxed-table &truthy} true)))
          ;; only attach the sandbox audit details for userland queries — they're consumed (and stripped back out of
          ;; the response) by the `process-userland-query` middleware when it records the QueryExecution row
          metadata (cond-> metadata
                     (and (seq details) (qp.util/userland-query? query))
                     (assoc :sandbox_details (->> (vals details) (sort-by :table_id) vec)))
          metadata (if original-metadata
                     (merge-metadata original-metadata metadata)
                     metadata)]
      (rff metadata))))
