(ns ^{:instrument/args true} metabase.actions-rest.db
  "Application database queries for the actions REST module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.collections.models.collection :as collection]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn action-ids-visible-to-user
  "The ids of the Actions that are `:archived` or not, in Collections the current user can read or in the data actions
  root, limited to actions of `:type` if given."
  [{action-type :type, :keys [archived]} :- [:map {:closed true}
                                             [:type     {:optional true} [:maybe ::actions.schema/type]]
                                             [:archived :boolean]]]
  (t2/select-pks-vec :model/Action {:where [:and
                                            [:= :archived archived]
                                            (when action-type
                                              [:= :type (name action-type)])
                                            (perms/visible-collections-filter-clause
                                             (u/qualified-key (t2/table-name :model/Action) :collection_id)
                                             (api/current-user-info)
                                             {:include-archived-items (if archived :all :exclude)
                                              :root-namespace         collection/data-actions-ns})]}))

(mu/defn public-actions
  "The name, id, and public uuid of the unarchived Actions that are publicly shared."
  []
  (t2/select [:model/Action :name :id :public_uuid], :public_uuid [:not= nil], :archived false))
