(ns metabase.transforms.jobs
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [flatland.ordered.set :as ordered-set]
   [metabase.app-db.core :as mdb]
   [metabase.channel.urls :as urls]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.revisions.core :as revisions]
   [metabase.run-tracking.core :as rt]
   [metabase.task.core :as task]
   [metabase.tracing.core :as tracing]
   [metabase.transforms-base.ordering :as transforms-base.ordering]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.canceling :as canceling]
   [metabase.transforms.coordinated-run :as coordinated-run]
   [metabase.transforms.db :as transforms.db]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.transforms.freshness :as freshness]
   [metabase.transforms.instrumentation :as transforms.instrumentation]
   [metabase.transforms.models.job-run :as transforms.job-run]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.transforms.models.transform-schedule :as transform-schedule]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.transforms.settings :as transforms.settings]
   [metabase.transforms.usage :as transforms.usage]
   [metabase.transforms.util :as transforms.u]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private transform-job-heartbeat-stale-minutes
  "A job run whose coordinator hasn't heartbeat in this many minutes is presumed dead and reaped."
  5)

(def ^:private transform-worker-grace-ms
  "Slack beyond the transform run timeout before the coordinator interrupts a worker that ignored its
  own timeout."
  (* transform-job-heartbeat-stale-minutes 60 1000))

(mr/def ::ids
  "A set of transform IDs."
  [:set ::lib.schema.id/transform])

(mr/def ::ordering
  "Transform IDs to the IDs of the transforms they depend on."
  [:map-of ::lib.schema.id/transform ::ids])

(mr/def ::transforms-by-id
  "Transforms keyed by ID."
  [:map-of ::lib.schema.id/transform ::transforms.schema/transform])

(mr/def ::run-method
  "How a run was started."
  [:enum :manual :cron])

(mr/def ::failure
  "A transform that did not complete in a coordinated run."
  [:map {:closed true}
   [::transform ::transforms.schema/transform]
   [::message   :string]
   [::cascade?  {:optional true} :boolean]
   [::throwable {:optional true} (ms/InstanceOfClass Throwable)]])

(mr/def ::target-key
  "A coarse identity of the table a transform writes."
  [:tuple [:maybe :int] [:maybe :string] [:maybe :string]])

(mr/def ::worker
  "An in-flight transform worker."
  [:map {:closed true}
   [:future         (ms/InstanceOfClass java.util.concurrent.Future)]
   [:timer          number?]
   [:tkey           [:maybe ::target-key]]
   [:transform      ::transforms.schema/transform]
   [:started-run-id ::transforms.schema/promise]])

(mr/def ::state
  "The state of the coordinator loop."
  [:map {:closed true}
   [:succeeded         ::ids]
   [:failed            ::ids]
   [:failures          [:sequential ::failure]]
   [:in-flight         [:map {:closed true}
                        [:sql [:map-of ::lib.schema.id/transform ::worker]]
                        [:py  [:map-of ::lib.schema.id/transform ::worker]]]]
   [:in-flight-targets [:set ::target-key]]
   [:aborted?          {:optional true} :boolean]])

(mr/def ::context
  "The coordinator context threaded through the workers."
  [:map {:closed true}
   [:plan              [:sequential ::transforms.schema/transform]]
   [:deps              ::ordering]
   [:parent-run        [:tuple [:enum :job :dag] ms/PositiveInt]]
   [:run-gone?         [:=> [:cat] :boolean]]
   [:run-method        [:maybe ::run-method]]
   [:user-id           [:maybe ::lib.schema.id/user]]
   [:add-run-activity! [:=> [:cat] [:maybe :int]]]
   [:lanes             [:map {:closed true} [:sql ms/PositiveInt] [:py ms/PositiveInt]]]
   [:timeout-ms        number?]])

(mr/def ::run-opts
  "The options of a coordinated run."
  [:map {:closed true}
   [:run-method        {:optional true} [:maybe ::run-method]]
   [:user-id           {:optional true} [:maybe ::lib.schema.id/user]]
   [:skip-fresh-deps?  {:optional true} :boolean]
   [:parent-run-type   {:optional true} [:enum :job :dag]]
   [:active-runs-atom  {:optional true} :metabase.transforms-base.schema/atom]
   [:add-run-activity! {:optional true} [:=> [:cat] [:maybe :int]]]])

(mr/def ::run-result
  "The outcome of a coordinated run."
  [:map {:closed true}
   [::status    [:enum :succeeded :failed :aborted]]
   [::failures  {:optional true} [:sequential ::failure]]])

(mu/defn- next-transform :- [:maybe ::transforms.schema/transform]
  [ordering         :- ::ordering
   transforms-by-id :- ::transforms-by-id
   complete         :- ::ids]
  (-> (transforms-base.ordering/available-transforms ordering #{} complete)
      first
      transforms-by-id))

(mu/defn- sorted-ordering :- ::ordering
  [ordering         :- ::ordering
   transforms-by-id :- ::transforms-by-id]
  (let [get-created-at (comp :created_at transforms-by-id)]
    (into (sorted-map-by (fn [transform-id-1 transform-id-2]
                           ;; compare based on created_at and id.  created_at should generally be unique, so id should
                           ;; basically never be used, but we don't want to forget about transforms if we somehow end
                           ;; up with multiple with the same created_at.
                           (compare [(get-created-at transform-id-1)
                                     transform-id-1]
                                    [(get-created-at transform-id-2)
                                     transform-id-2])))
          ordering)))

(mu/defn dependencies->plan :- ::transforms.schema/transform-plan
  "Build an execution plan from a `dependencies` map (transform-id -> #{dep-ids}, as returned by
  `transform-ordering`) and the transforms it covers. Returns `{:order [...transforms in execution
  order] :deps dependencies}`. Throws if the dependency graph contains a cycle.

  This is the pure, in-memory part of planning — no DB or `table-dependencies` work — so callers
  that already hold a dependency map (e.g. a DAG reprocess that computed the whole graph once) can
  build a plan without recomputing it."
  [dependencies   :- ::ordering
   all-transforms :- [:sequential ::transforms.schema/transform]]
  (let [transforms-by-id (into {}
                               (keep (fn [{:keys [id] :as transform}]
                                       (when (contains? dependencies id)
                                         [id transform])))
                               all-transforms)
        sorted-ord       (sorted-ordering dependencies transforms-by-id)]
    (when-let [cycle (transforms-base.ordering/find-cycle sorted-ord)]
      (let [id->name (into {} (map (juxt :id :name)) all-transforms)]
        (throw (ex-info (str "Cyclic transform definitions detected: "
                             (str/join " → " (map id->name cycle)))
                        {:cycle cycle}))))
    (loop [complete (ordered-set/ordered-set)]
      (if-let [current-transform (next-transform sorted-ord transforms-by-id complete)]
        (recur (conj complete (:id current-transform)))
        {:order (map transforms-by-id complete)
         :deps  dependencies}))))

(mu/defn- get-plan :- ::transforms.schema/transform-plan
  [transform-ids :- ::ids]
  (tracing/with-span :tasks "task.transform.plan" {:transform/count (count transform-ids)}
    (let [all-transforms (transforms.db/transform-dependency-rows)
          ;; Walk only the dependency closure of the transforms we're asked to run.
          ;; `table-dependencies` (and the QP preprocessing it triggers) is therefore called
          ;; only on transforms in that closure — never on unrelated transforms elsewhere in
          ;; the system. This is what prevents a single broken transform (e.g. one on a
          ;; routing-enabled database) from poisoning the scheduler when no job has asked for it.
          {:keys [dependencies not-found failed uncached]}
          (transforms-base.ordering/transform-ordering transform-ids all-transforms)]
      (when (seq not-found)
        (log/warnf "transform-ordering: %d scheduled id(s) not found in transforms (likely deleted between scheduling and lookup): %s"
                   (count not-found) (pr-str (sort not-found))))
      (when (seq failed)
        (log/warnf "transform-ordering: %d transform(s) failed dep extraction; treated as leaves: %s"
                   (count failed) (pr-str (sort failed))))
      ;; Lazily backfill the table_dependencies column for any closure transform we had to compute live.
      (transforms-base.ordering/persist-table-dependencies! uncached)
      ;; Fetch full rows only for the closure, which is what callers actually consume.
      (let [closure-transforms (if (seq dependencies)
                                 (transforms.db/transforms (keys dependencies))
                                 [])]
        (dependencies->plan dependencies closure-transforms)))))

(mu/defn- wait-for-transform-slot! :- :boolean
  "Poll until no active run exists for `transform-id`, up to `timeout-ms`."
  [transform-id :- ::lib.schema.id/transform
   timer        :- number?
   timeout-ms   :- number?]
  (loop []
    (cond
      (not (transform-run/running-run-for-transform-id transform-id)) true
      (>= (u/since-ms timer) timeout-ms)                              false
      :else (do (Thread/sleep 2000) (recur)))))

(mu/defn- run-transform! :- [:maybe :int]
  "Execute a single transform as part of a coordinated run. `ctx` is the coordinator context; this
  uses its `:parent-run` (a `[type id]` tuple — `[:job id]`/`[:dag id]` — that links the created
  `transform_run` row to its coordinating `transform_job_run`/`transform_dag_run`), `:run-method`,
  `:user-id`, and `:add-run-activity!` (a zero-arg fn called after successful execution to touch the
  coordinating run's updated_at)."
  [{:keys [parent-run run-method user-id add-run-activity!]} :- ::context
   started-run-id                                            :- ::transforms.schema/promise
   {transform-id :id :as transform}                          :- ::transforms.schema/transform]
  (cond
    (not (transforms.u/check-feature-enabled (transforms.u/->definition transform)))
    (log/warnf "Skip running transform %d due to lacking premium features" transform-id)

    (transforms.usage/transform-locked? (transforms.u/->definition transform))
    (log/warnf "Skip running transform %d due to locked meter (trial quota exhausted)" transform-id)

    :else
    (tracing/with-span :tasks "task.transform.execute" {:transform/id   transform-id
                                                        :transform/name (:name transform)}
      (let [timer      (u/start-timer)
            timeout-ms (u/minutes->ms (transforms.settings/transform-timeout))]
        (when (transform-run/running-run-for-transform-id transform-id)
          (log/warn "Transform" (pr-str transform-id) "already running, waiting for slot"))
        (loop []
          (if-not (wait-for-transform-slot! transform-id timer timeout-ms)
            (throw (ex-info (format "Transform %s skipped: another active run held the slot for over %d minute(s)"
                                    (pr-str transform-id) (transforms.settings/transform-timeout))
                            {:transform-id transform-id :error :already-running-timeout}))
            (let [result (try
                           (log/info "Executing transform" (pr-str transform-id))
                           (transforms.execute/execute! transform {:run-method run-method
                                                                   :user-id    user-id
                                                                   :parent-run parent-run
                                                                   ;; lets the coordinator cancel exactly the run
                                                                   ;; this worker started (see [[cancel-worker!]])
                                                                   :on-start   #(deliver started-run-id %)})
                           :ok
                           (catch Exception e
                             ;; Raced with another starter that won the is_active slot; wait again.
                             (if (= :already-running (:error (ex-data e)))
                               :already-running
                               (throw e))))]
              (when (= :already-running result)
                (recur))))))
      (add-run-activity!))))

(mu/defn- lane-for :- [:enum :py :sql]
  "Lane a transform runs in: `:py` for python transforms (single-slot), `:sql` otherwise."
  [t :- ::transforms.schema/transform]
  (if (transforms-base.u/python-transform? t) :py :sql))

(mu/defn- busy? :- :boolean
  "True while any transform is still in flight in either lane."
  [{:keys [in-flight]} :- ::state]
  (boolean (some seq (vals in-flight))))

(mu/defn- submit-transform! :- (ms/InstanceOfClass java.util.concurrent.Future)
  "Run `transform` on its own thread; returns a future yielding a `::status` completion map.
  `started-run-id` is a promise the worker delivers its transform run id to once `execute!` has
  created it — at most once, since the `:already-running` retry only re-enters after a failed
  start — so [[cancel-worker!]] can target exactly that run. `ctx` is the coordinator context,
  forwarded to [[run-transform!]] "
  [{[run-type run-id] :parent-run :as ctx} :- ::context
   started-run-id                          :- ::transforms.schema/promise
   transform                               :- ::transforms.schema/transform]
  (future
    (log/with-context {:run-type run-type, :run-id run-id, :transform-id (:id transform)}
      (try
        (run-transform! ctx started-run-id transform)
        {::status :succeeded ::transform transform}
        (catch Throwable t
          ;; WARN: a failure while executing was already logged at ERROR by the transform's executor
          (log/warnf "Transform %s in run %s failed: %s" (pr-str (:id transform)) (pr-str run-id) (ex-message t))
          {::status    :failed
           ::transform transform
           ::message   (or (ex-message t) (str t))
           ::throwable t})))))

(mu/defn- transform-target-key :- [:maybe ::target-key]
  "A coarse identity for a transform's output table, used to keep two transforms that write the
  same target table from being dispatched concurrently. Returns nil when the transform has no
  resolved target (in which case it isn't subject to the co-writer guard)."
  [transform :- ::transforms.schema/transform]
  (when-let [{:keys [database schema name]} (:target transform)]
    [database schema name]))

(mu/defn- dispatch-ready! :- ::state
  "Submit every transform whose deps have all succeeded and whose lane has a free slot, recording the
  transitive cascade of dep-failures along the way. Returns the updated state."
  [st                             :- ::state
   {:keys [plan deps lanes] :as ctx} :- ::context]
  (reduce
   (fn [{:keys [succeeded failed in-flight-targets] :as st} t]
     (let [id            (:id t)
           dep-ids       (get deps id)
           lane-key      (lane-for t)
           in-flight-now (get-in st [:in-flight lane-key])
           tkey          (transform-target-key t)]
       (cond
         (or (succeeded id) (failed id) (in-flight-now id))
         st

         (some failed dep-ids)
         (-> st
             (update :failed conj id)
             (update :failures conj
                     {::transform t
                      ::cascade? true
                      ::message (i18n/trs "Failed to run because one or more of the transforms it depends on failed.")}))

         ;; Defer if another in-flight transform is already writing this target table.
         ;; `transform-ordering` builds DAG edges from table *reads*, not co-*writes*, so two
         ;; transforms sharing a target are independent in the DAG and would otherwise dispatch
         ;; concurrently — producing nondeterministic DDL. Retried on a later pass once the in-flight
         ;; writer completes (something is always in-flight while a target is held).
         (and tkey (contains? in-flight-targets tkey))
         st

         (and (every? succeeded dep-ids)
              (< (count in-flight-now) (lanes lane-key)))
         (let [started-run-id (promise)
               fut            (submit-transform! ctx started-run-id t)]
           (cond-> (assoc-in st [:in-flight lane-key id]
                             {:future         fut
                              :timer          (u/start-timer)
                              :tkey           tkey
                              :transform      t
                              :started-run-id started-run-id})
             tkey (update :in-flight-targets conj tkey)))

         :else st)))
   st
   plan))

(mu/defn- cancel-worker! :- :boolean
  "Stop an in-flight worker: signal cooperative cancelation for the run it started, then interrupt
  its thread."
  [{:keys [started-run-id] fut :future} :- ::worker]
  (when-let [run-id (deref started-run-id 0 nil)]
    (canceling/chan-signal-cancel! run-id))
  (future-cancel fut))

(mu/defn- sweep-workers! :- ::state
  "Fold finished workers into the state; cancel, interrupt, and fail workers that have outrun
  `timeout-ms` — the hard backstop for a worker that ignored its own (query/cancel) timeout."
  [st         :- ::state
   timeout-ms :- number?]
  (reduce-kv
   (fn [st lane-key workers]
     (reduce-kv
      (fn [st id {:keys [timer tkey transform] fut :future :as worker}]
        (let [freed (cond-> (update-in st [:in-flight lane-key] dissoc id)
                      tkey (update :in-flight-targets disj tkey))]
          (cond
            (future-done? fut)
            (let [{::keys [status] :as completion} @fut]
              (if (= status :succeeded)
                (update freed :succeeded conj id)
                ;; preserve the worker's failure context (::message / ::throwable)
                (-> freed
                    (update :failed conj id)
                    (update :failures conj (dissoc completion ::status)))))

            (>= (u/since-ms timer) timeout-ms)
            (do (log/warnf "Transform %s exceeded its deadline; canceling its worker" (pr-str id))
                (cancel-worker! worker)
                (-> freed
                    (update :failed conj id)
                    (update :failures conj
                            {::transform transform
                             ::message   (i18n/trs "Transform did not complete within the timeout and was interrupted.")})))

            :else st)))
      st
      workers))
   st
   (:in-flight st)))

(mu/defn- cancel-in-flight! :- :nil
  "Best-effort cancel + interrupt of every in-flight worker."
  [st :- ::state]
  (doseq [workers (vals (:in-flight st))
          [id worker] workers]
    (try
      (cancel-worker! worker)
      (catch Throwable t
        (log/warnf "Error canceling in-flight worker for transform %s: %s" (pr-str id) (ex-message t))))))

(defonce ^:private active-runs
  ;; job-run-id -> promise, delivered once the run is found terminated externally (e.g. reaped).
  (atom {}))

(mu/defn- heartbeat-and-reconcile-runs! :- :nil
  "Stamp a heartbeat on every active job run this process owns, then deliver the `gone` promise of
  any that were terminated externally so their coordinator aborts."
  []
  (coordinated-run/heartbeat-and-reconcile! :model/TransformJobRun active-runs))

(mu/defn- run-coordinator-loop! :- ::state
  "Dispatch ready transforms; then each round sweep the in-flight workers and refill freed slots —
  until nothing is in flight. On an abnormal exit (exception or interrupt) the in-flight workers are
  canceled before rethrowing, so they don't keep writing under a run that is about to be failed."
  [init-state                       :- ::state
   {:keys [run-gone? timeout-ms] :as ctx} :- ::context]
  (let [last-st (volatile! init-state)
        step!   (fn [st] (vreset! last-st st) st)]
    (try
      (loop [st (step! (dispatch-ready! init-state ctx))]
        (cond
          (not (busy? st))
          st

          (run-gone?)
          (do (cancel-in-flight! st)
              (assoc st :aborted? true))

          :else
          (let [st (-> st
                       (sweep-workers! timeout-ms)
                       (dispatch-ready! ctx)
                       step!)]
            (Thread/sleep 250)
            (recur st))))
      (catch Throwable t
        (cancel-in-flight! @last-st)
        (throw t)))))

(mu/defn- app-db-now :- ms/TemporalInstant
  []
  (transforms.db/app-db-now))

(mu/defn run-transforms! :- ::run-result
  "Run the transforms of `plan`, honoring the DAG.

  Each transform runs on its own thread; SQL transforms run concurrently up to
  `transform-run-job-sql-concurrency`, python transforms one at a time (the python-runner service has
  a single worker). A failed dependency fails its dependents transitively; a worker that overruns the
  transform timeout (plus grace) is interrupted and failed.

  `transform-ids-to-run` are the directly requested transforms; the rest of the plan was pulled in
  as dependencies and is skipped while still fresh, unless `skip-fresh-deps?` is false.

  `:parent-run-type` (`:job`/`:dag`, default `:job`) selects which coordinating run each member
  `transform_run` links back to.
  `:active-runs-atom` (default `active-runs`) is the atom that tracks coordinator liveness for heartbeating.
  `:add-run-activity!` is a zero-arg fn called after each successful transform execution.

  Returns `{::status :succeeded}`, `{::status :failed ::failures [...]}`, or `{::status :aborted}`
  when the coordinating run was terminated externally (e.g. reaped) while this coordinator was still running."
  [run-id                :- ms/PositiveInt
   transform-ids-to-run  :- [:or ::ids [:sequential ::lib.schema.id/transform]]
   {plan :order deps :deps} :- ::transforms.schema/transform-plan
   {:keys [run-method user-id skip-fresh-deps?
           parent-run-type active-runs-atom add-run-activity!]
    :or   {skip-fresh-deps?  true
           parent-run-type   :job
           active-runs-atom  active-runs
           add-run-activity! (constantly nil)}} :- ::run-opts]
  (let [gone (promise)
        _    (swap! active-runs-atom assoc run-id gone)
        final-state
        (try
          (let [requested  (set transform-ids-to-run)
                closure    (into #{} (map :id) plan)
                ;; Only deps pulled into the plan (not directly requested) are freshness-gated. Seeding them
                ;; as :succeeded lets their dependents dispatch while they themselves are never submitted.
                skip       (or (when skip-fresh-deps?
                                 (freshness/fresh-dep-ids (app-db-now) (set/difference closure requested)))
                               #{})
                init-state {:succeeded         skip
                            :failed            #{}
                            :failures          []
                            ;; per lane: transform-id -> {:future :timer :tkey :transform}
                            :in-flight         {:sql {} :py {}}
                            ;; target tables currently being written by an in-flight transform
                            :in-flight-targets #{}}
                ctx        {:plan               plan
                            :deps               deps
                            :parent-run         [parent-run-type run-id]
                            :run-gone?          #(realized? gone)
                            :run-method         run-method
                            :user-id            user-id
                            :add-run-activity!  add-run-activity!
                            ;; lane -> max concurrent workers
                            :lanes              {:sql (max 1 (transforms.settings/transform-run-job-sql-concurrency))
                                                 :py  1}
                            :timeout-ms         (+ (u/minutes->ms (transforms.settings/transform-timeout))
                                                   transform-worker-grace-ms)}]
            (when (seq skip)
              (log/infof "Skipping %d fresh pulled-in dependency transform(s): %s" (count skip) (pr-str skip)))
            (run-coordinator-loop! init-state ctx))
          (finally
            (swap! active-runs-atom dissoc run-id)))]
    (cond
      (:aborted? final-state)       {::status :aborted}
      (seq (:failures final-state)) {::status :failed ::failures (:failures final-state)}
      :else                         {::status :succeeded})))

(mu/defn- job-transform-ids :- ::ids
  [job-id :- ms/PositiveInt]
  (let [tag-ids (transforms.db/job-tag-ids job-id)]
    (if (seq tag-ids)
      (or (transforms.db/transform-ids-with-tags tag-ids)
          #{})
      #{})))

(mu/defn job-transforms :- [:sequential [:merge
                                         ::transforms.schema/transform
                                         [:map {:closed true}
                                          [:dependency {:optional true} :boolean]
                                          [:scheduled  {:optional true} :boolean]]]]
  "Return the transforms that are executed when running the job with ID `job-id`, in execution order.

  Transforms pulled into the plan only as dependencies are marked with `:dependency true`
  and `:scheduled` (whether any active job's schedule covers them)."
  [job-id :- ms/PositiveInt]
  (let [tagged    (job-transform-ids job-id)
        plan      (:order (get-plan tagged))
        dep-ids   (into #{} (comp (map :id) (remove tagged)) plan)
        scheduled (set (keys (transform-schedule/schedules-for-transforms dep-ids)))]
    (map (fn [{:keys [id] :as transform}]
           (cond-> transform
             (contains? dep-ids id) (assoc :dependency true
                                           :scheduled  (contains? scheduled id))))
         plan)))

(mu/defn- split-cascade-failures :- [:tuple [:sequential ::failure] [:maybe [:sequential ::failure]]]
  "Split `failures` into `[root-causes cascades]`, where cascades are dependents that never ran
  because an upstream transform failed. If somehow every failure is a cascade, treat them all as
  root causes so they aren't silently dropped."
  [failures :- [:sequential ::failure]]
  (let [{cascades true, roots false} (group-by (comp boolean ::cascade?) failures)]
    (if (seq roots)
      [roots cascades]
      [failures nil])))

(mu/defn- compile-transform-failure-messages :- :string
  "Render the `::failures` of a coordinated run (as returned by [[run-transforms!]]) into a single
  human-readable message: one block per root-cause failure with a link to its run, plus a single
  summary line for dependents skipped because an upstream transform failed."
  [failures :- [:sequential ::failure]]
  (let [[roots cascades] (split-cascade-failures failures)
        blocks  (map (fn [failure]
                       (format "%s %s:\n%s"
                               (:name (::transform failure))
                               (urls/transform-run-url (:id (::transform failure)))
                               (::message failure)))
                     roots)
        summary (when (seq cascades)
                  (str (i18n/trsn "{0} downstream transform did not run because a transform it depends on failed"
                                  "{0} downstream transforms did not run because a transform they depend on failed"
                                  (count cascades))
                       ": "
                       (str/join ", " (map (comp :name ::transform) cascades))))]
    (str/join "\n\n" (cond-> blocks summary (concat [summary])))))

(mu/defn execute-coordinated-run! :- ::run-result
  "Run `transform-ids` per `plan` (as returned by [[get-plan]] or [[dependencies->plan]]) as the
  members of the coordinated run `run-id` (a row of `model`) and move the row to its terminal
  state, failing it if execution throws (the throwable is rethrown). `label` names the run in
  logs; `run-opts` are passed through to [[run-transforms!]]. Returns the [[run-transforms!]]
  result so callers can act on failures."
  [model         :- ::transforms.schema/coordinated-run-model
   run-id        :- ms/PositiveInt
   transform-ids :- [:or ::ids [:sequential ::lib.schema.id/transform]]
   plan          :- ::transforms.schema/transform-plan
   label         :- :string
   run-opts      :- ::run-opts]
  (try
    (let [result (run-transforms! run-id transform-ids plan
                                  (assoc run-opts
                                         :add-run-activity! #(coordinated-run/add-run-activity! model run-id)))]
      (case (::status result)
        :succeeded (coordinated-run/succeed-started-run! model run-id)
        ;; terminated externally (e.g. reaped): the row is already terminal, just log
        :aborted   (log/warnf "%s %s was terminated externally; coordinator aborted." label (pr-str run-id))
        :failed    (try
                     (coordinated-run/fail-started-run! model run-id
                                                        {:message (compile-transform-failure-messages (::failures result))})
                     (catch Exception e
                       (log/errorf "Error when failing %s %s: %s" label (pr-str run-id) (ex-message e)))))
      result)
    (catch Throwable t
      ;; a transform's own failure is returned in `result`, not thrown, so this is the coordinator failing
      (log/errorf "%s %s failed: %s" label (pr-str run-id) (ex-message t))
      (try
        (coordinated-run/fail-started-run! model run-id {:message (ex-message t)})
        (catch Exception e
          (log/errorf "Error when failing %s: %s" label (ex-message e))))
      (throw t))))

(mu/defn- active-users-to-edit-transform :- [:maybe [:sequential [:maybe :metabase.users.schema/user]]]
  "Return the users that edited the transform, in reverse chron.
  Only returns active users.
  And each user is unique.
  Returns `nil` if there isn't one."
  [transform-id :- ::lib.schema.id/transform]
  (when-some [revisions (seq (revisions/revisions :model/Transform transform-id))]
    (let [user-ids (map :user_id revisions)
          distinct-user-ids (distinct user-ids)
          users (transforms.db/active-users distinct-user-ids)
          by-id (u/index-by :id users)]
      ;; maintain order
      (map by-id distinct-user-ids))))

(mu/defn- active-admins :- [:sequential :metabase.users.schema/user]
  []
  (transforms.db/active-admins))

(mu/defn- transform-creator :- [:sequential :metabase.users.schema/user]
  [transform :- ::transforms.schema/transform]
  (transforms.db/active-users [(:creator_id transform)]))

(mu/defn- users-to-notify-of-transform-failure :- [:maybe [:sequential [:maybe :metabase.users.schema/user]]]
  [transform :- ::transforms.schema/transform]
  (or (seq (take 1 (active-users-to-edit-transform (:id transform))))
      (seq (transform-creator transform))
      (seq (active-admins))))

(mu/defn- structure-message :- [:map {:closed true}
                                [:first_line [:maybe :string]]
                                [:details    [:vector :string]]]
  "Split a message into first line and detail lines for safe template rendering."
  [message :- :string]
  (let [[first-line & rest] (str/split message #"\n")]
    {:first_line first-line
     :details (vec rest)}))

(mu/defn- notify-transform-failures :- :nil
  [job-id   :- ms/PositiveInt
   failures :- [:sequential ::failure]]
  ;; We intend to notify users of failures during a cron run.
  ;; The user to notify is the last person to modify the transform
  ;; or the creator if it hasn't been modified.
  ;; Or the admins if the creator is not active.
  ;; We hope that this will be the most recent user.
  ;; Only root-cause failures are reported individually; dependents that never ran because an
  ;; upstream transform failed are summarized as a count to avoid a cascade of redundant errors.
  (let [job (transforms.db/job job-id)
        [roots cascades] (split-cascade-failures failures)
        roots (map (fn [failure]
                     (let [transform (::transform failure)]
                       (assoc failure ::emails (->> transform
                                                    users-to-notify-of-transform-failure
                                                    (keep :email)))))
                   roots)
        by-user (group-by ::emails roots)]
    (doseq [[user-emails failures] by-user
            email user-emails]
      (events/publish-event! :event/transform-failed
                             {:email email
                              :job_name (:name job)
                              :job_href (urls/transform-job-url job-id)
                              :failure_count (count failures)
                              :skipped_count (count cascades)
                              :failures (mapv (fn [failure]
                                                {:transform_name (:name (::transform failure))
                                                 :transform_href (urls/transform-run-url (:id (::transform failure)))
                                                 :message (structure-message (::message failure))})
                                              failures)}))))

(mu/defn run-job! :- [:maybe ms/PositiveInt]
  "Runs all transforms for a given job and their dependencies.

  `:start-promise`, if provided, is delivered `[:started run-id]` once the run row is created, `nil`
  if nothing was run (already running / no transforms), or a Throwable on a pre-start failure.
  Returns the run id, or nil if nothing was executed. Throws a 400 in a remote sync worktree other than the default one,
  where jobs don't run."
  [job-id :- ms/PositiveInt
   {:keys [run-method start-promise] :as opts} :- [:map {:closed true}
                                                   [:run-method    ::run-method]
                                                   [:user-id       {:optional true} [:maybe ::lib.schema.id/user]]
                                                   [:skip-fresh-deps? {:optional true} :boolean]
                                                   [:start-promise {:optional true} [:maybe ::transforms.schema/promise]]]]
  (try
    (mdb/check-default-worktree (i18n/tru "Transform jobs can only run in the default worktree."))
    (if (transforms.job-run/running-run-for-job-id job-id)
      (do (log/info "Not executing transform job" (pr-str job-id) "because it is already running")
          (some-> start-promise (deliver nil))
          nil)
      (let [transforms (job-transform-ids job-id)]
        (if (empty? transforms)
          (do (log/info "Skipping transform job" (pr-str job-id) "because it has no transforms to run")
              (some-> start-promise (deliver nil))
              nil)
          (let [plan         (get-plan transforms)
                {run-id :id} (transforms.job-run/start-run! job-id run-method)
                ;; failed cron runs are included in the failure digest
                notify!      (fn [failures]
                               (when (= :cron run-method)
                                 (try
                                   (notify-transform-failures job-id failures)
                                   (catch Exception e
                                     (log/errorf "Error notifying failures of transform job %s: %s" (pr-str job-id) (ex-message e))))))]
            (some-> start-promise (deliver [:started run-id]))
            (tracing/with-span :tasks "task.transform.run-job" {:transform.job/id         job-id
                                                                :transform.job/run-method (name run-method)
                                                                :transform.job/count      (count transforms)}
              (transforms.instrumentation/with-job-timing [job-id run-method]
                (try
                  (let [result (execute-coordinated-run! :model/TransformJobRun run-id transforms plan
                                                         (format "Transform job run for job %s" (pr-str job-id))
                                                         (-> opts
                                                             (dissoc :start-promise)
                                                             (assoc :parent-run-type :job :active-runs-atom active-runs)))]
                    (when (= (::status result) :failed)
                      (notify! (::failures result))))
                  (catch Throwable t
                    (when (::transform-failure (ex-data t))
                      (notify! (::failures (ex-data t))))
                    (throw t)))))
            run-id))))
    (catch Throwable t
      ;; unblock any caller waiting on the promise on a pre-start failure
      (some-> start-promise (deliver t))
      (throw t))))

(mu/defn cancel-job-run! :- :boolean
  "Cancel an in-progress job run and request cancellation of its still-running member transform runs.
  Returns true if the run was active and is now canceled, false if it had already finished."
  [run-id :- ms/PositiveInt]
  (coordinated-run/cancel! :model/TransformJobRun :job_run_id run-id))

;;; ------------------------------------------- Orphan reaping -------------------------------------------

(mu/defn- reap-orphaned-runs! :- [:maybe [:sequential ::transforms.schema/transform-job-run]]
  "Reap job runs whose coordinator process died (stale heartbeat)."
  []
  (transforms.job-run/reap-orphaned-runs! transform-job-heartbeat-stale-minutes))

(defmethod task/init! ::TransformJobRunHeartbeat [_]
  (rt/start-heartbeat! heartbeat-and-reconcile-runs! 1))

(defmethod task/init! ::TransformJobRunReaper [_]
  (rt/schedule-reaper! {:job-key "metabase.transforms.jobs.reaper-job"
                        :label   "transform job run"
                        :reap-fn #'reap-orphaned-runs!}))
