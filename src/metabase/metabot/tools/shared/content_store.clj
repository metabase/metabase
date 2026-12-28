(ns metabase.metabot.tools.shared.content-store
  "Permission-aware wrappers around [[serialization.protocol.mp/ContentStore]].

  The store in `protocol.mp` is permission-agnostic so serdes import and background tasks can
  use it with no authenticated user. HTTP and agent-tool paths run under a current user and must
  layer a check on top; this namespace is that chokepoint.

  [[read-checked]] gates all six methods, both lookup directions: the export direction can
  surface entity_ids of Cards / Measures / Segments referenced inside an exported query body,
  which is the N1 ACL gap this namespace closes. A row the current user cannot read never reaches
  the caller, and rows pass through unchanged when `api/*current-user-id*` is unbound (serdes,
  REPL, background tasks, tests with no auth context).

  What varies is whether a refusal is audited: [[api/read-check]] leaves an ERROR log line and an
  `:event/read-permission-failure`, [[api/check-403]] throws the same bare 403 without them.
  [[default-store]] audits the `-by-entity-id` methods only, [[audited-store]] audits all six,
  and [[*audit-refusals?*]] suppresses auditing for a caller that discards the
  refusal."
  (:require
   [metabase.api.common :as api]
   [metabase.lib-be.core :as lib-be]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.metadata-perms :as metabot.perms]
   [metabase.metabot.tools.shared :as shared]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.setup :as qp.setup]
   [metabase.serialization.protocol.mp :as serialization.protocol.mp]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *audit-refusals?*
  "Whether a permission-aware [[serialization.protocol.mp/ContentStore]] audits a refusal, i.e. leaves the ERROR log
  line and `:event/read-permission-failure` that `api/read-check` does, rather than throwing a bare 403. Bind to false
  around a lookup whose refusal you catch and discard; the permission check itself is unaffected."
  true)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *last-lookup-refused?*
  "Set to `true` by [[read-checked]] when a lookup was refused on permissions rather than simply
  missing.

  The two are deliberately indistinguishable to the *agent* — same status, same error key, so a
  guessable id cannot be used to probe for hidden content. Some internal callers still need to
  tell them apart: `llm-shape/export-query-for-llm` renders nothing at all for a refusal but
  falls back to pretty-printed EDN for a genuine export failure, and without this it would print
  the raw query for a card the caller may not read. Bind it per lookup and read it after; it says
  nothing about *which* row was refused, so it cannot itself become an oracle."
  (atom false))

(defn- permission-checked
  "Permission-check `row`, or return it unchanged when `api/*current-user-id*` is unbound. `nil`
  propagates (no row → nothing to check; the per-model resolvers turn `nil` into a clean
  `:unknown-…` agent error).

  Two independent axes, because two fixes to this function wanted different things and both were
  right:

  `audited?` picks the check. `api/read-check` writes an audit entry for the refusal;
  `api/check-403` does not. Refusals on `-by-entity-id` are always audited, and `-by-id` refusals
  are audited when the caller asked for it (BOT-1956).

  `collapse-denial?` picks what the *caller* sees, and the two surfaces want opposite things:

  - **By numeric id** (`collapse-denial?` true): return `nil`, so \"exists but you may not read
    it\" and \"does not exist\" reach the caller as the same `:unknown-…` error. Numeric ids are
    sequential and trivially guessable, so a distinguishable denial is an existence oracle.
  - **By entity_id** (`collapse-denial?` false): let the 403 through. A 21-character NanoID is
    not guessable, so there is nothing to enumerate, and callers rely on the accurate status —
    `llm-shape/export-query-for-llm` suppresses its EDN fallback on one.

  The axes do not trade off against each other: a collapsed denial is still audited, so the
  refusal stays silent to the agent and visible to the audit log.

  Either way the refusal is recorded in [[*last-lookup-refused?*]] for callers that need to know
  a denial happened without depending on the status."
  [{:keys [audited? collapse-denial?]} row]
  (cond
    (nil? row)              nil
    api/*current-user-id*   (try
                              (if (and audited? *audit-refusals?*)
                                (api/read-check row)
                                (do (api/check-403 (mi/can-read? (t2/hydrate row :can_read))) row))
                              (catch clojure.lang.ExceptionInfo e
                                (if (= 403 (:status-code (ex-data e)))
                                  (do (reset! *last-lookup-refused?* true)
                                      (when-not collapse-denial? (throw e)))
                                  (throw e))))
    :else                   row))

(defn read-checked
  "Wrap `store` so every lookup permission-checks its row when `api/*current-user-id*` is bound.
  Symmetric across all six `ContentStore` methods; see [[permission-checked]] for what a refusal
  costs on each. `audited-by-id?` audits the `-by-id` refusals too."
  ([store] (read-checked store false))
  ([store audited-by-id?]
   (let [by-eid {:audited? true            :collapse-denial? false}
         by-id  {:audited? audited-by-id?  :collapse-denial? true}]
     (reify serialization.protocol.mp/ContentStore
       (card-by-entity-id    [_ eid] (permission-checked by-eid (serialization.protocol.mp/card-by-entity-id    store eid)))
       (measure-by-entity-id [_ eid] (permission-checked by-eid (serialization.protocol.mp/measure-by-entity-id store eid)))
       (segment-by-entity-id [_ eid] (permission-checked by-eid (serialization.protocol.mp/segment-by-entity-id store eid)))
       (card-by-id           [_ id]  (permission-checked by-id  (serialization.protocol.mp/card-by-id           store id)))
       (measure-by-id        [_ id]  (permission-checked by-id  (serialization.protocol.mp/measure-by-id        store id)))
       (segment-by-id        [_ id]  (permission-checked by-id  (serialization.protocol.mp/segment-by-id        store id)))))))

(def default-store
  "[[serialization.protocol.mp/unchecked-app-db-content-store]] under [[read-checked]]. The store for any agent
  or tool path running under an authenticated request, over a query loaded from the app DB."
  (read-checked serialization.protocol.mp/unchecked-app-db-content-store))

(def audited-store
  "[[default-store]] with `-by-id` refusals audited too. For a query the client supplied rather
  than one loaded from the app DB, where the numeric ids in it are the caller's own."
  (read-checked serialization.protocol.mp/unchecked-app-db-content-store true))

;;; The stores gate the content *inside* an export. Exporting also resolves table and field ids
;;; to names through an unfiltered provider, so the query's database and referenced tables need
;;; their own gate first. Same quiet/audited split as the stores, for the same reason.

(defn- resolve-effective-database
  "`query` with `:database` resolved to the id the export really uses: the virtual id `-1337`
  resolves through the source card, so gating on the raw value would check an id the export
  never touches. Nil when it can't be resolved."
  [query]
  (when (map? query)
    (try
      (lib-be/resolve-database query)
      (catch Exception _ nil))))

(def ^:private exported-table-id-keys
  [:source-table :source_table])

(def ^:private exported-card-id-keys
  [:source-card :source_card :card-id :card_id])

(def ^:private exported-field-id-keys
  [:source-field])

(defn- exported-entity-ids
  [normalized]
  (let [ids (fn [ks node] (into #{} (comp (map #(get node %)) (filter pos-int?)) ks))]
    (reduce
     (fn [acc node]
       (cond
         (map? node)
         (-> acc
             (update :table into (ids exported-table-id-keys node))
             (update :card  into (ids exported-card-id-keys node))
             (update :field into (ids exported-field-id-keys node)))

         (and (vector? node) (not (map-entry? node)))
         (case (keyword (first node))
           (:field :field-id) (update acc :field into (filter pos-int?) [(nth node 1 nil) (nth node 2 nil)])
           :metric            (update acc :card into (filter pos-int?) [(nth node 1 nil) (nth node 2 nil)])
           acc)

         :else acc))
     {:table #{} :card #{} :field #{}}
     (tree-seq coll? seq normalized))))

(defn- sandbox-visible-fields?
  [field-id->table-id]
  (let [restricted (metabot.perms/sandbox-restricted-fields (set (vals field-id->table-id)))]
    (every? (fn [[field-id table-id]]
              (if-let [allowed (get restricted table-id)]
                (contains? allowed field-id)
                true))
            field-id->table-id)))

(defn- every-readable?
  "Whether the current user can read every Card with `card-ids`, in order, throwing a 404 for a missing one; with
  `audited?` a refusal leaves the [[api/read-check]] audit trail."
  [audited? card-ids]
  (if audited?
    (every? #(try
               (api/read-check :model/Card %)
               true
               (catch clojure.lang.ExceptionInfo e
                 (if (= 403 (:status-code (ex-data e)))
                   false
                   (throw e))))
            card-ids)
    (let [id->card (into {}
                         (map (juxt :id identity))
                         (t2/hydrate (metabot.db/cards-with-ids (into [] (distinct) card-ids)) :can_read))]
      (every? #(mi/can-read? (api/check-404 (id->card %))) card-ids))))

(defn- permission-refusal?
  "Whether `e`, or an exception in its cause chain, is a permission refusal."
  [e]
  (boolean (some #(let [data (ex-data %)]
                    (or (:permissions-error? data) (= 403 (:status-code data))))
                 (u/full-exception-chain e))))

(defn run-permitted?
  "Whether the query processor's own permission check lets the current user run `normalized`.

  Throws when the check fails for a reason that is not a permission refusal."
  [normalized]
  (try
    ;; the run path preprocesses as the current user, then checks the preprocessed query: that is where the
    ;; saved questions under a card, their result_metadata and the EE block rule are checked
    (qp.setup/with-qp-setup [query normalized]
      (let [preprocessed (qp.preprocess/preprocess query)]
        (qp.perms/check-query-permissions* preprocessed)
        ;; the query processor asserts this only when it runs the query
        (when (:impersonation/role preprocessed)
          (premium-features/assert-has-feature :advanced-permissions (tru "Advanced Permissions"))))
      true)
    (catch clojure.lang.ExceptionInfo e
      ;; preprocessing wraps a refusal from a middleware in a `:type :qp` error, and a refusal such as the
      ;; database-routing destination check carries only `:status-code 403`
      (if (permission-refusal? e)
        (do (log/info e "The current user may not run a query that Metabot checked")
            false)
        (throw e)))))

(defn card-sources-accessible?
  "[[run-permitted?]], but always true for an admin, without running the check."
  [normalized]
  ;; an admin has every data permission, so skip the preprocess
  (or api/*is-superuser?*
      (run-permitted? normalized)))

(defn- preprocessing-failure?
  "Whether `e` is the failure of a preprocessing middleware, which the query processor wraps with the middleware as
  `:fn`."
  [e]
  (let [{error-type :type middleware :fn} (ex-data e)]
    (and (= :qp error-type) (some? middleware))))

(defn- runnable-normalized-query
  "`resolved` normalized, when the current user may run it and see every table and field it names.

  The checks are the query processor's own run check (a saved question authorizes through its collection,
  native SQL through database-wide native access), then a per-table check on the ids the export resolves to
  names and a column-sandbox check on its field refs. A query on a saved question also goes through
  [[card-sources-accessible?]]. The saved questions the query reads from are checked first with the caller's
  audit polarity, since the run check refuses them without a trail. Measure / segment refs are not checked
  here; the stores gate those with the caller's audit polarity.

  Nil when they may not, and `::unchecked` when the check could not be made at all - a query that
  will not normalize, permissions that will not calculate. That is not a denial, so the caller
  still renders the query, just without resolving anything in it. The exception is
  [[card-sources-accessible?]], which runs only on a query that clears the run check: when its permission check
  cannot be made, the result is nil, but a query that does not preprocess is still `::unchecked`. An admin skips it,
  so an admin still gets a query over an inactive table. Normalizing is
  the first thing the check does, so the result comes back rather than leaving the export to repeat it."
  [audited? resolved]
  (try
    ;; strict, or a query that will not parse degrades to {} and reads as a denial instead of
    ;; reaching the catch below (it also logs at ERROR on the way past)
    (let [normalized                 (lib-be/normalize-query nil resolved {:strict? true})
          database-id                (:database normalized)
          {:keys [table card field]} (exported-entity-ids normalized)]
      (when (and (pos-int? database-id)
                 (every-readable? audited? card)
                 ;; throw on a calculation failure, so it lands in the catch below as a check we
                 ;; could not make rather than reading as a denial
                 (first (query-perms/query-run-answers [normalized] false true)))
        (let [field-table (metabot.perms/field-id->table-id field)
              table-ids   (into (set table) (vals field-table))]
          (when (and (= table-ids (metabot.perms/queryable-table-ids table-ids))
                     (sandbox-visible-fields? field-table)
                     ;; the run check clears a query on a saved question on the card read alone, but the query
                     ;; processor also checks the expanded query. Skip the extra preprocess for a query that reads
                     ;; no saved question.
                     (or (empty? card)
                         ;; only this check clears what is under a saved question, so here a permission check that
                         ;; cannot be made is a refusal, not an unchecked query: the query processor refuses an
                         ;; inactive table under the card before it checks any permission. A query that does not
                         ;; preprocess, such as one on a model whose source question is gone, goes to the catch below
                         ;; and renders unchecked, as a query whose run check cannot be made does
                         (try
                           (card-sources-accessible? normalized)
                           (catch Exception e
                             (when (preprocessing-failure? e)
                               (throw e))
                             (log/warnf "Withholding a query whose saved-question sources could not be checked: %s"
                                        (ex-message e))
                             false))))
            normalized))))
    (catch Exception e
      (log/debugf "Rendering a query unresolved, since it could not be permission-checked: %s"
                  (ex-message e))
      ::unchecked)))

(defn- cached-pass
  "Memoize an allowed gate result on the agent's memory for the rest of the turn: the check
  preprocesses the query in full, and the same conversation query is usually read more than once.
  Refusals are not kept - that is where the audit trail lives, and it has to fire on every read.
  Outside an agent run there is nowhere to cache, so the check just runs."
  [cache-key f]
  (if-let [memory-atom shared/*memory-atom*]
    (or (get-in @memory-atom [:query-gate-cache cache-key])
        (let [result (f)]
          (when result
            (swap! memory-atom assoc-in [:query-gate-cache cache-key] result))
          result))
    (f)))

(defn query-for-export
  "How the caller should render `query`, or nil when the current user may not see it at all.
  Run permission is the rule: reading the database is not enough, and a saved question the user
  can read authorizes a query over a database they cannot query. A query on a saved question that clears the run
  check must also pass the query processor's own permission check on the expanded query, and is refused when that
  second check cannot be made, for example over an inactive table. An admin skips the second check, so an admin
  still gets a query over an inactive table. When the run check itself cannot be made, or the query does not
  preprocess, the query comes back unchecked, as any other query does. With `audited?` the saved-question
  refusals are audited, for client-supplied queries where the ids are the caller's own.

  Three shapes come back, because a check that was never needed and a check that could not be made
  are not the same thing:

    `{:query q :mp mp}`       cleared. `q` is normalized and exports through `mp`, resolving its
                              ids to names.
    `{:query q}`              there was nothing to check. The query carries no `:database`, or its
                              database is gone and the metadata with it, so rendering it in full
                              reveals nothing. This is what master did.
    `{:query q :unchecked? true}`
                              the check could not be made at all: a database id that will not
                              resolve, a query that will not parse or preprocess, permissions that
                              will not calculate. Not a refusal, so the caller may still render the query,
                              but nothing in it may be resolved to a name."
  [query audited?]
  (if-not (and (map? query) (:database query))
    {:query query}
    (cached-pass
     [query audited?]
     (fn []
       (if-let [resolved (resolve-effective-database query)]
         (if (metabot.db/database-exists? (:database resolved))
           (let [normalized (runnable-normalized-query audited? resolved)]
             (cond
               (= ::unchecked normalized) {:query resolved :unchecked? true}
               (some? normalized)         {:query normalized
                                           :mp    (lib-be/application-database-metadata-provider
                                                   (:database normalized))}))
           {:query resolved})
         {:query query :unchecked? true})))))
