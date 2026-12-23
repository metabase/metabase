(ns metabase-enterprise.table-remapping.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::table-remapping
  "A row of `table_remapping`: the copy that SQL run in the row's worktree reads instead of a table."
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:database_id ::lib.schema.id/database]
   [:from_schema :string]
   [:from_table  :string]
   [:to_schema   :string]
   [:to_table    :string]
   [:created_at  ms/TemporalInstant]])
