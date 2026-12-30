(ns metabase-enterprise.permission-debug.impl
  "Implementation of permission debugging functionality.

  Maps actions to it's own definition of a permission type since the permission types used in our
  modeling don't necessarily match 1:1 with actions a user may perform in the ui.

  | Action Type | Action | Target Model | Permissions |
  | ----------- | ------ | ------------ | ----------- |
  | `:card/read` | get a card model via API | card | perms/collection-access |
  | `:card/query` | run the query associated with the card | card → tables used in query | perms/view-data perms/collection-access |
  | `:card/download-data` | download data from the card query | card → tables used in query | perms/download-results perms/collection-access |
  | `:dashboard/read` | get a dashboard via API | dashboard | perms/collection-access |
  | `:dashboard/query` | see the results of a dashboard's cards | dashboard → each card as `:card/query` | perms/view-data perms/collection-access |
  | `:collection/read` | get a collection via API | collection | perms/collection-access |

  An answer carries the reasons per group (see [[metabase-enterprise.permission-debug.reasons]]), none for an admin and
  none for an item that doesn't exist. It says what is set, not whether a query will work.
  "
  (:require
   [clojure.set :as set]
   [metabase-enterprise.permission-debug.db :as permission-debug.db]
   [metabase-enterprise.permission-debug.reasons :as permission-debug.reasons]
   [metabase.audit-app.core :as audit]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def DebuggerSchema
  "Format of the response the Debugger will return"
  [:schema {:registry
            {::group-id :int
             ::reasons [:map {:closed true}
                        [:collection     {:optional true} :map]
                        [:sql-cards      {:optional true} [:sequential :map]]
                        [:tables         {:optional true} [:sequential :map]]
                        [:impersonations {:optional true} [:sequential :map]]
                        [:routes         {:optional true} [:sequential :map]]
                        [:refusals       {:optional true} [:sequential :map]]
                        [:download       {:optional true} :map]
                        [:downloads      {:optional true} :map]]
             ::perm-debug-info [:map {:closed true}
                                [:model-type  [:enum "card" "dashboard" "collection" "invalid"]]
                                [:model-id    :string]
                                [:decision    [:enum "allow" "denied" "limited" "undecided"]]
                                [:reasons     [:ref ::reasons]]
                                [:segment     [:set [:enum "sandboxed" "impersonated" "routed"]]]
                                [:message     [:sequential :string]]
                                [:data        [:map {:closed true}
                                               [:cards-total             {:optional true} :int]
                                               [:cards-blocked           {:optional true} :int]
                                               [:blocked-tables          {:optional true} [:map-of :string [:set :string]]]
                                               [:download-limited-tables  {:optional true} [:map-of :string [:set :string]]]
                                               [:download-no-tables       {:optional true} [:map-of :string [:set :string]]]]]
                                [:suggestions [:map-of ::group-id :string]]]}}
   ::perm-debug-info])

(def ActionType
  "Type of the action in the debugger API to dispatch on"
  [:enum :card/read :card/query :card/download-data :dashboard/read :dashboard/query :collection/read])

(def DebuggerArguments
  "Arguments for the Debugger function. The model type being operated on is inferred by the requested action type"
  [:map
   [:user-id pos-int?]
   [:model-id [:or pos-int? [:= "root"]]]
   [:action-type ActionType]])

(defmulti debug-permissions
  "Debug permissions for a given entity and user.

   Dispatches on the `:action-type` key in the input map.

   Expected input map keys:
   - `:user-id` - The ID of the user to check permissions for
   - `:model-id` - The ID of the model to check permissions against
   - `:action-type` - The type of permission to check (e.g., 'view', 'write')

   Returns a map conforming to the DebuggerSchema defined in the API."
  {:arglists '([debug-info-map])}
  (fn [{:keys [action-type user-id]}]
    (let [user-is-superuser? (permission-debug.db/user-superuser? user-id)]
      (if user-is-superuser?
        ::is-superuser
        action-type))))

(mu/defmethod debug-permissions :default :- DebuggerSchema
  [_debug-info-map :- DebuggerArguments]
  {:decision    "denied"
   :model-type  "invalid"
   :model-id    ""
   :reasons     {}
   :segment     #{}
   :message     [(tru "Unknown permission type")]
   :data        {}
   :suggestions {}})

(mu/defmethod debug-permissions ::is-superuser :- DebuggerSchema
  [{:keys [action-type model-id]} :- DebuggerArguments]
  {:decision    "allow"
   :model-type  (namespace action-type)
   :model-id    (str model-id)
   :reasons     {}
   :segment     #{}
   :message     [(tru "Superuser is allowed full access")]
   :data        {}
   :suggestions {}})

(defn- user-can-read?
  "Whether the User with `user-id` can read `entity`, checked as that User."
  [user-id entity]
  (request/with-current-user user-id
    (boolean (some-> entity (t2/hydrate :can_read) mi/can-read?))))

(mu/defn- merge-permission-check :- DebuggerSchema
  "Merges n permissions responses with right most wins semantics. model-type and model-id must match across
  permissions responses. If the decision is denied that should take precedence over undecided, then limited, which
  should be preferred over allowed when merging. The reasons of every response are kept, since a reason explains an
  answer even when another response wins."
  [& responses :- [:sequential DebuggerSchema]]
  (when (seq responses)
    (let [first-response (first responses)
          decision-precedence {"denied" 4 "undecided" 3 "limited" 2 "allow" 1}
          get-highest-precedence-decision (fn [decisions]
                                            (->> decisions
                                                 (map #(vector (decision-precedence %) %))
                                                 (sort-by first >)
                                                 first
                                                 second))]
      (reduce (fn [acc response]
                ;; Verify model-type and model-id match
                (when (or (not= (:model-type acc) (:model-type response))
                          (not= (:model-id acc) (:model-id response)))
                  (throw (ex-info "model-type and model-id must match across permission responses"
                                  {:acc acc :response response})))

                ;; Determine the winning decision
                (let [winning-decision (get-highest-precedence-decision [(:decision acc) (:decision response)])
                      acc-precedence (decision-precedence (:decision acc))
                      response-precedence (decision-precedence (:decision response))
                      ;; Only include fields from responses that have the winning decision precedence
                      acc-contributes? (= acc-precedence (decision-precedence winning-decision))
                      response-contributes? (= response-precedence (decision-precedence winning-decision))]
                  {:decision    winning-decision
                   :model-type  (:model-type response)
                   :model-id    (:model-id response)
                   :reasons     (merge (:reasons acc) (:reasons response))
                   :segment     (set/union (if acc-contributes? (:segment acc) #{})
                                           (if response-contributes? (:segment response) #{}))
                   :message     (into (if acc-contributes? (:message acc) [])
                                      (if response-contributes? (:message response) []))
                   :data        (merge (if acc-contributes? (:data acc) {})
                                       (if response-contributes? (:data response) {}))
                   :suggestions (merge (if acc-contributes? (:suggestions acc) {})
                                       (if response-contributes? (:suggestions response) {}))}))
              first-response
              (rest responses)))))

(defn- collection-id-reasons
  [user-id collection-id]
  {:collection (permission-debug.reasons/collection-reasons user-id collection-id)})

(defn- read-answer
  "The answer to whether the User can read the `model-type` with `model-id`, with its `reasons` and `message`."
  [model-type model-id can-read? reasons message]
  {:decision    (if can-read? "allow" "denied")
   :model-type  model-type
   :model-id    (str model-id)
   :reasons     reasons
   :segment     #{}
   :message     [message]
   :data        {}
   :suggestions {}})

(mu/defmethod debug-permissions :card/read :- DebuggerSchema
  [{:keys [user-id model-id] :as _debug-info} :- DebuggerArguments]
  (let [card      (permission-debug.db/card model-id)
        can-read? (user-can-read? user-id card)]
    (read-answer "card" model-id can-read?
                 (if card (collection-id-reasons user-id (:collection_id card)) {})
                 (if can-read?
                   (tru "User has permission to read this card")
                   (tru "User does not have permission to read this card")))))

(mu/defmethod debug-permissions :dashboard/read :- DebuggerSchema
  [{:keys [user-id model-id] :as _debug-info} :- DebuggerArguments]
  (let [dashboard (permission-debug.db/dashboard model-id)
        can-read? (user-can-read? user-id dashboard)]
    (read-answer "dashboard" model-id can-read?
                 (if dashboard (collection-id-reasons user-id (:collection_id dashboard)) {})
                 (if can-read?
                   (tru "User has permission to read this dashboard")
                   (tru "User does not have permission to read this dashboard")))))

(mu/defmethod debug-permissions :collection/read :- DebuggerSchema
  [{:keys [user-id model-id] :as _debug-info} :- DebuggerArguments]
  (let [collection-id (when (not= model-id "root") model-id)
        collection    (if collection-id
                        (permission-debug.db/collection collection-id)
                        collection.root/root-collection)
        can-read?     (user-can-read? user-id collection)]
    (read-answer "collection" model-id can-read?
                 (if collection (collection-id-reasons user-id collection-id) {})
                 (if can-read?
                   (tru "User has permission to read this collection")
                   (tru "User does not have permission to read this collection")))))

(defn- format-blocked
  "Formats a map of [:db_name :schema :table_name] -> #{:group_name} into a translatable string like:
  db_name.schema.table_name by group_name_1 and group_name 2."
  [blocked-by-group]
  (update-keys blocked-by-group (fn [[db-name schema table-name]]
                                  (if schema
                                    (str db-name "." schema "." table-name)
                                    (str db-name "." table-name)))))

(defn- preprocessed-or-saved-query
  "The preprocessed query of `card` without anyone's policies, or the query as saved when it can't be prepared, as with
  a SQL parameter that needs a value."
  [{query :dataset_query}]
  (try
    (qp.preprocess/preprocess query)
    (catch clojure.lang.ExceptionInfo _
      query)))

(defn- expanded-query
  "`{:query :as-person?}`: the preprocessed query of `card`, as the User with `user-id`, so that row and column security
  has rewritten it and the Tables its policies join in are part of it. When it can't be prepared for them, as with an
  attribute they lack, the query without policies still tells which Tables to explain, and `:as-person?` is false."
  [user-id card]
  (try
    {:query      (request/with-current-user user-id
                   (qp.preprocess/preprocess (:dataset_query card)))
     :as-person? true}
    (catch clojure.lang.ExceptionInfo _
      {:query      (preprocessed-or-saved-query card)
       :as-person? false})))

(defn- native-query?
  [query]
  (boolean (match/match-one query {:native &truthy} true)))

(defn- card-tables
  "The Tables the query of `card` reads for the User with `user-id`:
  `{:card :query :as-person? :native? :sql? :sandboxed? :database-id :table-ids}`. `:native?` is true when the query
  runs SQL for them, the SQL of their policies included, and `:sql?` only when the card's own query does. `:table-ids`
  are the Tables the query builder reads: when a policy brings in SQL, the card's own and those the person's policies
  join in. For `:as-person?`, see [[expanded-query]]."
  [user-id card]
  (let [{:keys [query as-person?]} (expanded-query user-id card)
        native?   (native-query? query)
        ;; preprocessed as the admin who asks, so none of the person's policies is part of it
        own-query (when native? (preprocessed-or-saved-query card))]
    {:card        card
     :query       query
     :as-person?  as-person?
     :native?     native?
     ;; the mark row and column security leaves on what it rewrites, which is also what makes results `is_sandboxed`
     :sandboxed?  (boolean (match/match-one query {:query-permissions/sandboxed-table &truthy} true))
     :sql?        (and native? (native-query? own-query))
     :database-id (:database_id card)
     ;; a SQL policy takes the Table it secures out of the person's query, so the card's own query names it
     :table-ids   (cond-> (set (lib/all-source-table-ids query))
                    native? (into (lib/all-source-table-ids own-query)))}))

(defn- sql-cards
  "The `{:card-id :name :db-id}` of the cards of `cards-tables`, as [[card-tables]] returns them, that are SQL ones."
  [cards-tables]
  (vec (for [{:keys [card sql? database-id]} cards-tables
             :when sql?]
         {:card-id (:id card) :name (:name card) :db-id database-id})))

(defn- check-table-permissions
  "Check table-level permissions for the Tables of a card's query.

  Arguments:
   - user-id: The ID of the user to check permissions for
   - card-tables: The Tables the card's query reads, as [[card-tables]] returns them
   - permissions-blocking: Map specifying which permission types to check for blocking
                           (e.g., {:perms/view-data :blocked} or {:perms/download-results :no})
   - permissions-granting: Map specifying which permission types should be considered as granting access
                            (e.g., {:perms/view-data :legacy-no-self-service} or {:perms/download-results :ten-thousand-rows})

   Returns a map of blocked tables by group in the format:
   {[db-name schema table-name] #{group-name-1 group-name-2}}"
  [user-id {:keys [native? database-id table-ids]} permissions-blocking permissions-granting]
  (->>
   (cond
     native?
     ;; native queries are blocked if _any_ table in the database is blocked (or limited for download perms)
     (permission-debug.db/blocked-tables-in-database user-id database-id
                                                     permissions-blocking permissions-granting)

     (seq table-ids)
     (permission-debug.db/blocked-tables-among user-id table-ids permissions-blocking permissions-granting)

     :else
     nil)
   (map (juxt (juxt :db_name :schema :table_name) :group_name))
   (reduce #(update %1 (first %2) set/union (set [(second %2)])) {})))

(defn- reason-table-ids
  "The Tables worth explaining for `card-tables`: every active Table of the Database for a SQL card, whose SQL isn't
  read to tell which it uses, else the ones the query builder reads."
  [{:keys [sql? database-id table-ids]}]
  (if sql?
    (set (permission-debug.db/active-table-ids-of-database database-id))
    table-ids))

(defn- segments
  "How the User's results are reshaped: sandboxed when preprocessing rewrote the query of `card-tables` with row and
  column security, impersonated and routed when `table-reasons` has such a policy in force."
  [{:keys [sandboxed?]} {:keys [impersonations routes]}]
  (cond-> #{}
    sandboxed?                              (conj "sandboxed")
    (some :enforced? impersonations)        (conj "impersonated")
    (some #(= "routed" (:status %)) routes) (conj "routed")))

(defn- decidable?
  "Whether what's set can say if the query of `card-tables` runs. Only a question outside the audit database that could
  be prepared as the person, uses no other saved question, model or metric of its own, runs no SQL, not even from a
  security rule, and reads no inactive Table gets a yes or no."
  [{{query :dataset_query} :card, :keys [as-person? native? database-id table-ids]}]
  (boolean
   (and as-person?
        ;; running one also takes access to the analytics Collection, which the Table permissions don't show
        (not= database-id audit/audit-db-id)
        (not native?)
        (let [{:keys [card metric]} (lib/all-referenced-entity-ids-recursive query)]
          (and (empty? card) (empty? metric)))
        (every? (set (permission-debug.db/active-table-ids-of-database database-id))
                table-ids))))

(defn- run-check
  "What's set about running `card` as the User with `user-id`: `{:tables :blocked-by-group :decision}`, with `:tables`
  as [[card-tables]] returns them."
  [user-id card]
  (let [tables           (card-tables user-id card)
        blocked-by-group (check-table-permissions user-id tables
                                                  {:perms/view-data :blocked}
                                                  {:perms/view-data :legacy-no-self-service})]
    {:tables           tables
     :blocked-by-group blocked-by-group
     :decision         (cond
                         (not (decidable? tables)) "undecided"
                         (seq blocked-by-group)    "denied"
                         :else                     "allow")}))

(defn- run-reasons
  "The reasons for running the queries of `cards-tables`, as [[card-tables]] returns them: one entry per Table any of
  them reads, and the SQL cards."
  [user-id cards-tables]
  (assoc (permission-debug.reasons/table-reasons user-id (into #{} (mapcat reason-table-ids) cards-tables))
         :sql-cards (sql-cards cards-tables)))

(mu/defmethod debug-permissions :card/query :- DebuggerSchema
  [{:keys [user-id model-id] :as debug-info} :- DebuggerArguments]
  (merge-permission-check
   (debug-permissions (assoc debug-info :action-type :card/read))
   (let [{:keys [tables blocked-by-group decision]} (run-check user-id (permission-debug.db/card model-id))
         reasons                                    (run-reasons user-id [tables])]
     {:decision    decision
      :segment     (segments tables reasons)
      :model-type  "card"
      :model-id    (str model-id)
      :reasons     reasons
      :message     [(case decision
                      "undecided" (tru "Whether the user can query this card can''t be decided yet")
                      "denied"    (tru "User does not have permission to query this card")
                      "allow"     (tru "User has permission to query this card"))]
      :data        (cond-> {}
                     (not-empty blocked-by-group) (assoc :blocked-tables (format-blocked blocked-by-group)))
      :suggestions {}})))

(defn- dashboard-card-check
  "[[run-check]] for a `card` on a Dashboard, with `:readable?`. Running it there read-checks the card too, so one the
  User can't read is denied, as its own `:card/query` answer says."
  [user-id card]
  (let [readable? (user-can-read? user-id card)]
    (cond-> (assoc (run-check user-id card) :readable? readable?)
      (not readable?) (assoc :decision "denied"))))

(defn- level-value
  "A level as [[perms/download-perms-level]] returns it, as a Download results value."
  [level]
  ;; `:full` is the answer without the feature that limits downloads
  (name (if (= :full level) :one-million-rows level)))

(defn- dashboard-downloads
  "What exporting the cards of `checks`, as [[dashboard-card-check]] returns them, gets the User with `user-id`:
  `:cards`, a `{:card-id :name :value :table-ids}` per card the query builder's rule covers, and `:databases`, a
  `{:db-id :cards :value :groups}` per Database of the SQL ones, `:cards` being their number. A card the User can't read
  exports nothing."
  [user-id checks]
  (let [exports (for [{:keys [tables readable?]} checks]
                  (assoc tables :value (if readable?
                                         (level-value (perms/download-perms-level (:query tables) user-id))
                                         "no")))
        {sql true, builder false} (group-by :sql? exports)]
    {:cards     (vec (for [{:keys [card value table-ids]} builder]
                       {:card-id (:id card), :name (:name card), :value value, :table-ids (vec (sort table-ids))}))
     :databases (vec (for [[database-id cards] (sort-by key (group-by :database-id sql))]
                       {:db-id  database-id
                        :cards  (count cards)
                        ;; the SQL rule gives every card of a Database they can read the same level
                        :value  (or (some #{"one-million-rows" "ten-thousand-rows"} (map :value cards)) "no")
                        :groups (permission-debug.reasons/sql-download-groups user-id database-id)}))}))

(mu/defmethod debug-permissions :dashboard/query :- DebuggerSchema
  [{:keys [user-id model-id] :as debug-info} :- DebuggerArguments]
  (merge-permission-check
   (debug-permissions (assoc debug-info :action-type :dashboard/read))
   (let [checks        (mapv #(dashboard-card-check user-id %) (permission-debug.db/dashboard-cards model-id))
         cards-tables  (map :tables checks)
         reasons       (run-reasons user-id cards-tables)
         decisions     (frequencies (map :decision checks))
         blocked-cards (get decisions "denied" 0)
         ;; no yes or no for the Dashboard while one of its cards has none
         decision      (cond
                         (decisions "undecided") "undecided"
                         (pos? blocked-cards)    "denied"
                         :else                   "allow")]
     {:decision    decision
      :segment     (segments {:sandboxed? (some :sandboxed? cards-tables)} reasons)
      :model-type  "dashboard"
      :model-id    (str model-id)
      :reasons     (assoc reasons :downloads (dashboard-downloads user-id checks))
      :message     [(case decision
                      "undecided" (tru "Whether the user can query this dashboard''s cards can''t be decided yet")
                      "denied"    (tru "User does not have permission to query every card on this dashboard")
                      "allow"     (tru "User has permission to query this dashboard''s cards"))]
      :data        {:cards-total (count checks) :cards-blocked blocked-cards}
      :suggestions {}})))

(defn- download-reason
  "What an export of the query of `card-tables` gets for the User with `user-id`, `level` being what
  [[perms/download-perms-level]] says: `{:kind :value}`, with `:kind` the SQL rule for a SQL card and the query
  builder's for any other. The SQL rule adds `:groups`, as [[permission-debug.reasons/sql-download-groups]] lists
  them."
  [user-id {:keys [sql? database-id]} level]
  (cond-> {:kind  (if sql? "sql" "query-builder")
           :value (level-value level)}
    sql? (assoc :groups (permission-debug.reasons/sql-download-groups user-id database-id))))

(mu/defmethod debug-permissions :card/download-data :- DebuggerSchema
  [{:keys [user-id model-id] :as debug-info} :- DebuggerArguments]
  (merge-permission-check
   (debug-permissions (assoc debug-info :action-type :card/query))
   (let [card             (permission-debug.db/card model-id)
         tables           (card-tables user-id card)
         limited-by-group (check-table-permissions user-id tables
                                                   {:perms/download-results :ten-thousand-rows}
                                                   {:perms/download-results :one-million-rows})
         blocked-by-group (check-table-permissions user-id tables
                                                   {:perms/download-results :no}
                                                   {:perms/download-results :ten-thousand-rows})
         level            (perms/download-perms-level (:query tables) user-id)
         ;; an export also refuses a Table with no download permission row, which the checks above can't see. When
         ;; the query is undecided only the export's own level may refuse, since the checks above can count Tables it
         ;; doesn't
         refused?         (or (= :no level)
                              (and (decidable? tables)
                                   (boolean (seq blocked-by-group))))]
     {:decision    (cond
                     refused?               "denied"
                     (seq limited-by-group) "limited"
                     :else "allow")
      :model-type  "card"
      :model-id    (str model-id)
      :reasons     {:download (download-reason user-id tables level)}
      :segment     #{}
      :message     [(cond
                      refused?               (tru "User does not have permission to download data from this card")
                      (seq limited-by-group) (tru "User has permission to download some data from this card")
                      :else (tru "User has permission to download data from this card"))]
      :data        (cond-> {}
                     (not-empty limited-by-group) (assoc :download-limited-tables (format-blocked limited-by-group))
                     (not-empty blocked-by-group) (assoc :download-no-tables (format-blocked blocked-by-group)))
      :suggestions {}})))
