(ns ^{:instrument/args true} metabase.explorations.db
  "Application database queries for the explorations module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions, hydration methods,
  and transactions."
  (:require
   [malli.util :as mut]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection :as collection]
   [metabase.explorations.schema :as explorations.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.queries.core :as queries]
   [metabase.revisions.sql :as revisions.sql]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

;;; ----------------------------------------------- Exploration -----------------------------------------------

(mu/defn next-thread-position-clause :- :any
  "The expression for the position after the last ExplorationThread of the Exploration with `exploration-id`, read
  through a derived table because MySQL refuses a subquery on the table it inserts into."
  [exploration-id :- ms/PositiveInt]
  ^:allow-subquery {:select [[[:+ [:coalesce [:max :last.position] 0] 1]]]
                    :from   [[^:allow-subquery {:select [:position]
                                                :from   [(t2/table-name :model/ExplorationThread)]
                                                :where  [:= :exploration_id exploration-id]}
                              :last]]})

(mu/defn exploration
  "The Exploration with `exploration-id`, or nil."
  [exploration-id :- ms/PositiveInt]
  (t2/select-one :model/Exploration :id exploration-id))

(defn- my-explorations-query
  "The query for the Explorations `user-id` created or edited, ordered by that user's most-recent
  touch (descending). \"Touch\" is the union of three streams, all attributed to the user:

    1. the user's `Exploration` revisions (metadata / structure edits),
    2. the user's `Document` revisions for the exploration's Summary document
       (mapped back via `document.exploration_id`),
    3. `exploration.created_at` for explorations the user created — creation is a touch, and
       `created_at` stays reliable even after the creation revision ages out of the
       `revision/max-revisions` cap.

  An exploration appears iff the user produced at least one touch, and `archived`/unreadable ones
  are excluded — so the `COUNT(*) OVER ()` total matches what the caller sees.
  `current_user_last_touched_at` is non-null on every row. `limit`/`offset` are appended only when
  paged."
  [user-id limit offset]
  (let [my-touches ^:allow-subquery
        {:union-all
         [^:allow-subquery
          {:select [[:model_id :eid] [:timestamp :ts]]
           :from   [(t2/table-name :model/Revision)]
           :where  [:and [:= :model "Exploration"] [:= :user_id user-id]]}
          ^:allow-subquery
          {:select [[:d.exploration_id :eid] [:dr.timestamp :ts]]
           :from   [[(t2/table-name :model/Revision) :dr]]
           :join   [[(t2/table-name :model/Document) :d] [:= :d.id :dr.model_id]]
           :where  [:and
                    [:= :dr.model "Document"]
                    [:= :dr.user_id user-id]
                    [:not= :d.exploration_id nil]]}
          ^:allow-subquery
          {:select [[:id :eid] [:created_at :ts]]
           :from   [(t2/table-name :model/Exploration)]
           :where  [:= :creator_id user-id]}]}
        ;; MAX rather than GREATEST — the latter's NULL semantics differ across app DBs. And
        ;; `my-touches` is a derived table here rather than a sibling CTE: a second `:with` binding
        ;; that selects from the first silently returns no rows under our HoneySQL/H2 stack.
        agg        ^:allow-subquery
        {:select   [:eid [[:max :ts] :max_ts]]
         :from     [[my-touches :my_touches]]
         :group-by [:eid]}]
    (cond-> {:select   [(u/qualified-key (t2/table-name :model/Exploration) :*)
                        [:agg.max_ts :current_user_last_touched_at]
                        [[:over [[:count :*] ^:allow-subquery {}]] :total_count]]
             :from     [(t2/table-name :model/Exploration)]
             :join     [[agg :agg] [:= :agg.eid (u/qualified-key (t2/table-name :model/Exploration) :id)]]
             :where    [:and
                        [:= (u/qualified-key (t2/table-name :model/Exploration) :archived) false]
                        (perms/visible-collections-filter-clause (u/qualified-key (t2/table-name :model/Exploration) :collection_id) (api/current-user-info) {:root-namespace nil})]
             :order-by [[:current_user_last_touched_at :desc] [(u/qualified-key (t2/table-name :model/Exploration) :id) :desc]]}
      limit  (assoc :limit limit)
      offset (assoc :offset offset))))

(mu/defn my-explorations
  "The Explorations `user-id` created or edited, most-recently-touched first, each carrying
  `:current_user_last_touched_at` and a `:total_count` window column; paginated by `limit`/`offset`."
  [user-id :- ::lib.schema.id/user
   limit   :- [:maybe ms/PositiveInt]
   offset  :- [:maybe ms/IntGreaterThanOrEqualToZero]]
  (t2/select :model/Exploration (h2x/assert-map-or-nil! (my-explorations-query user-id limit offset))))

(mu/defn exploration-creator-id-for-thread
  "The creator of the Exploration owning the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-one-fn :creator_id :model/Exploration
                    {:join  [(t2/table-name :model/ExplorationThread) [:= (u/qualified-key (t2/table-name :model/ExplorationThread) :exploration_id) (u/qualified-key (t2/table-name :model/Exploration) :id)]]
                     :where [:= (u/qualified-key (t2/table-name :model/ExplorationThread) :id) thread-id]}))

;;; ------------------------------------------------- Threads -------------------------------------------------

(mu/defn thread
  "The ExplorationThread with `thread-id`, or nil."
  [thread-id :- ms/PositiveInt]
  (t2/select-one :model/ExplorationThread :id thread-id))

(mu/defn rows
  "The rows of `model` with the ids `ids`."
  [model :- :keyword
   ids   :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select model :id [:in %]) ids))

(mu/defn thread-terminal-state
  "The ID, cancel time, and completion time of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-one [:model/ExplorationThread :id :canceled_at :completed_at] :id thread-id))

(mu/defn thread-planning-state
  "The ID, cancel time, and analysis start time of the ExplorationThread with `thread-id`, or nil."
  [thread-id :- ms/PositiveInt]
  (t2/select-one [:model/ExplorationThread :id :canceled_at :analysis_started_at] :id thread-id))

(mu/defn thread-exploration-id
  "The Exploration ID of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-one-fn :exploration_id :model/ExplorationThread :id thread-id))

(mu/defn thread-prompt
  "The prompt of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-one-fn :prompt :model/ExplorationThread :id thread-id))

(mu/defn thread-transcript
  "The query-plan transcript of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-one-fn :query_plan_transcript :model/ExplorationThread :id thread-id))

(mu/defn thread-in-exploration?
  "Whether the ExplorationThread with `thread-id` belongs to the Exploration with `exploration-id`."
  [thread-id      :- ms/PositiveInt
   exploration-id :- ms/PositiveInt]
  (t2/exists? :model/ExplorationThread :id thread-id :exploration_id exploration-id))

(mu/defn thread-canceled?
  "Whether the ExplorationThread with `thread-id` has been canceled."
  [thread-id :- ms/PositiveInt]
  (t2/exists? :model/ExplorationThread :id thread-id :canceled_at [:not= nil]))

(mu/defn threads-for-explorations
  "The ExplorationThreads of the Explorations with `exploration-ids`, in position order."
  [exploration-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by (juxt :position :id)
                (mdb/select-batched #(t2/select :model/ExplorationThread
                                                :exploration_id [:in %]
                                                {:order-by [[:position :asc] [:id :asc]]})
                                    exploration-ids))))

(mu/defn thread-ids-for-exploration
  "The IDs of the ExplorationThreads of the Exploration with `exploration-id`."
  [exploration-id :- ms/PositiveInt]
  (t2/select-pks-set :model/ExplorationThread :exploration_id exploration-id))

(mu/defn thread-ids-by-exploration-id
  "A map of each of `exploration-ids` that has threads to the set of the ids of its ExplorationThreads."
  [exploration-ids :- [:set ms/PositiveInt]]
  (reduce (fn [m {:keys [id exploration_id]}] (update m exploration_id (fnil conj #{}) id))
          {}
          (mdb/select-batched #(t2/select [:model/ExplorationThread :id :exploration_id] :exploration_id [:in %])
                              exploration-ids)))

(mu/defn exploration-ids-by-document-id
  "A map of the id of each Document with `document-ids` to its Exploration id, nil for one outside an Exploration."
  [document-ids :- [:sequential ms/PositiveInt]]
  (into {}
        (map (juxt :id :exploration_id))
        (mdb/select-batched #(t2/select [:model/Document :id :exploration_id] :id [:in %]) document-ids)))

(mu/defn lens-stamped-threads
  "The ExplorationThreads among `thread-ids` that carry a data-access token, with what the content gate reads."
  [thread-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/ExplorationThread :id :data_access_token :resolved_source_ids]
                                  :id [:in %]
                                  :data_access_token [:not= nil])
                      thread-ids))

(mu/defn lock-thread
  "The `:id` row of the ExplorationThread with `thread-id`, locked for update."
  [thread-id :- ms/PositiveInt]
  (t2/query {:select [:id]
             :from   [(t2/table-name :model/ExplorationThread)]
             :where  [:= :id thread-id]
             :for    [:update]}))

(mu/defn cancel-thread!
  "Mark the uncompleted ExplorationThread with `thread-id` canceled and completed at `now`, returning the number of
  rows updated."
  [thread-id :- ms/PositiveInt
   now       :- ms/TemporalInstant]
  (t2/update! :model/ExplorationThread
              :id           thread-id
              :completed_at nil
              {:canceled_at  now
               :completed_at now}))

(mu/defn reset-terminal-thread!
  "Reset the terminal ExplorationThread with `thread-id` to freshly started at `started-at`, if no query of it is
  still running. Returns the number of rows updated."
  [thread-id  :- ms/PositiveInt
   started-at :- ms/TemporalInstant]
  (t2/query-one {:update (t2/table-name :model/ExplorationThread)
                 :set    {:started_at            started-at
                          :query_plan_started_at nil
                          :query_plan_transcript nil
                          :analysis_started_at   nil
                          :completed_at          nil
                          :canceled_at           nil}
                 :where  [:and
                          [:= :id thread-id]
                          [:not= :completed_at nil]
                          [:not-exists ^:allow-subquery {:select [1]
                                                         :from   [(t2/table-name :model/ExplorationQuery)]
                                                         :where  [:and
                                                                  [:= :exploration_thread_id thread-id]
                                                                  [:= :status "running"]]}]]}))

(mu/defn claim-thread-analysis!
  "Stamp the analysis start and completion of the ExplorationThread with `thread-id` at `now` if it has not been
  claimed, canceled, or left with pending queries. Returns the number of rows updated."
  [thread-id :- ms/PositiveInt
   now       :- ms/TemporalInstant]
  (t2/query-one {:update (t2/table-name :model/ExplorationThread)
                 :set    {:analysis_started_at now
                          :completed_at        now}
                 :where  [:and
                          [:= :id thread-id]
                          [:= :analysis_started_at nil]
                          [:= :canceled_at nil]
                          [:not-exists ^:allow-subquery {:select [1]
                                                         :from   [(t2/table-name :model/ExplorationQuery)]
                                                         :where  [:and
                                                                  [:= :exploration_thread_id thread-id]
                                                                  [:= :status "pending"]]}]]}))

;;; ------------------------------------------------- Blocks -------------------------------------------------

(mu/defn block
  "The ExplorationBlock with `block-id`, or nil."
  [block-id :- ms/PositiveInt]
  (t2/select-one :model/ExplorationBlock :id block-id))

(mu/defn block-metrics
  "The metric selections of the ExplorationBlock with `block-id`."
  [block-id :- ms/PositiveInt]
  (t2/select-one-fn :metrics :model/ExplorationBlock :id block-id))

(mu/defn block-for-page
  "The ExplorationBlock owning the ExplorationPage with `page-id`, or nil."
  [page-id :- ms/PositiveInt]
  (t2/select-one :model/ExplorationBlock
                 {:select [(u/qualified-key (t2/table-name :model/ExplorationBlock) :*)]
                  :join   [[(t2/table-name :model/ExplorationPage) :p] [:= :p.exploration_block_id (u/qualified-key (t2/table-name :model/ExplorationBlock) :id)]]
                  :where  [:= :p.id page-id]}))

(mu/defn blocks-for-thread
  "The ExplorationBlocks of the ExplorationThread with `thread-id`, in position order."
  [thread-id :- ms/PositiveInt]
  (t2/select :model/ExplorationBlock :exploration_thread_id thread-id {:order-by [[:position :asc] [:id :asc]]}))

(mu/defn blocks-for-threads
  "The ExplorationBlocks of the ExplorationThreads with `thread-ids`, in position order."
  [thread-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by (juxt :position :id)
                (mdb/select-batched #(t2/select :model/ExplorationBlock
                                                :exploration_thread_id [:in %]
                                                {:order-by [[:position :asc] [:id :asc]]})
                                    thread-ids))))

(mu/defn block-metrics-for-threads-newest-first
  "The thread ID and metric selections of the ExplorationBlocks of the ExplorationThreads with `thread-ids`, in
  reverse position order."
  [thread-ids :- [:sequential ms/PositiveInt]]
  (->> (mdb/select-batched #(t2/select [:model/ExplorationBlock :exploration_thread_id :metrics :position :id]
                                       :exploration_thread_id [:in %]
                                       {:order-by [[:position :desc] [:id :desc]]})
                           thread-ids)
       (sort-by (juxt :position :id) #(compare %2 %1))
       (mapv #(dissoc % :position :id))))

(mu/defn block-ids-for-thread
  "The IDs of the ExplorationBlocks of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-pks-vec :model/ExplorationBlock :exploration_thread_id thread-id))

(mu/defn insert-blocks!
  "Insert the ExplorationBlock `rows` and return the new instances."
  [rows :- [:sequential ::explorations.schema/exploration-block.create]]
  (mdb/insert-returning-instances! :model/ExplorationBlock rows))

;;; -------------------------------------------------- Pages --------------------------------------------------

(mu/defn page
  "The ExplorationPage with `page-id`, or nil."
  [page-id :- ms/PositiveInt]
  (t2/select-one :model/ExplorationPage :id page-id))

(mu/defn pages-by-ids
  "The ExplorationPages with `page-ids`."
  [page-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/ExplorationPage :id [:in %]) page-ids))

(mu/defn page-block-id-row
  "The `:exploration_block_id` row of the ExplorationPage with `page-id`, or nil."
  [page-id :- ms/PositiveInt]
  (t2/select-one [:model/ExplorationPage :exploration_block_id] :id page-id))

(mu/defn page-block-id
  "The block ID of the ExplorationPage with `page-id`."
  [page-id :- ms/PositiveInt]
  (t2/select-one-fn :exploration_block_id :model/ExplorationPage :id page-id))

(mu/defn pages-for-blocks
  "The ExplorationPages of the ExplorationBlocks with `block-ids`."
  [block-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/ExplorationPage :exploration_block_id [:in %]) block-ids))

(mu/defn page-ids-for-blocks
  "The IDs of the ExplorationPages of the ExplorationBlocks with `block-ids`."
  [block-ids :- [:sequential ms/PositiveInt]]
  (not-empty (mdb/select-batched #(t2/select-pks-vec :model/ExplorationPage :exploration_block_id [:in %]) block-ids)))

(mu/defn starred-page-ids
  "The IDs of the starred ExplorationPages among `page-ids`."
  [page-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-set #(t2/select-pks-set :model/ExplorationPage :id [:in %] :starred true) page-ids))

(mu/defn page-thread-ids
  "Rows of ExplorationPage `:id` and the `:thread_id` of its block, for the ExplorationThreads with `thread-ids`."
  [thread-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/query {:select [[:p.id :id] [:b.exploration_thread_id :thread_id]]
                                  :from   [[(t2/table-name :model/ExplorationPage) :p]]
                                  :join   [[(t2/table-name :model/ExplorationBlock) :b] [:= :b.id :p.exploration_block_id]]
                                  :where  [:in :b.exploration_thread_id %]})
                      thread-ids))

(mu/defn page-dimension-ids :- [:maybe [:set :string]]
  "The dimension ids of the ExplorationPages of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-set #(t2/select-fn-set :dimension_id [:model/ExplorationPage :dimension_id] :card_id [:in %])
                          card-ids))

;;; ------------------------------------------------- Queries -------------------------------------------------

(mu/defn query-dimension-ids :- [:maybe [:set :string]]
  "The dimension ids of the ExplorationQueries of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-set #(t2/select-fn-set :dimension_id [:model/ExplorationQuery :dimension_id] :card_id [:in %])
                          card-ids))

(mu/defn query
  "The ExplorationQuery with `query-id`, or nil."
  [query-id :- ms/PositiveInt]
  (t2/select-one :model/ExplorationQuery :id query-id))

(mu/defn queries-by-id :- [:map-of ms/PositiveInt (ms/InstanceOf :model/ExplorationQuery)]
  "The ExplorationQueries with `query-ids`, by id."
  [query-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/ExplorationQuery :id [:in %]) query-ids))

(mu/defn query-thread-id-row
  "The `:exploration_thread_id` row of the ExplorationQuery with `query-id`, or nil."
  [query-id :- ms/PositiveInt]
  (t2/select-one [:model/ExplorationQuery :exploration_thread_id] :id query-id))

(mu/defn query-thread-id
  "The thread ID of the ExplorationQuery with `query-id`."
  [query-id :- ms/PositiveInt]
  (t2/select-one-fn :exploration_thread_id :model/ExplorationQuery :id query-id))

(mu/defn finished-query-thread-id
  "The thread ID of the ExplorationQuery with `query-id` if it has finished, or nil."
  [query-id :- ms/PositiveInt]
  (t2/select-one-fn :exploration_thread_id :model/ExplorationQuery
                    :id query-id :status [:in ["done" "error" "canceled"]]))

(mu/defn runnable-query
  "The pending ExplorationQuery with `query-id` on an uncanceled thread, or nil."
  [query-id :- ms/PositiveInt]
  (t2/select-one :model/ExplorationQuery
                 {:select [:eq.*]
                  :from   [[(t2/table-name :model/ExplorationQuery) :eq]]
                  :join   [[(t2/table-name :model/ExplorationThread) :et] [:= :et.id :eq.exploration_thread_id]]
                  :where  [:and
                           [:= :eq.id query-id]
                           [:= :eq.status "pending"]
                           [:= :et.canceled_at nil]]}))

(mu/defn queries-for-threads
  "The ExplorationQueries of the ExplorationThreads with `thread-ids`, in position order."
  [thread-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by (juxt :position :id)
                (mdb/select-batched #(t2/select :model/ExplorationQuery
                                                :exploration_thread_id [:in %]
                                                {:order-by [[:position :asc] [:id :asc]]})
                                    thread-ids))))

(mu/defn lens-stamped-queries
  "The ExplorationQueries with a query on the ExplorationThreads with `thread-ids`, with what the content gate reads,
  in ID order."
  [thread-ids :- [:set ms/PositiveInt]]
  (vec (sort-by :id
                (mdb/select-batched #(t2/select [:model/ExplorationQuery :id :exploration_thread_id :database_id :dataset_query :data_access_token
                                                 :resolved_source_ids]
                                                :exploration_thread_id [:in %]
                                                :dataset_query [:not= nil]
                                                {:order-by [[:id :asc]]})
                                    thread-ids))))

(mu/defn thread-has-queries?
  "Whether the ExplorationThread with `thread-id` has any ExplorationQuery."
  [thread-id :- ms/PositiveInt]
  (t2/exists? :model/ExplorationQuery :exploration_thread_id thread-id))

(mu/defn query-count-in-exploration
  "The number of ExplorationQueries among `query-ids` belonging to the Exploration with `exploration-id`."
  [exploration-id :- ms/PositiveInt
   query-ids      :- [:sequential ms/PositiveInt]]
  (transduce (map #(t2/count :model/ExplorationQuery
                             {:where [:and
                                      [:in :id %]
                                      [:in :exploration_thread_id
                                       ^:allow-subquery {:select [:id]
                                                         :from   [(t2/table-name :model/ExplorationThread)]
                                                         :where  [:= :exploration_id exploration-id]}]]}))
             +
             0
             (mdb/select-partitions query-ids)))

(mu/defn pending-query-count
  "The number of pending ExplorationQueries."
  []
  (t2/count :model/ExplorationQuery :status "pending"))

(mu/defn oldest-pending-query-created-at
  "The creation time of the oldest pending ExplorationQuery, or nil."
  []
  (t2/select-one-fn :created_at :model/ExplorationQuery
                    {:where    [:= :status "pending"]
                     :order-by [[:created_at :asc]]
                     :limit    1}))

(mu/defn pending-query-ids-for-thread
  "The IDs of the pending ExplorationQueries of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/select-pks-vec :model/ExplorationQuery :exploration_thread_id thread-id :status "pending"))

(mu/defn lock-pending-query-ids-for-thread
  "The ids of the pending ExplorationQueries of the ExplorationThread with `thread-id`, locked for
  update (`SKIP LOCKED` outside H2, whose single-worker model neither needs nor supports it)."
  [thread-id :- ms/PositiveInt]
  (map :id (t2/query (cond-> {:select [:id]
                              :from   [(t2/table-name :model/ExplorationQuery)]
                              :where  [:and
                                       [:= :exploration_thread_id thread-id]
                                       [:= :status "pending"]]}
                       (not= :h2 (mdb/db-type)) (assoc :for [:update :skip-locked])))))

(mu/defn page-ids-with-queries
  "The subset of `page-ids` that some ExplorationQuery points at."
  [page-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-set #(t2/select-fn-set :page_id :model/ExplorationQuery :page_id [:in %]) page-ids))

(mu/defn update-queries!
  "Apply `changes` to the ExplorationQueries with `query-ids`, returning the number updated."
  [query-ids :- [:sequential ms/PositiveInt]
   changes   :- [:and
                 (mut/select-keys ::explorations.schema/exploration-query
                                  [:dataset_query :name :data_access_token :resolved_source_ids
                                   :status :started_at :finished_at])
                 ::explorations.schema/exploration-query.update.stamped-together]]
  (mdb/sum-batched mdb/update-partition-size #(t2/update! :model/ExplorationQuery :id [:in %] changes) query-ids))

(mu/defn fail-pending-query!
  "Mark the pending ExplorationQuery with `query-id` as errored with `message` at `finished-at`, returning the number
  of rows updated."
  [query-id    :- ms/PositiveInt
   message     :- :string
   finished-at :- ms/TemporalInstant]
  (t2/update! :model/ExplorationQuery
              {:id query-id, :status "pending"}
              {:status        "error"
               :error_message message
               :finished_at   finished-at}))

(mu/defn cancel-pending-queries-for-thread!
  "Mark the pending ExplorationQueries of the ExplorationThread with `thread-id` canceled."
  [thread-id :- ms/PositiveInt]
  (t2/update! :model/ExplorationQuery
              {:exploration_thread_id thread-id, :status "pending"}
              {:status "canceled"}))

(mu/defn cancel-queries!
  "Mark the ExplorationQueries with `query-ids` canceled, returning the affected-row count in a one-element vector."
  [query-ids :- [:sequential ms/PositiveInt]]
  [(mdb/sum-batched mdb/update-partition-size #(first (t2/query {:update (t2/table-name :model/ExplorationQuery)
                                                                 :set    {:status "canceled"}
                                                                 :where  [:in :id %]})) query-ids)])

(mu/defn delete-queries-for-thread!
  "Delete the ExplorationQueries of the ExplorationThread with `thread-id`."
  [thread-id :- ms/PositiveInt]
  (t2/delete! :model/ExplorationQuery :exploration_thread_id thread-id))

;;; ---------------------------------------------- Query results ----------------------------------------------

(mu/defn query-results-by-query-id :- [:map-of ms/PositiveInt (ms/InstanceOf :model/ExplorationQueryResult)]
  "The ExplorationQueryResults of the ExplorationQueries with `query-ids`, by query id."
  [query-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-fn->fn :exploration_query_id identity :model/ExplorationQueryResult
                                             :exploration_query_id [:in %])
                          query-ids))

(mu/defn query-result-stored-result-id
  "The stored result ID of the ExplorationQueryResult of the ExplorationQuery with `query-id`."
  [query-id :- ms/PositiveInt]
  (t2/select-one-fn :stored_result_id :model/ExplorationQueryResult :exploration_query_id query-id))

(mu/defn query-result-exists?
  "Whether the ExplorationQuery with `query-id` has an ExplorationQueryResult."
  [query-id :- ms/PositiveInt]
  (t2/exists? :model/ExplorationQueryResult :exploration_query_id query-id))

(mu/defn query-result-scores
  "The query ID and `score-column` of the ExplorationQueryResults of the ExplorationQueries with `query-ids`."
  [score-column :- :keyword
   query-ids    :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/ExplorationQueryResult :exploration_query_id score-column]
                                  :exploration_query_id [:in %])
                      query-ids))

(mu/defn query-result-row-counts
  "The query ID and stored row count of the ExplorationQueryResults of the ExplorationQueries with `query-ids`."
  [query-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/ExplorationQueryResult
                                   (u/qualified-key (t2/table-name :model/ExplorationQueryResult) :exploration_query_id)
                                   [:sr.row_count :row_count]]
                                  {:join  [[(t2/table-name :model/StoredResult) :sr]
                                           [:= :sr.id (u/qualified-key (t2/table-name :model/ExplorationQueryResult) :stored_result_id)]]
                                   :where [:in (u/qualified-key (t2/table-name :model/ExplorationQueryResult) :exploration_query_id) %]})
                      query-ids))

(mu/defn insert-query-results!
  "Insert the ExplorationQueryResult `rows` and return the new instances."
  [rows :- [:sequential ::explorations.schema/exploration-query-result.create]]
  (mdb/insert-returning-instances! :model/ExplorationQueryResult rows))

;;; ---------------------------------------------- Stored results ----------------------------------------------

(mu/defn stored-result
  "The StoredResult with `stored-result-id`, or nil."
  [stored-result-id :- ms/PositiveInt]
  (t2/select-one :model/StoredResult :id stored-result-id))

(mu/defn stored-results-by-id :- [:map-of ms/PositiveInt (ms/InstanceOf :model/StoredResult)]
  "The StoredResults with `stored-result-ids`, by id."
  [stored-result-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/StoredResult :id [:in %]) stored-result-ids))

(mu/defn orphaned-stored-result-ids
  "Up to `limit` `:id` rows of the StoredResults created before `created-before` that no ExplorationQueryResult or
  Card embed reaches, in ID order."
  [created-before :- ms/TemporalInstant
   limit          :- ms/PositiveInt]
  (t2/query {:select   [:sr.id]
             :from     [[(t2/table-name :model/StoredResult) :sr]]
             :where    [:and
                        [:not [:exists ^:allow-subquery {:select [1]
                                                         :from   [[(t2/table-name :model/ExplorationQueryResult) :eqr]]
                                                         :where  [:= :eqr.stored_result_id :sr.id]}]]
                        [:not [:exists ^:allow-subquery {:select [1]
                                                         :from   [[(t2/table-name :model/StoredResultUse) :sru]]
                                                         :where  [:and
                                                                  [:= :sru.stored_result_id :sr.id]
                                                                  [:not= :sru.card_id nil]]}]]
                        [:< :sr.created_at created-before]]
             :order-by [[:sr.id :asc]]
             :limit    limit}))

;;; ------------------------------------------------ Timelines ------------------------------------------------

(mu/defn timelines
  "The Timelines with `timeline-ids`."
  [timeline-ids :- [:set ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/Timeline :id [:in %]) timeline-ids))

(mu/defn thread-timelines-for-threads
  "The ExplorationThreadTimelines of the ExplorationThreads with `thread-ids`, in position order."
  [thread-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by (juxt :position :id)
                (mdb/select-batched #(t2/select :model/ExplorationThreadTimeline
                                                :exploration_thread_id [:in %]
                                                {:order-by [[:position :asc] [:id :asc]]})
                                    thread-ids))))

(mu/defn thread-timeline-ids
  "The Timeline IDs selected on the ExplorationThread with `thread-id`, in position order."
  [thread-id :- ms/PositiveInt]
  (t2/select-fn-vec :timeline_id :model/ExplorationThreadTimeline
                    :exploration_thread_id thread-id
                    {:order-by [[:position :asc] [:id :asc]]}))

(mu/defn thread-timeline-names
  "The `:name` rows of the Timelines selected on the ExplorationThread with `thread-id`, in position order."
  [thread-id :- ms/PositiveInt]
  (t2/query {:select    [[:t.name :name]]
             :from      [[(t2/table-name :model/ExplorationThreadTimeline) :ett]]
             :left-join [[(t2/table-name :model/Timeline) :t] [:= :t.id :ett.timeline_id]]
             :where     [:= :ett.exploration_thread_id thread-id]
             :order-by  [[:ett.position :asc]]}))

(mu/defn thread-timeline-event-rows
  "The Timelines selected on the ExplorationThread with `thread-id` joined to their unarchived events, ordered by
  position and event timestamp."
  [thread-id :- ms/PositiveInt]
  (t2/query {:select    [[:t.id :timeline_id]
                         [:t.name :timeline_name]
                         [:t.description :timeline_description]
                         [:te.id :event_id]
                         [:te.name :event_name]
                         [:te.description :event_description]
                         [:te.timestamp :event_timestamp]
                         [:te.icon :event_icon]
                         [:ett.position :position]]
             :from      [[(t2/table-name :model/ExplorationThreadTimeline) :ett]]
             :join      [[(t2/table-name :model/Timeline) :t] [:= :t.id :ett.timeline_id]]
             :left-join [[(t2/table-name :model/TimelineEvent) :te] [:and
                                                                     [:= :te.timeline_id :t.id]
                                                                     [:= :te.archived false]]]
             :where     [:= :ett.exploration_thread_id thread-id]
             :order-by  [[:ett.position :asc] [:te.timestamp :asc]]}))

(mu/defn insert-thread-timelines!
  "Insert the ExplorationThreadTimeline `rows` and return the new instances."
  [rows :- [:sequential ::explorations.schema/exploration-thread-timeline.create]]
  (mdb/insert-returning-instances! :model/ExplorationThreadTimeline rows))

;;; ------------------------------------------------ Documents ------------------------------------------------

(mu/defn summary-document-columns
  "The wire-shape columns of the Document with `document-id`, or nil."
  [document-id :- ms/PositiveInt]
  (t2/select-one [:model/Document
                  :id :name :exploration_id :creator_id :content_type
                  :created_at :updated_at :archived :is_placeholder]
                 :id document-id))

(mu/defn summary-documents-for-explorations
  "The wire-shape columns of the Summary Documents of the Explorations with `exploration-ids`, oldest first."
  [exploration-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by (juxt :created_at :id)
                (mdb/select-batched #(t2/select [:model/Document
                                                 :id :name :exploration_id :creator_id :content_type
                                                 :created_at :updated_at :archived :is_placeholder]
                                                :exploration_id [:in %]
                                                {:order-by [[:created_at :asc] [:id :asc]]})
                                    exploration-ids))))

(mu/defn unarchived-summary-document
  "The unarchived Summary Document of the Exploration with `exploration-id`, or nil."
  [exploration-id :- ms/PositiveInt]
  (t2/select-one :model/Document :exploration_id exploration-id :archived false))

(defn- summary-document-conditions
  "The conditions of the Summary Documents of an Exploration that an archive of it, when `archive?`, or a restore of it
  archives or restores along with it."
  [archive?]
  (if archive?
    [:archived false]
    [:archived true :archived_directly false]))

(mu/defn summary-documents-following-explorations
  "The Summary Documents of the Explorations with `exploration-ids` that an archive of them, when `archive?`, or a
  restore of them archives or restores along with them."
  [exploration-ids :- [:sequential ms/PositiveInt]
   archive?        :- :boolean]
  (mdb/select-batched #(apply t2/select :model/Document :exploration_id [:in %] (summary-document-conditions archive?)) exploration-ids))

(mu/defn summary-document-ids
  "The ids of the Summary Documents of the Exploration with `exploration-id`."
  [exploration-id :- ms/PositiveInt]
  (t2/select-pks-vec :model/Document :exploration_id exploration-id))

;;; ------------------------------------------------ Other models ------------------------------------------------

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn cards-by-ids
  "The Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select :model/Card :id [:in %]) card-ids))

(mu/defn card-names
  "The ID and name of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select [:model/Card :id :name] :id [:in %]) card-ids))

(mu/defn card-description
  "The description of the Card with `card-id`."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one-fn :description :model/Card :id card-id))

(mu/defn card-presentation
  "The name, description, display, and visualization settings of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one [:model/Card :name :description :display :visualization_settings] :id card-id))

(mu/defn card-queries
  "The query-relevant columns of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (queries/cards-queries-info card-ids :include [:database_id]))

(mu/defn metric-cards-by-id
  "A map of ID to the planner columns of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (u/index-by :id (queries/cards-queries-info card-ids :include [:name :description :database_id :curated_dimensions])))

(mu/defn metric-card-ids
  "The `:id`s of the Cards visible to the current user as metrics, restricted to `metric-ids` when
  non-empty, with those in `library-collection-ids` sorted first and then alphabetically by name."
  [metric-ids             :- [:maybe [:sequential ::lib.schema.id/metric]]
   library-collection-ids :- [:maybe [:set ::lib.schema.id/collection]]]
  (t2/select [:model/Card :id]
             {:where    (cond-> (queries/visible-metric-cards-where-clause)
                          (seq metric-ids) (as-> where [:and where [:in :id (vec metric-ids)]]))
              :order-by [[[:case
                           [:in :collection_id (if (seq library-collection-ids) library-collection-ids [-1])] 0
                           :else 1] :asc]
                         [:name :asc]]}))

;;; Columns we actually need from `Card` for the two functions below. We deliberately avoid pulling the full row
;;; (which includes large blobs like `:result_metadata`, `:visualization_settings`, `:parameter_mappings`, etc.) so
;;; the response stays small and JSON encoding is fast.
(def ^:private exploration-card-columns
  [:id :name :description :collection_id :database_id :table_id :type :entity_id
   :card_schema :dataset_query :result_metadata])

(mu/defn metric-cards-for-explorations
  "The exploration-relevant columns of the metric Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select (into [:model/Card] exploration-card-columns) :id [:in %] :type "metric") card-ids))

(mu/defn library-metrics-root-collection
  "The ID and location of the library metrics Collection of `type`, or nil."
  [type :- :string]
  (t2/select-one [:model/Collection :id :location] :type type))

(mu/defn segment-names
  "A map of ID to name for the Segments with `segment-ids`."
  [segment-ids :- [:set ::lib.schema.id/segment]]
  (mdb/select-batched-map #(t2/select-pk->fn :name [:model/Segment :id :name] :id [:in %]) segment-ids))

(mu/defn segment-name
  "The name of the Segment with `segment-id`."
  [segment-id :- ::lib.schema.id/segment]
  (t2/select-one-fn :name :model/Segment :id segment-id))

(mu/defn user-summaries-by-id
  "A map of ID to the ID, email, and names of the Users with `user-ids`."
  [user-ids :- [:sequential ::lib.schema.id/user]]
  (mdb/select-batched-map #(t2/select-pk->fn identity [:model/User :id :email :first_name :last_name] :id [:in %]) user-ids))

(mu/defn live-comment-targets
  "The child target IDs of the live exploration Comments anchored to one of `child-target-ids`."
  [child-target-ids :- [:sequential :string]]
  (mdb/select-batched-set #(t2/select-fn-set :child_target_id :model/Comment
                                             :target_type     "exploration"
                                             :child_target_id [:in %]
                                             :deleted_at      nil) child-target-ids))

(defn- exploration-recent-edits-subquery
  "The latest edit of each exploration listed under `collection`, taking the newest of the revisions of the Exploration
  itself and of its Summary Document, whose edits \"Last edited\" must reflect."
  [collection]
  (let [listed? (fn [alias]
                  (if (collection/is-trash? collection)
                    [:= (keyword (str alias ".archived_directly")) true]
                    [:= (keyword (str alias ".collection_id")) (:id collection)]))]
    ^:allow-subquery
    {:select [:exploration_id
              :timestamp
              :user_id
              [[:over [[:row_number] ^:allow-subquery {:partition-by [:exploration_id]
                                                       :order-by     [[:timestamp :desc]]}]] :rn]]
     :from   [[^:allow-subquery {:union-all
                                 [^:allow-subquery
                                  {:select [[:e.id        :exploration_id]
                                            [:r.timestamp :timestamp]
                                            [:r.user_id   :user_id]]
                                   :from   [[(t2/table-name :model/Exploration) :e]]
                                   :join   [[(t2/table-name :model/Revision) :r] [:and
                                                                                  [:= :r.model_id :e.id]
                                                                                  [:= :r.model [:literal "Exploration"]]
                                                                                  (revisions.sql/newest-revision-clause :r "Exploration" :e.id)]]
                                   :where  (listed? "e")}
                                  ^:allow-subquery
                                  {:select [[:d.exploration_id :exploration_id]
                                            [:r.timestamp      :timestamp]
                                            [:r.user_id        :user_id]]
                                   :from   [[(t2/table-name :model/Document) :d]]
                                   :join   [[(t2/table-name :model/Exploration) :e] [:= :e.id :d.exploration_id]
                                            [(t2/table-name :model/Revision) :r] [:and
                                                                                  [:= :r.model_id :d.id]
                                                                                  [:= :r.model [:literal "Document"]]
                                                                                  (revisions.sql/newest-revision-clause :r "Document" :d.id)]]
                                   :where  (listed? "e")}]}
               :all_edits]]}))

(mu/defn collection-exploration-items :- [:maybe :map]
  "The query of the Explorations in `collection` that the collection items listing of `opts` holds, nil when `opts`
  restrict the items to those created by a user, which Explorations do not record."
  [collection                                        :- :map
   {:keys [archived? pinned-state created-by-id]} :- :map]
  (when (nil? created-by-id)
    {:select [:exploration.id
              :exploration.name
              :exploration.description
              :exploration.entity_id
              :exploration.collection_id
              :exploration.collection_position
              :exploration.archived
              :exploration.archived_directly
              [:u.id         :last_edit_user]
              [:u.email      :last_edit_email]
              [:u.first_name :last_edit_first_name]
              [:u.last_name  :last_edit_last_name]
              [:ere.timestamp :last_edit_timestamp]
              [[:literal "exploration"] :model]]
     :from [[(t2/table-name :model/Exploration) :exploration]]
     :left-join [[(exploration-recent-edits-subquery collection) :ere]
                 [:and
                  [:= :ere.exploration_id :exploration.id]
                  [:= :ere.rn [:inline 1]]]
                 [(t2/table-name :model/User) :u] [:= :u.id :ere.user_id]]
     :where [:and
             (collections.listing/visible-items-clause :exploration.collection_id archived? {:root-namespace nil})
             (if (collection/is-trash? collection)
               [:= :exploration.archived_directly true]
               [:and
                [:= :exploration.collection_id (:id collection)]
                [:= :exploration.archived_directly false]])
             [:= :exploration.archived (boolean archived?)]
             (collections.listing/pinned-state->clause pinned-state :exploration.collection_position)]}))

(mu/defn update-exploration-columns!
  "Apply `changes` to the Exploration with `exploration-id` in one statement through the model, returning the number
  updated."
  [exploration-id :- ms/PositiveInt
   changes        :- :map]
  (t2/update! :model/Exploration :id exploration-id changes))
