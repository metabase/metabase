(ns metabase-enterprise.table-remapping.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli.registry :as mr]))

(mr/def ::copy
  "A table with a copy in a worktree, and the copy that SQL run in the worktree reads instead of it."
  [:map {:closed true}
   [:table_id    ::lib.schema.id/table]
   [:from_schema :string]
   [:from_table  :string]
   [:to_schema   :string]
   [:to_table    :string]])

(mr/def ::table-remapping.create
  "What creating a TableRemapping takes."
  [:map {:closed true}
   [:table_id  ::lib.schema.id/table]
   [:to_schema :string]
   [:to_table  :string]])

(mr/def ::isolation-schema
  "A schema that holds copies of a worktree, and the Database it is in."
  [:map {:closed true}
   [:database_id ::lib.schema.id/database]
   [:to_schema   :string]])
