(ns metabase-enterprise.conformance-sync.field-values
  "Which FieldValues a user can be shown when they hold the values of several Tables of a Conformance Group."
  (:require
   [metabase-enterprise.conformance-sync.core :as conformance]
   [metabase-enterprise.conformance-sync.db :as conformance-sync.db]
   [metabase.api.common :as api]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- scope-group-ids
  "The ids of the groups, among `db-groups`, the groups of one Database, whose Tables the stored FieldValues of a Field
  can hold values of, `group` being the group of its Table: for a Shared Field, the groups of the cluster of `group`,
  else `group` itself when it is an `INTRA_SCHEMA` group, whose Canonical Fields hold the values of its newest Tables."
  [{:keys [is_shared]} group db-groups]
  (cond
    (nil? group)
    nil

    is_shared
    (into [] (comp (filter #(= (conformance/cluster group) (conformance/cluster %))) (map :id)) db-groups)

    (= conformance/intra-schema (:schema_scope group))
    [(:id group)]))

(defenterprise hash-input-for-conformance
  "A map from Field id to a part of the hash input of its FieldValues, for each of the Fields with `field-ids` whose
  stored FieldValues can hold values of a Table that the current user cannot query: the Fields of an `INTRA_SCHEMA`
  Conformance Group, and the Shared Fields of a `SHARD` group, when the user cannot query every Table of the group.
  Such a user gets the values of the Table of the Field alone, as a sandboxed user does. Nil for an admin and when
  there is no current user."
  :feature :conformance-sync
  :fallback :oss
  [field-ids]
  (when (and api/*current-user-id* (not api/*is-superuser?*) (seq field-ids))
    (let [fields    (conformance-sync.db/field-share-rows (vec field-ids))
          id->table (u/index-by :id (conformance-sync.db/grouped-tables-with-ids (vec (distinct (map :table_id fields)))))]
      (when (seq id->table)
        (let [db->groups     (into {}
                                   (map (juxt identity conformance-sync.db/conformance-groups))
                                   (distinct (map :db_id (vals id->table))))
              id->group      (u/index-by :id (mapcat val db->groups))
              field->scope   (into {}
                                   (keep (fn [{:keys [id table_id] :as field}]
                                           (when-let [group (some-> (id->table table_id) :conformance_group_id id->group)]
                                             (when-let [group-ids (scope-group-ids field group (db->groups (:db_id group)))]
                                               [id group-ids]))))
                                   fields)
              members        (when (seq field->scope)
                               (conformance-sync.db/tables-of-conformance-groups
                                (vec (distinct (mapcat val field->scope)))))
              hidden-groups  (into #{}
                                   (comp (remove mi/can-query?) (map :conformance_group_id))
                                   (t2/hydrate members :can_query))]
          (into {}
                (keep (fn [[field-id group-ids]]
                        (when (some hidden-groups group-ids)
                          [field-id {:conformance-own-table true}])))
                field->scope))))))
