(ns metabase.query-permissions.impl
  "Functions used to calculate the permissions needed to run a query based on old-style DATA ACCESS PERMISSIONS. The
  only thing that is subject to these sorts of checks are *ad-hoc* queries, i.e. queries that have not yet been saved
  as a Card. Saved Cards are subject to the permissions of the Collection to which they belong.

  TODO -- does this belong HERE or in the `permissions` module?"
  (:require
   [clojure.set :as set]
   [clojure.walk :as walk]
   [metabase.api.common :as api]
   ;; legacy usage -- do not use in new code
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.legacy-mbql.normalize :as mbql.normalize]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.util.match :as lib.util.match]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.sensitive-fields :as qp.sensitive-fields]
   ;; legacy usage -- don't do things like this going forward
   ^{:clj-kondo/ignore [:deprecated-namespace :discouraged-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn perms-exception
  "Returns an ExceptionInfo instance containing data relevant for a permissions error."
  ([required-perms]
   (perms-exception (tru "You do not have permissions to run this query.") required-perms))

  ([message required-perms & [additional-ex-data]]
   (ex-info message
            (merge {:type                 qp.error-type/missing-required-permissions
                    :required-permissions required-perms
                    :actual-permissions   (perms/permissions-for-user api/*current-user-id*)
                    :permissions-error?   true
                    :response/keys        #{:required-permissions}}
                   additional-ex-data))))

;;; ---------------------------------------------- Permissions Checking ----------------------------------------------

;; Is calculating permissions for queries complicated? Some would say so. Refer to this handy flow chart to see how
;; things get calculated.
;;
;;                         perms-set
;;                             |
;;                             |
;;                             |
;;      native query? <--------+---------> mbql query?
;;            ↓                                     ↓
;;    native-query-perms              legacy-mbql-required-perms
;;                                                  |
;;                         no source card  <--------+------> has source card
;;                                 ↓                              |
;;           {:perms/view-data {table-id :unrestricted}}          |
;;                                                                |
;;                                              reads only <------+------> reads more than
;;                                         the source card                 the source card
;;                                                ↓                              ↓
;;                                      source-card-read-perms          preprocess, walk every
;;                                                                          stage and join
;;

(defn- merge-source-ids
  "Merge function which takes the union of two sets of IDs, if they are both sets"
  [val1 val2]
  (cond
    ;; Merge sets of table or card IDs
    (and (set? val1) (set? val2))
    (set/union val1 val2)

    ;; Booleans should only ever be `:native? true`, but make sure we propagate truthy values
    (and (boolean? val1) (boolean? val2))
    (or val1 val2)

    ;; Safeguard; should not be hit
    :else (throw (ex-info "Don't know how to merge values!"
                          {:val1 val1 :val2 val2}))))

(mu/defn query->source-ids :- [:maybe
                               [:map
                                [:table-ids {:optional true} [:set ::lib.schema.id/table]]
                                [:table-query-ids {:optional true} [:set ::lib.schema.id/table]]
                                [:card-ids  {:optional true} [:set ::lib.schema.id/card]]
                                [:native?   {:optional true} :boolean]]]
  "Returns a map containing sources necessary for permissions checks. The map will have the full set of resources
  necessary for ad hoc query execution.

  * table-ids - tables that a user will need view-data permissions to access
  * card-ids - cards that user will need collection-access permissions to use
  * table-query-ids - tables that a user will create-queries permissions to run an ad hoc query
  * native? - a flag that will be set if the query requires native permissions.

  The process for assembling this resources matches stages in a legacy-MBQL query:

  1. Does the stage have a :qp/stage-is-from-source-card key?

     Add the source-card id to the card-ids set -- at every depth, since reading a Card is what
     lets you use it as a source, however deep in the query it sits -- and continue the match
     setting parent-source-card-id.

  2. Does the stage have a :query-permissions/sandboxed-table key?

     This means the stage came from a Sandbox query, so we add the table to the table-ids set.
     If there's no parent-source-card-id, also add it to the table-query-ids set.
     Remove any sibling native permissions before continuing the match.

  3. Does the stage have a :native query?

     If there's no parent-source-card-id, set the native flag and end the match.

  4. Does the stage have a :source-table?

     Add the table to the table-ids set. If there's no parent-source-card-id, also add it
     to the table-query-ids set, then continue the match."
  ([query]
   (query->source-ids query nil false))

  ([query                 :- :map ; this works on either legacy or MBQL 5 but also on inner queries or other nested maps (it calls itself recursively)
    parent-source-card-id :- [:maybe ::lib.schema.id/card]
    in-sandbox?           :- :any]
   (if (:lib/type query)
     ;; convert MBQL 5 to legacy
     ;;
     ;; legacy usage -- don't do things like this going forward
     #_{:clj-kondo/ignore [:discouraged-var]}
     (recur (lib/->legacy-MBQL query) parent-source-card-id in-sandbox?)
     ;; already legacy MBQL
     (apply merge-with merge-source-ids
            (lib.util.match/match query
              (m :guard (every-pred map? :qp/stage-is-from-source-card))
              (merge-with merge-source-ids
                          {:card-ids #{(:qp/stage-is-from-source-card m)}}
                          (query->source-ids (dissoc m :qp/stage-is-from-source-card) (:qp/stage-is-from-source-card m) in-sandbox?))

              (m :guard (every-pred map? :query-permissions/sandboxed-table))
              (merge-with merge-source-ids
                          {:table-ids #{(:query-permissions/sandboxed-table m)}}
                          (when-not (or parent-source-card-id in-sandbox?)
                            {:table-query-ids #{(:query-permissions/sandboxed-table m)}})
                          (query->source-ids (dissoc m :query-permissions/sandboxed-table :native) parent-source-card-id true))

              (m :guard (every-pred map? :native))
              (when-not parent-source-card-id
                {:native? true})

              (m :guard (every-pred map? #(pos-int? (:source-table %))))
              (merge-with merge-source-ids
                          {:table-ids #{(:source-table m)}}
                          (when-not (or parent-source-card-id in-sandbox?)
                            {:table-query-ids #{(:source-table m)}})
                          (query->source-ids (dissoc m :source-table) parent-source-card-id in-sandbox?)))))))

(mu/defn query->source-table-ids
  "Returns a sequence of all :source-table IDs referenced by a query. Convenience wrapper around `query->source-ids` if
  only table ID information is needed. "
  [query :- :map]
  (when (seq query)
    (:table-ids (query->source-ids query))))

(def ^:dynamic *card-instances*
  "A map from card IDs to card instances with the collection_id (possibly nil).
  Useful when bulk loading cards from different databases."
  nil)

(mu/defn- card-instance :- [:and
                            (ms/InstanceOf :model/Card)
                            [:map [:collection_id [:maybe ms/PositiveInt]]]]
  [card-id :- ::lib.schema.id/card]
  (or (get *card-instances* card-id)
      (if (qp.store/initialized?)
        (when-let [{:keys [collection-id]} (lib.metadata/card (qp.store/metadata-provider) card-id)]
          (t2/instance :model/Card {:collection_id collection-id}))
        (t2/select-one [:model/Card :collection_id :card_schema] :id card-id))
      (throw (Exception. (tru "Card {0} does not exist." card-id)))))

(mu/defn- source-card-read-perms :- [:set perms/PathSchema]
  "Calculate the permissions needed to run an ad-hoc query that uses a Card with `source-card-id` as its source
  query."
  [source-card-id :- ::lib.schema.id/card]
  (mi/perms-objects-set (card-instance source-card-id) :read))

(defn- preprocess-query [query]
  ;; ignore the current user for the purposes of calculating the permissions required to run the query. Don't want the
  ;; preprocessing to fail because current user doesn't have permissions to run it when we're not trying to run it at
  ;; all
  (let [do-as-admin (requiring-resolve 'metabase.request.core/do-as-admin)
        preprocess  (requiring-resolve 'metabase.query-processor.preprocess/preprocess)]
    (do-as-admin
     (^:once fn* []
       (preprocess query)))))

(defn- referenced-card-ids
  "Return the union of all the `:query-permissions/referenced-card-ids` sets anywhere in the query."
  [query]
  (let [all-ids (atom #{})]
    (walk/postwalk
     (fn [form]
       (when (map? form)
         (when-let [ids (not-empty (:query-permissions/referenced-card-ids form))]
           (swap! all-ids set/union ids)))
       form)
     query)
    (not-empty @all-ids)))

(defn- native-query-perms
  [query]
  (merge
   {:perms/create-queries :query-builder-and-native
    :perms/view-data      :unrestricted}
   (when-let [card-ids (referenced-card-ids query)]
     {:card-ids card-ids
      :paths    (into #{}
                      (mapcat (fn [card-id]
                                (mi/perms-objects-set (card-instance card-id) :read)))
                      card-ids)})))

;; Not `lib/any-native-stage?`: this query is legacy, and converting it to MBQL 5 can fail here.
(defn- has-native-stage?
  "True if `query`, a legacy MBQL query, has a native stage anywhere, such as in a source query or a join."
  [query]
  (boolean (lib.util.match/match-one query (m :guard (every-pred map? :native)) (:native m))))

(defn- fallback-required-perms
  "Permissions for `query` when calculating them failed: native perms if it has any SQL, else the table 0 placeholder."
  [query]
  (if (has-native-stage? query)
    {:perms/create-queries :query-builder-and-native
     :perms/view-data      :unrestricted}
    {:perms/create-queries {0 :query-builder}}))

(defn- source-card-only-card-id
  "The ID of the source Card if it supplies all the data read by this MBQL 5 query. Returns nil if the query
  references other data or cannot be inspected."
  [query]
  (try
    (mu/disable-enforcement
      (when-let [card-id (lib/source-card-id query)]
        (when (and (= #{card-id} (lib/all-source-card-ids query))
                   (empty? (lib/all-source-table-ids query))
                   (not (lib/any-native-stage? query))
                   (empty? (lib/all-implicitly-joined-field-ids query))
                   (empty? (lib/all-segment-ids query)))
          card-id)))
    (catch Throwable _
      nil)))

(defn- legacy-mbql-required-perms
  ([query options]
   (legacy-mbql-required-perms nil query options))

  ([metadata-provider
    query
    {:keys [throw-exceptions? already-preprocessed?]}]
   (try
     (let [metadata-provider (or metadata-provider
                                 (when (qp.store/initialized?)
                                   (qp.store/metadata-provider)))
           query (mbql.normalize/normalize query)]
       ;; Collection read permission suffices only when the source Card supplies all the data.
       (if-let [source-card-id (some-> query
                                       not-empty
                                       (->> (lib-be/normalize-query metadata-provider))
                                       source-card-only-card-id)]
         {:paths (source-card-read-perms source-card-id)}
         ;; Check everything the query adds alongside its source Card, including joins.
         (let [query                                                (cond-> query
                                                                      (not already-preprocessed?) preprocess-query)
               {:keys [table-ids table-query-ids card-ids native?]} (query->source-ids query)]
           (merge
            (when-let [card-ids (not-empty (into (set card-ids) (referenced-card-ids query)))]
              {:card-ids card-ids})
            (when (seq table-ids)
              {:perms/view-data (zipmap table-ids (repeat :unrestricted))})
            (when (seq table-query-ids)
              {:perms/create-queries (zipmap table-query-ids (repeat :query-builder))})
            (when native?
              (native-query-perms query))))))
     ;; Keep the native permission requirement even when preprocessing fails.
     (catch Throwable e
       (let [query (or (u/ignore-exceptions (mbql.normalize/normalize query))
                       query)
             e     (ex-info (format "Error calculating permissions for query: %s" (ex-message e))
                            {:query query}
                            e)]
         (if throw-exceptions? (throw e) (log/error e))
         (fallback-required-perms query))))))

(defn- mbql5-required-perms
  "For MBQL 5 queries: for now, just convert it to legacy then hand off to the
  legacy implementation(s) of [[required-perms]]."
  [query perms-opts]
  (let [mp (when (lib/metadata-provider? (:lib/metadata query))
             (:lib/metadata query))]
    (-> query
        lib/normalize
        ;; allowing for now until we convert this namespace to be MBQL-5-only
        #_{:clj-kondo/ignore [:discouraged-var]}
        lib/->legacy-MBQL
        (as-> $query (legacy-mbql-required-perms mp $query perms-opts)))))

(defn required-perms-for-query
  "Returns a map representing the permissions required to run `query`. The map has the optional keys
  :paths (containing legacy permission paths), :card-ids, :perms/view-data, and :perms/create-queries."
  [query & {:as perms-opts}]
  (if (empty? query)
    {}
    (let [query-type (lib/normalized-query-type query)]
      (case query-type
        :native     (native-query-perms query)
        :query      (legacy-mbql-required-perms query perms-opts)
        :mbql/query (mbql5-required-perms query perms-opts)
        (throw (ex-info (tru "Invalid query type: {0}" query-type)
                        {:query query}))))))

(defn- has-perm-for-db?
  "Checks that the current user has at least `required-perm` for the entire DB specified by `db-id`."
  [perm-type required-perm db-id]
  (perms/at-least-as-permissive? perm-type
                                 (perms/full-db-permission-for-user api/*current-user-id* perm-type db-id)
                                 required-perm))

(defn- has-perm-for-table?
  "Checks that the current user has the permissions for tables specified in `table-id->perm`. Returns true if access
  is allowed, otherwise false."
  [perm-type table-id->required-perm db-id]
  (let [table-id->has-perm?
        (into {} (for [[table-id required-perm] table-id->required-perm]
                   [table-id (boolean
                              (perms/user-has-permission-for-table?
                               api/*current-user-id*
                               perm-type
                               required-perm
                               db-id
                               table-id))]))]
    (every? true? (vals table-id->has-perm?))))

(defn- card
  [database-id card-id]
  (or (some-> (lib.metadata.protocols/card (qp.store/metadata-provider) card-id)
              (update-keys u/->snake_case_en)
              (vary-meta assoc :type :model/Card))
      ;; In the case of SQL actions, the query being executed might not act on the same database as that
      ;; used by the model upon which the action is defined. In this case, the underlying model whose
      ;; permissions we need to check will not be exposed by the metadata provider, so we need a fallback.
      ;; -- Noah
      (t2/select-one :model/Card :id card-id :database_id [:!= database-id])
      (throw (ex-info (tru "Card {0} does not exist." card-id)
                      {:type    qp.error-type/invalid-query
                       :card-id card-id}))))

(defn check-result-metadata-data-perms
  "Check current user has view-data perms on all columns of `result-metadata`."
  [database-id result-metadata]
  (let [field-ids (keep :id result-metadata)
        table-ids (into (set (keep (some-fn :table-id :table_id) result-metadata))
                        (when (seq field-ids)
                          (t2/select-fn-set :table_id :model/Field :id [:in field-ids])))]
    (run! #(when-not (perms/user-has-permission-for-table?
                      api/*current-user-id*
                      :perms/view-data
                      :unrestricted
                      database-id
                      %)
             (throw (perms-exception (tru "You do not have permission to view data of table {0} in result_metadata." (str %))
                                     {database-id {:perms/view-data {% :unrestricted}}})))
          table-ids)))

(defn check-card-result-metadata-data-perms
  "Using `card-id` check current user has view data perms on all of card's result_metadata elements."
  [database-id card-id]
  (let [result-metadata (:result_metadata (card database-id card-id))]
    (check-result-metadata-data-perms database-id result-metadata)))

(mu/defn has-perm-for-query? :- :boolean
  "Returns true when the query is accessible for the given perm-type and required-perms for individual tables, or the
  entire DB, false otherwise. Only throws if the permission format is incorrect."
  [{db-id :database :as _query} perm-type required-perms]
  (boolean
   (if-let [db-or-table-perms (perm-type required-perms)]
     ;; In practice, `view-data` will be defined at the table-level, and `create-queries` will either be table-level
     ;; or :query-builder-and-native for the entire DB. But we should enforce whatever `required-perms` are provided,
     ;; in case that ever changes.
     (cond
       (keyword? db-or-table-perms)
       (has-perm-for-db? perm-type db-or-table-perms db-id)

       (map? db-or-table-perms)
       (has-perm-for-table? perm-type db-or-table-perms db-id)

       :else
       (throw (ex-info (tru "Invalid permissions format") required-perms)))
     true)))

(mu/defn check-card-read-perms
  "Check that the current user has permissions to read Card with `card-id`, or throw an Exception. "
  [database-id :- ::lib.schema.id/database
   card-id     :- ::lib.schema.id/card]
  (qp.store/with-metadata-provider database-id
    (let [card (card database-id card-id)]
      (log/tracef "Required perms to run Card: %s" (pr-str (mi/perms-objects-set card :read)))
      (when-not (mi/can-read? card)
        (throw (perms-exception (tru "You do not have permissions to view Card {0}." (pr-str card-id))
                                (mi/perms-objects-set card :read)
                                {:card-id card-id}))))))

(defn check-data-perms
  "Checks whether the current user has sufficient view data and query permissions to run `query`. Returns `true` if the
  user has perms for the query, and throws an exception otherwise (exceptions can be disabled by setting
  `throw-exceptions?` to `false`).

  If the [:gtap :query-permissions/perms] path is present in the query, these perms are implicitly granted to the current user."
  [query required-perms & {:keys [throw-exceptions?]
                           :or   {throw-exceptions? true}}]
  (try
    ;; Check any required v1 paths
    (when-let [paths (:paths required-perms)]
      (or (perms/set-has-full-permissions-for-set? @api/*current-user-permissions-set* paths)
          (throw (perms-exception paths))))

    ;; Check view-data and create-queries permissions, for individual tables or the entire DB:
    (when (or (not (has-perm-for-query? query :perms/view-data required-perms))
              (not (has-perm-for-query? query :perms/create-queries required-perms)))
      (throw (perms-exception required-perms)))

    true
    (catch clojure.lang.ExceptionInfo e
      (if throw-exceptions?
        (throw e)
        false))))

(mu/defn can-run-query?
  "Return `true` if the current user has sufficient permissions to run `query`, and `false` otherwise.

  Pass `already-preprocessed?` when `query` has already been expanded -- see [[check-run-permissions-for-query]]."
  ([query]
   (can-run-query? query false))

  ([{database-id :database :as query} :- :map
    already-preprocessed?             :- :boolean]
   (try
     (let [required-perms (required-perms-for-query query :already-preprocessed? already-preprocessed?)]
       (check-data-perms query required-perms)
       ;; Check card read permissions for any cards referenced in subqueries!
       (doseq [card-id (:card-ids required-perms)]
         (check-card-read-perms database-id card-id))
       true)
     (catch clojure.lang.ExceptionInfo _e
       false))))

(mu/defn can-query-table?
  "Does the current user have permissions to run an ad-hoc query against the Table with `table-id`?"
  [database-id :- ::lib.schema.id/database
   table-id    :- ::lib.schema.id/table]
  (can-run-query? {:database database-id
                   :type     :query
                   :query    {:source-table table-id}}))

(mu/defn check-parameter-field-permissions
  "Throw a 403 unless the current user could run an ad-hoc query against the Tables the Fields with `field-ids` belong
  to.

  A parameter's `:target` names Fields, and asking for that parameter's values runs a query against them, so naming
  one needs the same data permissions querying its Table would. Batched, since a Dashboard or Card can carry a lot of
  parameters."
  [field-ids :- [:maybe [:sequential ::lib.schema.id/field]]]
  (when (seq field-ids)
    (let [table-ids             (t2/select-fn-set :table_id :model/Field :id [:in (set field-ids)])
          table-id->database-id (when (seq table-ids)
                                  (t2/select-pk->fn :db_id :model/Table :id [:in table-ids]))]
      ;; 58 has database-granular perms caching only, so prime the databases these tables belong to. (Upstream 63
      ;; primes a table-granular cache via prime-table-perms-cache, which does not exist on this branch.)
      (perms/prime-db-cache (set (vals table-id->database-id)))
      (doseq [table-id table-ids
              :let     [database-id (table-id->database-id table-id)]]
        (when-not (can-query-table? database-id table-id)
          (throw (ex-info (tru "You must have data permissions to add a parameter referencing this Field.")
                          {:status-code 403})))))))

(mu/defn check-run-permissions-for-query
  "Make sure the Current User has the appropriate permissions to run `query`. We don't want Users saving Cards with
  queries they wouldn't be allowed to run!

  Checks the query the query processor would actually run, after expanding source cards.

  Also rejects queries that reference `:sensitive` columns, unless `allow-sensitive-fields?` is set because `query`
  is saved content being restored rather than a new query."
  ([query :- :map]
   (check-run-permissions-for-query query nil))
  ([query                             :- :map
    {:keys [allow-sensitive-fields?]} :- [:maybe [:map {:closed true}
                                                  [:allow-sensitive-fields? {:optional true} :boolean]]]]
   {:pre [(map? query)]}
   (when-not allow-sensitive-fields?
     (qp.sensitive-fields/check-query-can-be-saved! query))
   (let [query    (dissoc query :query-permissions/perms)
         expanded (try
                    (preprocess-query query)
                    (catch Throwable _
                      nil))
         query    (or expanded query)
         expanded? (some? expanded)]
     (when-not (can-run-query? query expanded?)
       (let [required-perms (try
                              (required-perms-for-query query :already-preprocessed? expanded? :throw-exceptions? true)
                              (catch Throwable e
                                e))]
         (throw (ex-info (tru "You cannot save this Question because you do not have permissions to run its query.")
                         {:status-code    403
                          :query          query
                          :required-perms (if (instance? Throwable required-perms)
                                            :error
                                            required-perms)
                          :actual-perms   @api/*current-user-permissions-set*}
                         (when (instance? Throwable required-perms)
                           required-perms))))))))
