(ns metabase.query-permissions.impl
  "Functions used to calculate the permissions needed to run a query based on old-style DATA ACCESS PERMISSIONS. The
  only thing that is subject to these sorts of checks are *ad-hoc* queries, i.e. queries that have not yet been saved
  as a Card. Saved Cards are subject to the permissions of the Collection to which they belong.

  TODO -- does this belong HERE or in the `permissions` module?"
  (:require
   [clojure.set :as set]
   [metabase.api.common :as api]
   [metabase.audit-app.core :as audit]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.query-permissions.db :as query-permissions.db]
   [metabase.query-permissions.schema :as query-permissions.schema]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.sensitive-fields :as qp.sensitive-fields]
   ;; legacy usage -- don't do things like this going forward
   ^{:clj-kondo/ignore [:deprecated-namespace :discouraged-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.request.core :as request]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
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
                    :permissions-error?   true
                    :response/keys        #{:required-permissions}}
                   additional-ex-data))))

;;; ---------------------------------------------- Permissions Checking ----------------------------------------------

;; Is calculating permissions for queries complicated? Some would say so. Refer to this handy flow chart to see how
;; things get calculated.
;;
;;                                               perms-set
;;                                                  |
;;                                 (converted to MBQL 5 if needed)
;;                                                  |
;;                                         mbql-required-perms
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

(mr/def ::query
  "A query at any stage of QP processing, carrying the internal keys that QP middleware, drivers, and sandboxing own."
  [:map {:closed false, :description "a query at any stage of QP processing"}])

(defn- ->mbql5
  "`query` as an MBQL 5 query. A legacy MBQL query, or an MBQL 5 query as it reads back from JSON, is normalized with
  the metadata provider of the QP store when one is bound. Normalization is strict, so a query that cannot be
  normalized throws instead of coming back as the empty query, which requires no permissions."
  [query]
  (if (= (:lib/type query) :mbql/query)
    query
    (try
      (lib-be/normalize-query (when (qp.store/initialized?)
                                (qp.store/metadata-provider))
                              query
                              {:strict? true})
      (catch Throwable e
        (throw (ex-info (tru "Cannot calculate permissions for a query that cannot be normalized: {0}" (ex-message e))
                        {:type qp.error-type/invalid-query, :query query}
                        e))))))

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

(defn- stages-source-ids
  "Recursive walk backing [[query->source-ids]], over the `stages` of an MBQL 5 query or join, last stage first. The
  stages before a stage, and the stages of its joins, feed into it, so they are read with its
  `parent-source-card-id` and `in-sandbox?`."
  [stages parent-source-card-id in-sandbox?]
  (when-let [{card-id            :qp/stage-is-from-source-card
              sandboxed-table-id :query-permissions/sandboxed-table
              source-table-id    :source-table
              :as                stage} (last stages)]
    (let [upstream-source-card-id (or parent-source-card-id card-id)
          upstream-in-sandbox?    (or in-sandbox? (some? sandboxed-table-id))
          ad-hoc?                 (not (or upstream-source-card-id in-sandbox?))]
      (apply merge-with merge-source-ids
             (when card-id
               {:card-ids #{card-id}})
             (when sandboxed-table-id
               (cond-> {:table-ids #{sandboxed-table-id}}
                 ad-hoc? (assoc :table-query-ids #{sandboxed-table-id})))
             ;; the native query of a Card or of a Sandbox is not one the user wrote
             (when (and (= (:lib/type stage) :mbql.stage/native)
                        (not upstream-source-card-id)
                        (not sandboxed-table-id))
               {:native? true})
             ;; the Table a Sandbox reads only needs view-data perms; the sandboxed Table stands in for it
             (when source-table-id
               (cond-> {:table-ids #{source-table-id}}
                 (and ad-hoc? (not sandboxed-table-id)) (assoc :table-query-ids #{source-table-id})))
             (stages-source-ids (butlast stages) upstream-source-card-id upstream-in-sandbox?)
             (for [join (:joins stage)]
               (stages-source-ids (:stages join) upstream-source-card-id upstream-in-sandbox?))))))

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

  The process for assembling this resources matches each stage of the query, converted to MBQL 5 if needed, and of its
  joins. The stages before a stage, and the stages of its joins, get its parent-source-card-id and sandbox:

  1. Does the stage have a :qp/stage-is-from-source-card key?

     If there's no parent-source-card-id, add the source-card id to the card-ids set and
     continue the match setting parent-source-card-id.

  2. Does the stage have a :query-permissions/sandboxed-table key?

     This means the stage came from a Sandbox query, so we add the table to the table-ids set.
     If there's no parent-source-card-id, also add it to the table-query-ids set.
     The stage itself does not need native permissions.

  3. Is it a native stage?

     If there's no parent-source-card-id, or it is the only stage of the query, set the native flag.

  4. Does the stage have a :source-table?

     Add the table to the table-ids set. If there's no parent-source-card-id, also add it
     to the table-query-ids set."
  [query :- ::query]
  (let [query (->mbql5 query)]
    (cond-> (stages-source-ids (:stages query) nil false)
      (lib/native-only-query? query) (assoc :native? true))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *card-instances*
  "A map from card IDs to card instances with the collection_id (possibly nil).
  Useful when bulk loading cards from different databases."
  nil)

(mu/defn- card-instances :- [:map-of ::lib.schema.id/card [:and
                                                           (ms/InstanceOf :model/Card)
                                                           [:map [:collection_id [:maybe ms/PositiveInt]]]]]
  "The Card with its `:collection_id` of each of `card-ids` that exists, by id: from [[*card-instances*]], else the QP
  store when one is bound, else the app DB, read for all of them at once."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (let [bound   (into {} (keep #(some->> (get *card-instances* %) (vector %))) card-ids)
        missing (into [] (comp (remove bound) (distinct)) card-ids)]
    (merge bound
           (cond
             (empty? missing)        {}
             (qp.store/initialized?) (into {}
                                           (keep (fn [card-id]
                                                   (when-let [{:keys [collection-id]} (lib.metadata/card (qp.store/metadata-provider) card-id)]
                                                     [card-id (t2/instance :model/Card {:collection_id collection-id})])))
                                           missing)
             :else                   (query-permissions.db/cards-with-collection-ids missing)))))

(defn- found-card
  "The Card with `card-id` in `id->card`, or throws."
  [id->card card-id]
  (or (get id->card card-id)
      (throw (Exception. (tru "Card {0} does not exist." card-id)))))

(defn- card-instance
  "The Card with `card-id` with its `:collection_id`, or throws when there is none."
  [card-id]
  (found-card (card-instances [card-id]) card-id))

(defn- preprocess-query [query]
  ;; ignore the current user for the purposes of calculating the permissions required to run the query. Don't want the
  ;; preprocessing to fail because current user doesn't have permissions to run it when we're not trying to run it at
  ;; all
  (if api/*is-superuser?*
    (qp.preprocess/preprocess query)
    (request/as-admin
      (qp.preprocess/preprocess query))))

(defn- preprocess-without-per-user-lens
  "[[preprocess-query]], minus the preprocess middlewares that resolve the current user's data-access
  lens. `do-as-admin` keeps the user's id (and thus their attributes), so database routing and
  impersonation would still resolve the user's destination db / role — and throw when that
  configuration exists without its premium feature. Those per-user dimensions are the lens callers
  are *comparing*, not part of the query's resolved source ids, so skip them.

  [[qp.i/*skip-middleware-because-app-db-access*]] is a much bigger name than its blast radius:
  despite \"middleware\" plural, the routing and impersonation preprocess middlewares are the only
  things that consult it (it exists for preprocess-only contexts like the offline semantic checker,
  and is slated for replacement — see its docstring)."
  [query]
  (binding [qp.i/*skip-middleware-because-app-db-access* true]
    (preprocess-query query)))

(defn- referenced-card-ids
  "Return the union of all the `:query-permissions/referenced-card-ids` sets anywhere in the query."
  [query]
  (not-empty (into #{} cat (match/match-all query
                             {:query-permissions/referenced-card-ids ids} ids))))

(def ResolvedSourceIds
  "Everything [[required-perms-for-query]] and the data-access lens read from a preprocessed query."
  [:ref ::query-permissions.schema/resolved-source-ids])

(defn- preprocessed->resolved-source-ids
  [preprocessed-query]
  (let [referenced (referenced-card-ids preprocessed-query)]
    (cond-> (or (query->source-ids preprocessed-query) {})
      referenced (assoc :referenced-card-ids referenced))))

(defn- query-digest
  "Digest of `query` as it reads back from JSON."
  ^String [query]
  (perms/digest (json/decode (json/encode query))))

(mu/defn stamped-resolved-source-ids :- [:maybe ResolvedSourceIds]
  "`resolved-source-ids` tagged with a digest of `query`, the query they came from."
  [query               :- ::query
   resolved-source-ids :- [:maybe ResolvedSourceIds]]
  (some-> resolved-source-ids (assoc :query-digest (query-digest query))))

(mu/defn verified-resolved-source-ids :- [:maybe ResolvedSourceIds]
  "`stored` without its digest, or nil unless it was stamped from `query`."
  [query  :- [:maybe ::query]
   stored :- [:maybe ResolvedSourceIds]]
  (when-let [stored-digest (:query-digest stored)]
    (when (= stored-digest (query-digest query))
      (dissoc stored :query-digest))))

(mu/defn query->resolved-source-ids :- [:maybe ResolvedSourceIds]
  "The [[ResolvedSourceIds]] of `query`, preprocessed as admin with per-user lens resolution skipped, so it is the same
  for every user. Throws on an unpreprocessable query. `stored` resolved source ids, when given, are returned instead
  when stamped from `query`."
  ([query :- ::query]
   (when (seq query)
     (preprocessed->resolved-source-ids (preprocess-without-per-user-lens query))))
  ([query  :- ::query
    stored :- [:maybe ResolvedSourceIds]]
   (or (verified-resolved-source-ids query stored)
       (query->resolved-source-ids query))))

(defn- merge-resolved-source-ids*
  [a {:keys [table-ids table-query-ids card-ids native? referenced-card-ids]}]
  (cond-> a
    table-ids           (update :table-ids           (fnil set/union #{}) table-ids)
    table-query-ids     (update :table-query-ids     (fnil set/union #{}) table-query-ids)
    card-ids            (update :card-ids            (fnil set/union #{}) card-ids)
    (some? native?)     (update :native?             (fnil #(or %1 %2) false) native?)
    referenced-card-ids (update :referenced-card-ids (fnil set/union #{}) referenced-card-ids)))

(mu/defn merge-resolved-source-ids :- [:maybe ResolvedSourceIds]
  "The [[ResolvedSourceIds]] of a query reading everything `id-maps` read. nil when none is given."
  [id-maps :- [:sequential [:maybe ResolvedSourceIds]]]
  (when-let [id-maps (seq (remove nil? id-maps))]
    (reduce merge-resolved-source-ids* {} id-maps)))

(def resolved-source-ids-transform
  "Toucan transform for a persisted [[query->resolved-source-ids]]. An unreadable blob reads as `nil`, like a row that
  was never stamped, so the query is resolved live."
  (let [{:keys [in out]} (mi/transform-json-with-schema "resolved_source_ids" ResolvedSourceIds {:log-level :error})]
    {:in  in
     :out (fn [s]
            (let [resolved-source-ids (out s)]
              (if (or (nil? resolved-source-ids) (mr/validate ResolvedSourceIds resolved-source-ids))
                resolved-source-ids
                (do (log/errorf "Unreadable resolved_source_ids %s; resolving live" (pr-str s))
                    nil))))}))

(defn- native-perms
  [card-ids]
  (merge
   {:perms/create-queries :query-builder-and-native
    :perms/view-data      :unrestricted}
   (when (seq card-ids)
     {:card-ids        card-ids
      :source-card-ids card-ids})))

(defn- resolved-source-ids->required-perms
  [{:keys [table-ids table-query-ids card-ids native? referenced-card-ids]}]
  (merge
   (when-let [card-ids (not-empty (into (set card-ids) referenced-card-ids))]
     {:card-ids card-ids})
   (when (seq table-ids)
     {:perms/view-data (zipmap table-ids (repeat :unrestricted))})
   (when (seq table-query-ids)
     {:perms/create-queries (zipmap table-query-ids (repeat :query-builder))})
   (when native?
     (native-perms referenced-card-ids))))

(defn- fallback-required-perms
  "The permissions to require of `query` when the ones it needs could not be calculated. A query with a native stage,
  such as a native query with a template tag that has no value yet, which cannot be preprocessed, needs native
  permissions. Any other query needs permissions for table 0, which will never exist, so no one gets to see it."
  [query]
  (if (mu/disable-enforcement (lib/any-native-stage? query))
    (native-perms nil)
    {:perms/create-queries {0 :query-builder}}))

(defn- source-card-only-card-id
  "The id of the source Card of `query`, an MBQL 5 query, when that Card is all `query` reads: it names no other Card
  or Metric, no Table, Segment or Measure, has no implicit join and no native stage. Such a query needs only read
  access to the Card's Collection. Anything else added next to a source Card, such as SQL or a join to a Table, needs
  the permissions it needs in any query, which only preprocessing and walking the whole query work out. nil otherwise,
  or when `query` cannot be read."
  [query]
  (try
    (mu/disable-enforcement
      (when-let [card-id (lib/primary-source-card-id query)]
        (when (and (= #{card-id} (lib/all-source-card-ids query))
                   (empty? (lib/all-source-table-ids query))
                   (not (lib/any-native-stage? query))
                   (empty? (lib/all-implicitly-joined-field-ids query))
                   (empty? (lib/all-segment-ids query))
                   (empty? (lib/all-measure-ids query)))
          card-id)))
    (catch Throwable _
      nil)))

(defn- mbql-required-perms
  [query {:keys [throw-exceptions? already-preprocessed? resolved-source-ids id->card]}]
  (let [query (->mbql5 query)]
    (try
      ;; if a Card is all the query reads, our perms are that Card's (i.e. that Card's Collection's) read perms. This
      ;; must not be taken for a query that reads anything else, or SQL or Tables added next to the Card would need
      ;; nothing more than read access to the Card.
      (if-let [source-card-id (source-card-only-card-id query)]
        (do
          (if id->card
            (found-card id->card source-card-id)
            (card-instance source-card-id))
          {:source-card-ids #{source-card-id}})
        ;; otherwise calculate perms from everything the preprocessed query reads; the stages a source Card puts in
        ;; place need only view-data, as [[query->source-ids]] works out
        (resolved-source-ids->required-perms
         (or resolved-source-ids
             (preprocessed->resolved-source-ids (cond-> query
                                                  (not already-preprocessed?) preprocess-query)))))
      ;; if for some reason we can't expand the Card (i.e. it's an invalid legacy card) just return a set of
      ;; permissions that means no one will ever get to see it
      (catch Throwable e
        (let [e (ex-info (format "Error calculating permissions for query: %s" (ex-message e))
                         {:query query}
                         e)]
          (if throw-exceptions? (throw e) (log/error (ex-message e))))
        (fallback-required-perms query)))))

(defn required-perms-for-query
  "Returns a map representing the permissions required to run `query`. The map has the optional keys
  :source-card-ids (the Cards whose Collections the user must read), :card-ids, :perms/view-data, and
  :perms/create-queries.

  `:resolved-source-ids` stands in for preprocessing."
  [query & {:as perms-opts}]
  (if (empty? query)
    {}
    (mbql-required-perms query perms-opts)))

(defn- has-perm-for-db?
  "Checks that the current user has at least `required-perm` for the entire DB specified by `db-id`."
  [perm-type required-perm db-id]
  (perms/at-least-as-permissive? perm-type
                                 (get (perms/every-table-in-database-permissions-for-user (perms/user-info api/*current-user-id*) perm-type [db-id]) db-id)
                                 required-perm))

(defn- has-perm-for-table?
  "Checks that the current user has the permissions for tables specified in `table-id->perm`. Returns true if access
  is allowed, otherwise false."
  [perm-type table-id->required-perm db-id]
  (let [permissions (perms/table-permissions-for-user (perms/user-info api/*current-user-id*)
                                                      perm-type
                                                      (zipmap (keys table-id->required-perm) (repeat db-id)))]
    (every? (fn [[table-id required-perm]]
              (perms/at-least-as-permissive? perm-type (get permissions table-id) required-perm))
            table-id->required-perm)))

(def ^:private query-perm-types
  "The data permission types a query needs, which [[check-data-perms]] checks."
  [:perms/view-data :perms/create-queries])

(defn- database-permission-answers
  "`{db-id value}`: the current user's `perm-type` value on every Table of the Database of each of `checks`,
  `{:query :required-perms}` maps, that needs it for the whole Database, read for all of them at once."
  [perm-type checks]
  (let [db-ids (into []
                     (comp (filter #(keyword? (get-in % [:required-perms perm-type])))
                           (map (comp :database :query))
                           (filter pos-int?)
                           (distinct))
                     checks)]
    (if (seq db-ids)
      (perms/every-table-in-database-permissions-for-user (perms/user-info api/*current-user-id*) perm-type db-ids)
      {})))

(defn- table-id->db-id-maps
  "`table-db-pairs`, `[table-id db-id]` pairs, as the fewest `{table-id db-id}` maps that hold them all: one, unless a
  Table is asked about with more than one Database."
  [table-db-pairs]
  (reduce (fn [maps [table-id db-id]]
            (let [i (or (first (keep-indexed (fn [i m] (when (= db-id (get m table-id db-id)) i)) maps))
                        (count maps))]
              (assoc-in (cond-> maps (= i (count maps)) (conj {})) [i table-id] db-id)))
          []
          (distinct table-db-pairs)))

(defn- table-permission-answers
  "`{[db-id table-id] value}`: the current user's `perm-type` value on each Table that one of `checks`,
  `{:query :required-perms}` maps, needs it on, in the Database of that query, read for all of them at once."
  [perm-type checks]
  (let [user-info (perms/user-info api/*current-user-id*)
        pairs     (for [{{db-id :database} :query :keys [required-perms]} checks
                        :let  [table-id->perm (get required-perms perm-type)]
                        :when (and (map? table-id->perm) (pos-int? db-id))
                        table-id (keys table-id->perm)]
                    [table-id db-id])]
    (into {}
          (mapcat (fn [table-id->db-id]
                    (map (fn [[table-id value]] [[(table-id->db-id table-id) table-id] value])
                         (perms/table-permissions-for-user user-info perm-type table-id->db-id))))
          (table-id->db-id-maps pairs))))

(declare card-read-answers)

(defn- permission-answers
  "Delays of the current user's answers to the permission questions that [[check-data-perms]] and
  [[check-cards-read-perms]] ask about each of `checks`, `{:query :required-perms}` maps: each kind of answer is read
  for all of them at once, when it is first needed, except whether a Database is sandboxed for the user, which is asked
  once per Database."
  [checks]
  (let [id->card (delay (card-instances (into [] (comp (mapcat (comp :source-card-ids :required-perms)) (distinct)) checks)))]
    {:id->card               id->card
     :collection-permissions (delay (perms/collection-permissions-for-user (api/current-user-info)
                                                                           (into [] (comp (map :collection_id) (distinct)) (vals @id->card))
                                                                           {:root-namespace nil}))
     :database-permissions   (into {} (map (fn [perm-type] [perm-type (delay (database-permission-answers perm-type checks))]))
                                   query-perm-types)
     :table-permissions      (into {} (map (fn [perm-type] [perm-type (delay (table-permission-answers perm-type checks))]))
                                   query-perm-types)
     :sandboxed-database?    (into {} (map (fn [db-id] [db-id (delay (perms/sandboxed-user-for-db? db-id))]))
                                   (into #{} (map (comp :database :query)) checks))
     :cards                  (delay (card-read-answers (for [{{db-id :database} :query :keys [required-perms]} checks
                                                             :when (seq (:card-ids required-perms))]
                                                         [db-id (:card-ids required-perms)])))}))

(defn- single-check-answers
  "[[permission-answers]] for `query`, which needs `required-perms`."
  [query required-perms]
  (permission-answers [{:query query :required-perms required-perms}]))

(defn- can-read-card-collections?
  "Whether the current user reads the Collection of each of the Cards with `card-ids`, which running a query over the
  Cards needs, from `answers`."
  [answers card-ids]
  (let [collection-ids (mapv #(:collection_id (found-card @(:id->card answers) %)) card-ids)
        permissions    @(:collection-permissions answers)]
    (every? #(perms/collection-permission-at-least? (get permissions %) :read) collection-ids)))

(defn- has-perm-for-query-with?
  "[[has-perm-for-query?]] from `answers`, asking alone only what they do not hold."
  [answers {db-id :database} perm-type required-perms]
  (boolean
   (if-let [db-or-table-perms (perm-type required-perms)]
     (cond
       (keyword? db-or-table-perms)
       (let [values @(get-in answers [:database-permissions perm-type])]
         (if (contains? values db-id)
           (perms/at-least-as-permissive? perm-type (get values db-id) db-or-table-perms)
           (has-perm-for-db? perm-type db-or-table-perms db-id)))

       (map? db-or-table-perms)
       (let [values @(get-in answers [:table-permissions perm-type])]
         (if (every? #(contains? values [db-id %]) (keys db-or-table-perms))
           (every? (fn [[table-id required-perm]]
                     (perms/at-least-as-permissive? perm-type (get values [db-id table-id]) required-perm))
                   db-or-table-perms)
           (has-perm-for-table? perm-type db-or-table-perms db-id)))

       :else
       (throw (ex-info (tru "Invalid permissions format") required-perms)))
     true)))

(defn- sandboxed-database?
  "Whether the current user has an enforced sandbox on the Database with `db-id`, from `answers`."
  [answers db-id]
  (if-let [answer (get-in answers [:sandboxed-database? db-id])]
    @answer
    (perms/sandboxed-user-for-db? db-id)))

(defn- card
  [database-id card-id]
  (or (some-> (lib.metadata.protocols/card (qp.store/metadata-provider) card-id)
              (update-keys u/->snake_case_en)
              (->> (t2/instance :model/Card)))
      ;; In the case of SQL actions, the query being executed might not act on the same database as that
      ;; used by the model upon which the action is defined. In this case, the underlying model whose
      ;; permissions we need to check will not be exposed by the metadata provider, so we need a fallback.
      ;; -- Noah
      (query-permissions.db/card-not-in-database card-id database-id)
      (throw (ex-info (tru "Card {0} does not exist." card-id)
                      {:type    qp.error-type/invalid-query
                       :card-id card-id}))))

(defn- check-result-metadatas-data-perms
  "Throws for the first of `result-metadatas`, in order, either what it is when it is a throwable or the refusal of a
  column of a Table of the Database with `database-id` the current user may not view, with the Tables of the Fields
  of all of them and the permissions on those Tables read together."
  [database-id result-metadatas]
  (let [found        (remove #(instance? Throwable %) result-metadatas)
        field-ids    (into #{} (comp cat (keep :id)) found)
        field->table (if (seq field-ids) (query-permissions.db/field-id->table-id field-ids) {})
        tables       (fn [result-metadata]
                       (into (set (keep (some-fn :table-id :table_id) result-metadata))
                             (keep field->table)
                             (keep :id result-metadata)))
        table-ids    (into #{} (mapcat tables) found)
        permissions  (if (seq table-ids)
                       (perms/table-permissions-for-user (perms/user-info api/*current-user-id*)
                                                         :perms/view-data
                                                         (zipmap table-ids (repeat database-id)))
                       {})]
    (doseq [result-metadata result-metadatas]
      (when (instance? Throwable result-metadata)
        (throw result-metadata))
      (run! #(when-not (= :unrestricted (get permissions %))
               (throw (perms-exception (tru "You do not have permission to view data of table {0} in result_metadata." (str %))
                                       {database-id {:perms/view-data {% :unrestricted}}})))
            (tables result-metadata)))))

(defn check-result-metadata-data-perms
  "Check current user has view-data perms on all columns of `result-metadata`."
  [database-id result-metadata]
  (check-result-metadatas-data-perms database-id [result-metadata]))

(defn- card-columns
  "The columns of a Card which a query on the Database with `database-id` runs, nil when it has no result metadata."
  [database-id {card-id :id, card-database-id :database_id, result-metadata :result_metadata}]
  (when (seq result-metadata)
    (lib/saved-question-metadata (if (= card-database-id database-id)
                                   (qp.store/metadata-provider)
                                   (lib-be/application-database-metadata-provider card-database-id))
                                 card-id)))

(defn check-card-result-metadata-data-perms
  "Using `card-id` check current user has view data perms on all of card's result_metadata elements."
  [database-id card-id]
  (check-result-metadata-data-perms database-id (card-columns database-id (card database-id card-id))))

(defn check-cards-result-metadata-data-perms
  "Throws what [[check-card-result-metadata-data-perms]] throws for the first of `card-ids`, in order, that it refuses,
  with the Tables of their Fields and the permissions on them read for all of them together."
  [database-id card-ids]
  (when (seq card-ids)
    (let [cards (mapv #(try
                         (card database-id %)
                         (catch Throwable e
                           e))
                      card-ids)]
      (lib.metadata/bulk-metadata (qp.store/metadata-provider) :metadata/column
                                  (into #{} (comp (mapcat :result_metadata) (keep :id)) cards))
      (check-result-metadatas-data-perms database-id
                                         (mapv #(if (instance? Throwable %)
                                                  %
                                                  (card-columns database-id %))
                                               cards)))))

(mr/def ::perm-value
  "A required (or granted) permission level: either a single level, or a level per Table (Table 0 is a sentinel used
  by [[fallback-required-perms]] for \"no such Table\" when perms calculation itself fails)."
  [:or :keyword [:map-of [:or ::lib.schema.id/table [:= 0]] :keyword]])

(mr/def ::required-perms
  "The permissions required to run a query, as returned by [[required-perms-for-query]]."
  [:map {:closed true}
   [:source-card-ids       {:optional true} [:set ::lib.schema.id/card]]
   [:card-ids              {:optional true} [:set ::lib.schema.id/card]]
   [:perms/view-data       {:optional true} ::perm-value]
   [:perms/create-queries  {:optional true} ::perm-value]])

(mu/defn has-perm-for-query? :- :boolean
  "Returns true when the query is accessible for the given perm-type and required-perms for individual tables, or the
  entire DB, false otherwise. Only throws if the permission format is incorrect."
  [query                        :- ::query
   perm-type                    :- [:enum :perms/view-data :perms/create-queries]
   required-perms               :- ::required-perms]
  (has-perm-for-query-with? (single-check-answers query required-perms) query perm-type required-perms))

(defn- hydrate-can-read
  "`cards` hydrated with `:can_read` together, or, when that throws, each one alone, a Card whose hydration throws
  carrying what it threw under `::hydration-error` in its metadata."
  [cards]
  (try
    (vec (t2/hydrate cards :can_read))
    (catch Throwable _
      (mapv (fn [card]
              (try
                (t2/hydrate card :can_read)
                (catch Throwable e
                  (vary-meta card assoc ::hydration-error e))))
            cards))))

(defn- card-read-answers
  "`{[database-id card-id] card}` for each `[database-id card-ids]` of `database-card-ids`: the Card [[card]] gives in
  that Database, hydrated with `:can_read` in that Database's store together with the others of it, or what looking
  it up throws."
  [database-card-ids]
  (let [database-id->card-ids (reduce (fn [m [database-id card-ids]] (update m database-id (fnil into []) card-ids))
                                      {}
                                      database-card-ids)]
    (into {}
          (mapcat (fn [[database-id card-ids]]
                    (let [card-ids (vec (distinct card-ids))]
                      (try
                        (qp.store/with-metadata-provider database-id
                          (lib.metadata/bulk-metadata (qp.store/metadata-provider) :metadata/card card-ids)
                          (let [entries (mapv (fn [card-id]
                                                [[database-id card-id] (try (card database-id card-id)
                                                                            (catch Throwable e e))])
                                              card-ids)
                                found   (filterv #(not (instance? Throwable (second %))) entries)]
                            (into entries (map vector (map first found) (hydrate-can-read (mapv second found))))))
                        (catch Throwable e
                          (mapv (fn [card-id] [[database-id card-id] e]) card-ids))))))
          database-id->card-ids)))

(defn- check-cards-readable
  "Throws, as [[check-cards-read-perms]] does, unless the current user reads each Card of `card-ids` in the Database
  with `database-id`, from `answers`."
  [answers database-id card-ids]
  (when (seq card-ids)
    (let [card-ids (vec card-ids)
          id->card @(:cards answers)
          cards    (mapv #(get id->card [database-id %]) card-ids)]
      (when-let [e (first (filter #(instance? Throwable %) cards))]
        (throw e))
      (when-let [e (some (comp ::hydration-error meta) cards)]
        (throw e))
      (doseq [[card-id card] (map vector card-ids cards)]
        (when-not (mi/can-read? card)
          (throw (perms-exception (tru "You do not have permissions to view Card {0}." (pr-str card-id))
                                  {:card-ids #{card-id}}
                                  {:card-id card-id})))))))

(mu/defn check-cards-read-perms
  "Check that the current user has permissions to read each Card of `card-ids`, or throw an Exception for the first
  they cannot read. The Cards are hydrated together."
  [database-id :- [:maybe ::lib.schema.id/database]
   card-ids    :- [:seqable ::lib.schema.id/card]]
  (when (seq card-ids)
    (check-cards-readable {:cards (delay (card-read-answers [[database-id card-ids]]))} database-id card-ids)))

(defn- check-data-perms-with
  "Throws, as [[check-data-perms]] does, unless the current user has the data permissions `query` needs,
  `required-perms`, from `answers`, and returns true otherwise."
  [answers query required-perms]
  (when-let [source-card-ids (:source-card-ids required-perms)]
    (or (can-read-card-collections? answers source-card-ids)
        (throw (perms-exception required-perms))))
  ;; Check view-data and create-queries permissions, for individual tables or the entire DB:
  (when (or (not (has-perm-for-query-with? answers query :perms/view-data required-perms))
            (not (has-perm-for-query-with? answers query :perms/create-queries required-perms)))
    (throw (perms-exception required-perms)))
  ;; Native queries bypass sandboxing, so a user with an enforced sandbox on the database can't run them there, even
  ;; if one of their groups grants native access.
  (when (and (= :query-builder-and-native (:perms/create-queries required-perms))
             (sandboxed-database? answers (:database query)))
    (throw (perms-exception required-perms)))
  true)

(defn check-data-perms
  "Checks whether the current user has sufficient view data and query permissions to run `query`. Returns `true` if the
  user has perms for the query, and throws an exception otherwise (exceptions can be disabled by setting
  `throw-exceptions?` to `false`)."
  [query required-perms & {:keys [throw-exceptions?]
                           :or   {throw-exceptions? true}}]
  (try
    (check-data-perms-with (single-check-answers query required-perms) query required-perms)
    (catch clojure.lang.ExceptionInfo e
      (if throw-exceptions?
        (throw e)
        false))))

(defn- check-query-allowed
  "Throws unless the current user may run `query`, which needs `required-perms`, from `answers`, and returns true
  otherwise."
  [answers {database-id :database :as query} required-perms]
  (check-data-perms-with answers query required-perms)
  ;; Check card read permissions for any cards referenced in subqueries!
  (check-cards-readable answers database-id (:card-ids required-perms))
  true)

(defn- batch-provider
  "The metadata provider the queries of the Database with `db-id` among `queries` read in a run check: the one they all
  carry already when it is the same, so that it is not loaded again, else the one shared provider of that Database."
  [db-id queries]
  (let [providers (keep #(when (and (map? %) (= db-id (:database %))) (:lib/metadata %)) queries)
        db-count  (count (filter #(and (map? %) (= db-id (:database %))) queries))]
    (if (and (seq providers)
             (= (count providers) db-count)
             (every? #(identical? (first providers) %) providers))
      (first providers)
      (lib-be/application-database-metadata-provider db-id))))

(defn- shared-provider-query
  "`query`, with its metadata provider replaced by `shared`, the provider of its Database in the batch, when it reads
  the same app DB, so that every query of a run check reads one cache per Database."
  [shared query]
  (let [mp (when (map? query) (:lib/metadata query))]
    (cond-> query
      (and mp shared (= mp shared)) (assoc :lib/metadata shared))))

(defn- referenced-entity-ids
  "What `queries`, MBQL 5 queries over `mp`, reference at any depth of Cards, with one bulk read of the Cards per level
  of nesting."
  [mp queries]
  (loop [acc  (lib/all-referenced-entity-ids queries)
         seen #{}]
    (let [card-ids (set/difference (:card acc) seen)]
      (if (empty? card-ids)
        acc
        (recur (let [card-queries (into []
                                        (comp (keep :dataset-query)
                                              (filter seq)
                                              (keep #(try (lib/query mp %) (catch Throwable _ nil))))
                                        (lib.metadata/bulk-metadata mp :metadata/card card-ids))]
                 (if (seq card-queries)
                   (merge-with set/union acc (lib/all-referenced-entity-ids card-queries))
                   acc))
               (into seen card-ids))))))

(defn- prefetch-run-check-metadata
  "Loads in bulk into `db-id->provider`, the provider of each Database, what `queries` over it reference, those that
  are MBQL 5 queries over that provider and those without a provider, so that working out what they need reads no
  metadata one query at a time."
  [db-id->provider queries]
  (doseq [[db-id db-queries] (group-by :database (filter map? queries))
          :let  [mp         (db-id->provider db-id)
                 db-queries (when mp
                              (into []
                                    (keep #(cond
                                             (identical? mp (:lib/metadata %)) %
                                             (nil? (:lib/metadata %))          (try
                                                                                 (lib/query mp %)
                                                                                 (catch Throwable _
                                                                                   nil))))
                                    db-queries))]
          :when (seq db-queries)]
    (try
      (lib-be/bulk-load-query-metadata! mp (referenced-entity-ids mp db-queries))
      (catch Throwable e
        (log/debugf "Could not prefetch the metadata of run checks: %s" (ex-message e))))))

(defn- shared-provider-queries
  "`queries` moved onto the provider of each Database in the batch by [[shared-provider-query]], with that provider
  loaded in bulk by [[prefetch-run-check-metadata]]."
  [queries]
  (let [db-ids          (into #{} (comp (filter map?) (map :database) (filter pos-int?)) queries)
        db-id->provider (into {} (map (fn [db-id] [db-id (batch-provider db-id queries)])) db-ids)
        queries         (mapv #(shared-provider-query (when (map? %) (db-id->provider (:database %))) %) queries)]
    (prefetch-run-check-metadata db-id->provider queries)
    queries))

(defn- run-check-answers
  "[[permission-answers]] for those of `checks`, `{:query :required-perms}` maps, whose `:required-perms` is a map."
  [checks]
  (permission-answers (into []
                            (comp (filter (comp map? :required-perms))
                                  (map #(select-keys % [:query :required-perms])))
                            checks)))

(defn- run-check-source-card-id
  "The id of the source Card of `query` when that Card is all it reads, as [[source-card-only-card-id]] answers it, or
  nil when it reads more, has none, or reading it throws."
  [query]
  (when (map? query)
    (try
      (source-card-only-card-id (->mbql5 query))
      (catch Throwable _
        nil))))

(defn- source-card-instances
  "The Card with its `:collection_id` of each of `card-ids` that exists, by id, read for all of them at once, or nil
  when there is none or reading them fails, so that each query reads its own."
  [card-ids]
  (try
    (when-let [card-ids (seq (into [] (comp (remove nil?) (distinct)) card-ids))]
      (card-instances (vec card-ids)))
    (catch Throwable _
      nil)))

(defn- run-check-queries
  "`queries`, moved onto one shared metadata provider per Database by [[shared-provider-queries]] when there are
  several, so that a single query keeps the provider it came with."
  [queries]
  (if (next queries)
    (shared-provider-queries queries)
    (vec queries)))

(defn- query-run-answers*
  "Whether the current user may run each of `queries`, whose permissions are worked out with the same element of
  `perms-opts`, with the answers read for all of them together and only those to preprocess preprocessed as admin."
  [queries perms-opts]
  (let [queries     (vec queries)
        perms-opts  (vec (take (count queries) perms-opts))
        card-ids    (mapv run-check-source-card-id queries)
        preprocess  (into []
                          (keep-indexed (fn [i query]
                                          (let [opts (nth perms-opts i)]
                                            (when (and (seq query)
                                                       (nil? (nth card-ids i))
                                                       (not (:resolved-source-ids opts))
                                                       (not (:already-preprocessed? opts)))
                                              i))))
                          queries)
        queries     (reduce (fn [queries [i query]] (assoc queries i query))
                            queries
                            (map vector preprocess (run-check-queries (mapv #(nth queries %) preprocess))))
        id->card    (source-card-instances card-ids)
        required    (fn []
                      (mapv (fn [query opts]
                              {:query          query
                               :required-perms (try
                                                 (required-perms-for-query query (cond-> opts
                                                                                   id->card (assoc :id->card id->card)))
                                                 (catch Throwable e
                                                   e))})
                            queries perms-opts))
        checks      (if (and (seq preprocess) (not api/*is-superuser?*))
                      (request/as-admin (required))
                      (required))
        answers     (run-check-answers checks)]
    (mapv (fn [{:keys [query required-perms]} {:keys [throw-exceptions?]}]
            (try
              (when (instance? Throwable required-perms)
                (throw required-perms))
              (check-query-allowed answers query required-perms)
              (catch clojure.lang.ExceptionInfo e
                (if (and throw-exceptions? (not (:permissions-error? (ex-data e))))
                  (throw e)
                  false))))
          checks perms-opts)))

(mu/defn query-run-answers :- [:sequential :boolean]
  "Whether the current user may run each of `queries`, in order, with the permissions they need read together; with
  `throw-non-permission-errors?` anything but a denial, such as a failure to work out what a query needs, throws."
  ([queries :- [:sequential [:maybe ::query]]]
   (query-run-answers queries false))

  ([queries               :- [:sequential [:maybe ::query]]
    already-preprocessed? :- :boolean]
   (query-run-answers queries already-preprocessed? false))

  ([queries                      :- [:sequential [:maybe ::query]]
    already-preprocessed?        :- :boolean
    throw-non-permission-errors? :- :boolean]
   (lib-be/with-metadata-provider-cache
     (query-run-answers* queries (repeat {:already-preprocessed? already-preprocessed?
                                          :throw-exceptions?     throw-non-permission-errors?})))))

(mu/defn resolved-query-run-answers :- [:sequential :boolean]
  "[[query-run-answers]] for `queries` whose [[query->resolved-source-ids]], the same element of
  `resolved-source-ids`, are already known, without preprocessing them, denying a query whose resolved source ids are
  empty, which only a failed resolution produces."
  [queries             :- [:sequential ::query]
   resolved-source-ids :- [:sequential [:maybe ResolvedSourceIds]]]
  (let [resolved (filterv #(seq (nth resolved-source-ids %)) (range (count queries)))
        answers  (zipmap resolved
                         (when (seq resolved)
                           (query-run-answers* (mapv #(nth queries %) resolved)
                                               (mapv (fn [i] {:resolved-source-ids (nth resolved-source-ids i)
                                                              :throw-exceptions?   false})
                                                     resolved))))]
    (mapv (fn [i]
            (if (contains? answers i)
              (get answers i)
              (do (log/debug "Empty resolved source ids; denying")
                  false)))
          (range (count queries)))))

(defn resolved-source-ids-answers
  "[[query->resolved-source-ids]] of each of `queries`, in order, or what it throws for one, preprocessed under one
  admin binding with the metadata they read loaded together."
  [queries]
  (lib-be/with-metadata-provider-cache
    (let [queries (run-check-queries queries)]
      (request/as-admin
        (mapv #(try
                 (query->resolved-source-ids %)
                 (catch Throwable e
                   e))
              queries)))))

(defn- native-grant-database-ids
  "Those of `db-ids` on whose every Table `every-table`, a function of a permission type and Database ids that returns
  `{db-id value}`, gives the values that a native query needs. One call of `every-table` per permission type."
  [every-table db-ids]
  (let [required-perms (native-perms nil)
        allowed-ids    (fn [ids perm-type]
                         (let [values (every-table perm-type ids)]
                           (filterv #(perms/at-least-as-permissive? perm-type (get values %) (get required-perms perm-type))
                                    ids)))]
    (reduce (fn [ids perm-type] (cond-> ids (seq ids) (allowed-ids perm-type)))
            (vec (distinct db-ids))
            query-perm-types)))

(mu/defn native-query-database-ids :- [:set ::lib.schema.id/database]
  "The set of those of `db-ids`, the audit Database left out, against which the current user may run a native query
  that references no Card, as [[check-data-perms-with]] answers it. Read with one statement per permission type and
  none per Database."
  [db-ids :- [:sequential ::lib.schema.id/database]]
  (let [user-info (perms/user-info api/*current-user-id*)]
    (into #{}
          (remove #(or (= % audit/audit-db-id) (perms/sandboxed-user-for-db? %)))
          (native-grant-database-ids #(perms/every-table-in-database-permissions-for-user user-info %1 %2) db-ids))))

(mu/defn native-query-database-ids-for-groups :- [:set ::lib.schema.id/database]
  "The set of those of `db-ids`, the audit Database left out, against which a user in exactly the groups with
  `group-ids`, who is not an admin, may run a native query that references no Card, by the grants of the groups, as
  [[native-query-database-ids]] answers it for a user. Row and column security is not checked: it closes native
  queries for a user to whom it applies."
  [group-ids :- [:set ms/PositiveInt]
   db-ids    :- [:sequential ::lib.schema.id/database]]
  (into #{}
        (remove #(= % audit/audit-db-id))
        (native-grant-database-ids #(perms/every-table-in-database-permissions-for-groups group-ids %1 %2) db-ids)))

(defn assoc-can-query
  "Each of `instances`, nil ones left nil, with `k` set to whether the current user reads it and may run the query
  under `query-key`, both answered for all instances at once."
  [instances k query-key]
  (run! #(when % (api/check-500 (contains? % query-key) (format "No %s is set for a %s." query-key (t2/model %))))
        instances)
  (lib-be/with-metadata-provider-cache
    (let [instances (vec (t2/hydrate instances :can_read))
          readable  (filterv #(some-> (instances %) mi/can-read?) (range (count instances)))
          runnable  (zipmap readable (query-run-answers (mapv #(get (instances %) query-key) readable)))]
      (into []
            (map-indexed (fn [i instance]
                           (when instance
                             (assoc instance k (boolean (get runnable i))))))
            instances))))

(defn- table-permissions
  "The current user's `perm-type` value on each of `tables`, as `{table-id value}`, from one bulk question."
  [perm-type tables]
  (perms/table-permissions-for-user (perms/user-info api/*current-user-id*)
                                    perm-type
                                    (into {} (map (juxt :id :db_id)) tables)))

(defn- directly-queryable-table-ids
  "The ids of the `tables` the current user can query: those with unrestricted view-data on which they can create
  queries, which on EE a Table published into a Collection they read also grants."
  [tables]
  (let [view-data      (table-permissions :perms/view-data tables)
        create-queries (table-permissions :perms/create-queries tables)]
    (into #{}
          (comp (map :id)
                (filter #(and (= :unrestricted (get view-data %))
                              (perms/at-least-as-permissive? :perms/create-queries (get create-queries %) :query-builder))))
          tables)))

(mr/def ::table
  "A Table, of which the permission rules read the id and the Database id."
  [:map [:id ::lib.schema.id/table] [:db_id ::lib.schema.id/database]])

(mu/defn queryable-table-ids :- [:set ::lib.schema.id/table]
  "The ids of those of `tables`, maps with `:id` and `:db_id`, that the current user can query, a Table with external
  remaps counting only when every Table `remap-targets` maps its id to is queryable too."
  ([tables :- [:sequential ::table]]
   (queryable-table-ids tables {}))
  ([tables        :- [:sequential ::table]
    remap-targets :- [:map-of ::lib.schema.id/table [:set ::lib.schema.id/table]]]
   (let [queryable (directly-queryable-table-ids (into (vec tables)
                                                       (mapcat (fn [{:keys [id db_id]}]
                                                                 (map (fn [target-id] {:id target-id :db_id db_id})
                                                                      (get remap-targets id))))
                                                       tables))]
     (into #{}
           (comp (map :id)
                 (filter #(and (contains? queryable %)
                               (every? queryable (get remap-targets %)))))
           tables))))

(mu/defn check-parameter-field-permissions
  "Throw a 403 unless the current user can query each Table the Fields with `field-ids` belong to, answered by the
  Tables' `:can_query` hydration."
  [field-ids :- [:maybe [:sequential ::lib.schema.id/field]]]
  (when-let [table-ids (when (seq field-ids)
                         (query-permissions.db/field-table-ids (set field-ids)))]
    (let [id->table (into {}
                          (map (fn [table] [(:id table) table]))
                          (t2/hydrate (mapv (fn [[id db-id]] (t2/instance :model/Table {:id id :db_id db-id}))
                                            (query-permissions.db/table-id->database-id table-ids))
                                      :can_query))]
      (doseq [table-id table-ids
              :let     [table (id->table table-id)]
              :when    (and table (not (mi/can-query? table)))]
        (throw (ex-info (tru "You must have data permissions to add a parameter referencing this Field.")
                        {:status-code 403}))))))

(mr/def ::run-check-options
  "Options of [[check-run-permissions-for-queries]]."
  [:maybe [:map {:closed true}
           [:allow-sensitive-fields? {:optional true} :boolean]]])

(defn- preprocessed-queries
  "Each of `queries` preprocessed as an admin, or nil for a nil one or one that cannot be."
  [queries]
  (try
    (request/as-admin
      (mapv #(when %
               (try
                 (qp.preprocess/preprocess %)
                 (catch Throwable _
                   nil)))
            queries))
    (catch Throwable _
      (mapv (constantly nil) queries))))

(defn- prepared-run-checks
  "What [[check-run-permissions-for-queries]] checks for each of `queries`: `{:query :expanded? :required-perms}`, the
  query preprocessed when it can be and the permissions it needs or what working them out threw, or `{:error e}` when
  the check of sensitive columns threw `e`."
  [queries {:keys [allow-sensitive-fields?]}]
  (let [errors   (mapv #(try
                          (when-not allow-sensitive-fields?
                            (qp.sensitive-fields/check-query-can-be-saved! %))
                          nil
                          (catch Throwable e
                            e))
                       queries)
        queries  (mapv #(dissoc % :query-permissions/perms) queries)
        expanded (preprocessed-queries (mapv (fn [query error] (when-not error query)) queries errors))]
    (mapv (fn [query error expanded]
            (if error
              {:error error}
              (let [query     (or expanded query)
                    expanded? (some? expanded)]
                {:query          query
                 :expanded?      expanded?
                 :required-perms (try
                                   (required-perms-for-query query {:already-preprocessed? expanded? :throw-exceptions? false})
                                   (catch Throwable e
                                     e))})))
          queries errors expanded)))

(defn- throw-cannot-save
  "Throws the 403 that refuses to save `query`, with the permissions it needs."
  [query expanded?]
  (let [required-perms (try
                         (required-perms-for-query query :already-preprocessed? expanded? :throw-exceptions? true)
                         (catch Throwable e
                           e))]
    (throw (ex-info (tru "You cannot save this Question because you do not have permissions to run its query.")
                    {:status-code    403
                     :query          query
                     :required-perms (if (instance? Throwable required-perms)
                                       :error
                                       required-perms)}
                    (when (instance? Throwable required-perms)
                      required-perms)))))

(defn- check-prepared-run-check
  "Throws what [[check-run-permissions-for-queries]] throws for the query of `prepared`, one of
  [[prepared-run-checks]], from `answers`."
  [answers {:keys [error query expanded? required-perms]}]
  (when error
    (throw error))
  (when-not (try
              (when (instance? Throwable required-perms)
                (throw required-perms))
              (check-query-allowed answers query required-perms)
              (catch clojure.lang.ExceptionInfo _
                false))
    (throw-cannot-save query expanded?)))

(mu/defn check-run-permissions-for-queries :- :nil
  "Throws a 403 for the first of `queries`, each of which must be a map, in order, that the current user may not run,
  or what the check for `:sensitive` columns throws for it; `allow-sensitive-fields?` skips that check for saved
  content that is being restored."
  ([queries :- [:sequential ::query]]
   (check-run-permissions-for-queries queries nil))
  ([queries :- [:sequential ::query]
    options :- ::run-check-options]
   (doseq [query queries]
     (assert (map? query)))
   (lib-be/with-metadata-provider-cache
     (let [prepared (prepared-run-checks (run-check-queries queries) options)
           answers  (run-check-answers prepared)]
       (run! #(check-prepared-run-check answers %) prepared)))))
