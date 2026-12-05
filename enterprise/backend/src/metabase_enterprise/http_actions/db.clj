(ns metabase-enterprise.http-actions.db
  "Application database queries for the http-actions module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn user-group-names :- [:sequential :string]
  "The names of the groups the User with `user-id` is a member of, in order."
  [user-id :- ::lib.schema.id/user]
  (t2/select-fn-vec :name [:model/PermissionsGroup :permissions_group.name]
                    {:join     [:permissions_group_membership
                                [:= :permissions_group_membership.group_id :permissions_group.id]]
                     :where    [:= :permissions_group_membership.user_id user-id]
                     :order-by [[:permissions_group.name :asc]]}))
