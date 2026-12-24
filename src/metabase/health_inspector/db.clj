(ns ^{:instrument/args true} metabase.health-inspector.db
  "Application database queries for the health inspector module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn unarchived-cards-reducible
  "A reducible of the unarchived `report_card` rows."
  []
  (t2/reducible-select (t2/table-name :model/Card) {:where [:= :archived false]}))

(mu/defn insert-run!
  "Insert the `health_inspector_runs` `row`."
  [row :- [:map {:closed true}
           [:id {:optional true} :int]
           [:message {:optional true} :string]
           [:check_name {:optional true} :string]
           [:run_at {:optional true} ms/TemporalInstant]
           [:health {:optional true} :int]]]
  (t2/insert! :health_inspector_runs row))

(mu/defn delete-runs-before!
  "Delete the `health_inspector_runs` rows run before `run-before`."
  [run-before :- ms/TemporalInstant]
  (t2/delete! :health_inspector_runs :run_at [:< run-before]))

(mu/defn latest-run
  "The `:health` and `:message` of the most recent `health_inspector_runs` row for `check-name`, or nil."
  [check-name :- :string]
  ;; Ty-break on id: back-to-back inserts can share a run_at, and run_at alone would then pick a non-deterministic
  ;; row (id is a monotonic auto-increment PK).
  (t2/select-one [:health_inspector_runs :health :message] :check_name check-name
                 {:order-by [[:run_at :desc] [:id :desc]]}))

(mu/defn latest-runs
  "The `limit` most recent `health_inspector_runs` rows."
  [limit :- ms/PositiveInt]
  (t2/select :health_inspector_runs {:limit limit :order-by [[:run_at :desc]]}))
