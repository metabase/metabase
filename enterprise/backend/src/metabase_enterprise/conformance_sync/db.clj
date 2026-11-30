(ns metabase-enterprise.conformance-sync.db
  "Application database queries of conformance-aware sync: the Conformance Groups and the pointers of Tables and Fields
  to them."
  (:require
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [toucan2.core :as t2]))

;;; ------------------------------------------------- Sync -------------------------------------------------

(mu/defn- active-table-ids-query :- :map
  "The query of the ids of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  ^:allow-subquery {:select [:id]
                    :from   [(t2/table-name :model/Table)]
                    :where  [:and [:= :db_id database-id] [:= :active true]]})

(mu/defn conformance-tables
  "The columns that conformance grouping reads of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select [:model/Table :id :db_id :name :schema :visibility_type :conformance_group_id :closed_at]
             :db_id database-id
             :active true))

(mu/defn declarations :- [:sequential ::warehouse-schema.schema/table-group-declaration]
  "The TableGroupDeclarations of the Database with `database-id`, in id order."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/TableGroupDeclaration :db_id database-id {:order-by [[:id :asc]]}))

(mu/defn close-rules :- [:sequential ::warehouse-schema.schema/table-close-rule]
  "The TableCloseRules of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/TableCloseRule :db_id database-id))

(def ^:private conformance-field-columns
  [:id :table_id :name :base_type :parent_id :canonical_field_id :values_source_field_id :is_customized :is_shared
   :fingerprint_version])

(mu/defn conformance-fields-reducible
  "Reducible rows of the active Fields of the active Tables of the Database with `database-id`, with the columns of a
  Field Signature, ordered by Table."
  [database-id :- ::lib.schema.id/database]
  (t2/reducible-select [:model/Field :id :table_id :name :base_type :parent_id]
                       {:where    [:and
                                   [:= :active true]
                                   [:in :table_id (active-table-ids-query database-id)]]
                        :order-by [[:table_id :asc] [:id :asc]]}))

(mu/defn conformance-fields-of-tables
  "The columns that conformance grouping reads of the active Fields of the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select (into [:model/Field] conformance-field-columns) :table_id [:in %] :active true)
                         table-ids))

(mu/defn table-ids-with-conformance-pointers :- [:set ::lib.schema.id/table]
  "The ids of the active Tables of the Database with `database-id` that have a Field with a `canonical_field_id` or a
  `values_source_field_id`."
  [database-id :- ::lib.schema.id/database]
  (into #{}
        (map :table_id)
        (t2/query {:select-distinct [:table_id]
                   :from            [(t2/table-name :model/Field)]
                   :where           [:and
                                     [:or [:not= :canonical_field_id nil] [:not= :values_source_field_id nil]]
                                     [:in :table_id (active-table-ids-query database-id)]]})))

(mu/defn conformance-groups :- [:sequential ::warehouse-schema.schema/table-conformance-group]
  "The TableConformanceGroups of the Database with `database-id`, in id order."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/TableConformanceGroup :db_id database-id {:order-by [[:id :asc]]}))

(mu/defn field-fingerprints
  "The `:id`, `:fingerprint`, `:fingerprint_version` and `:last_analyzed` of the Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (app-db/select-batched #(t2/select [:model/Field :id :fingerprint :fingerprint_version :last_analyzed] :id [:in %])
                         field-ids))

(mu/defn full-field-values
  "The full FieldValues of the Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (app-db/select-batched #(t2/select :model/FieldValues :field_id [:in %] :type :full :hash_key nil) field-ids))

(defn- differs-clause
  "Honey SQL clause: the columns `a` and `b` hold different values, NULL being a value."
  [a b]
  [:or
   [:not= a b]
   [:and [:= a nil] [:not= b nil]]
   [:and [:not= a nil] [:= b nil]]])

(defn- not-in-types-clause
  "Honey SQL clause: the semantic type `column` is none of `types`."
  [column types]
  [:or [:= column nil] [:not-in column types]])

(defn- classification-to-propagate
  "The `:id` of each Member Field matching `where` whose semantic type or `has_field_values` differs from its Canonical
  Field, with the `:semantic_type` and `:has_field_values` of the Canonical Field. Leaves out customized Fields, the
  Member Fields that are keys, and the Canonical Fields that are foreign keys."
  [where]
  (t2/select :model/Field
             {:select [:member.id [:canonical.semantic_type :semantic_type]
                       [:canonical.has_field_values :has_field_values]]
              :from  [[(t2/table-name :model/Field) :member]]
              :join  [[(t2/table-name :model/Field) :canonical] [:= :canonical.id :member.canonical_field_id]]
              :where [:and
                      where
                      [:= :member.is_customized false]
                      [:= :member.active true]
                      ;; sync sets the keys of a Table from its own constraints: a key of the Member Field stays, and
                      ;; a foreign key of the Canonical Field, which has a target in its own Table, is not copied
                      (not-in-types-clause :member.semantic_type ["type/PK" "type/FK"])
                      (not-in-types-clause :canonical.semantic_type ["type/FK"])
                      [:or
                       (differs-clause :member.semantic_type :canonical.semantic_type)
                       (differs-clause :member.has_field_values :canonical.has_field_values)]]}))

(mu/defn classification-to-propagate-for-database
  "[[classification-to-propagate]] for the Member Fields of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (classification-to-propagate [:in :member.table_id (active-table-ids-query database-id)]))

(mu/defn classification-to-propagate-for-tables
  "[[classification-to-propagate]] for the Member Fields of the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(classification-to-propagate [:in :member.table_id %]) table-ids))

(mu/defn entity-types-to-propagate
  "The `:id` of each Member Table of the Database with `database-id` whose entity type differs from the Canonical
  Table of its group, with the `:entity_type` of the Canonical Table. Leaves out customized Tables."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/Table
             {:select [:member.id [:canonical.entity_type :entity_type]]
              :from  [[(t2/table-name :model/Table) :member]]
              :join  [[(t2/table-name :model/TableConformanceGroup) :g] [:= :g.id :member.conformance_group_id]
                      [(t2/table-name :model/Table) :canonical] [:= :canonical.id :g.canonical_table_id]]
              :where [:and
                      [:= :member.db_id database-id]
                      [:= :member.active true]
                      [:= :member.is_customized false]
                      [:not= :member.id :canonical.id]
                      (differs-clause :member.entity_type :canonical.entity_type)]}))

(mu/defn member-table-ids :- [:set ::lib.schema.id/table]
  "The ids, among `table-ids`, of the Member Tables: the Tables of a group that are not its Canonical Table."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (into
   #{}
   (map :id)
   (app-db/select-batched
    #(t2/query {:select [:member.id]
                :from  [[(t2/table-name :model/Table) :member]]
                :join  [[(t2/table-name :model/TableConformanceGroup) :g] [:= :g.id :member.conformance_group_id]]
                :where [:and
                        [:in :member.id %]
                        [:not= :g.canonical_table_id nil]
                        [:not= :g.canonical_table_id :member.id]]})
    table-ids)))

(mu/defn intra-schema-scan-tables
  "The Tables to scan for the FieldValues of the Canonical Tables with `canonical-table-ids`: for each one that is the
  Canonical Table of an `INTRA_SCHEMA` group, the `limit` active, visible, open Tables of the group with the largest
  names,
  each with the `:canonical_table_id` of its group."
  [canonical-table-ids :- [:sequential ::lib.schema.id/table]
   limit               :- ms/PositiveInt]
  (app-db/select-batched
   #(t2/select :model/Table
               {:select   [:t.* :ranked.canonical_table_id]
                :from     [[(t2/table-name :model/Table) :t]]
                :join     [[^:allow-subquery
                            {:select [:m.id :g.canonical_table_id
                                      [[:over [[:row_number]
                                               ^:allow-subquery {:partition-by :m.conformance_group_id
                                                                 :order-by     [[:m.name :desc]]}]]
                                       :row_num]]
                             :from   [[(t2/table-name :model/Table) :m]]
                             :join   [[(t2/table-name :model/TableConformanceGroup) :g]
                                      [:= :g.id :m.conformance_group_id]]
                             :where  [:and
                                      [:in :g.canonical_table_id %]
                                      [:= :g.schema_scope "INTRA_SCHEMA"]
                                      [:= :m.active true]
                                      [:= :m.visibility_type nil]
                                      [:= :m.closed_at nil]]}
                            :ranked]
                           [:and [:= :ranked.id :t.id] [:<= :ranked.row_num limit]]]
                :order-by [[:t.name :desc]]})
   canonical-table-ids))

(mu/defn fields-delegating-values-to
  "The columns needed to scan FieldValues, and the `:values_source_field_id`, of the active Fields of the Tables with
  `table-ids` that show the FieldValues of one of the Fields with `source-field-ids`."
  [table-ids        :- [:sequential ::lib.schema.id/table]
   source-field-ids :- [:sequential ::lib.schema.id/field]]
  (when (seq table-ids)
    (app-db/select-batched #(t2/select [:model/Field :name :id :base_type :effective_type :coercion_strategy
                                        :semantic_type :visibility_type :table_id :has_field_values :parent_id
                                        :nfc_path :values_source_field_id]
                                       :table_id [:in table-ids]
                                       :values_source_field_id [:in %]
                                       :active true)
                           source-field-ids)))

(mu/defn conformance-table
  "The columns that conformance grouping reads of the Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one [:model/Table :id :db_id :name :schema :visibility_type :conformance_group_id] :id table-id))

(mu/defn all-tables-of-conformance-groups :- [:sequential ::warehouse-schema.schema/table]
  "The Tables of the TableConformanceGroups with `group-ids`, the inactive ones too, in id order."
  [group-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/Table :conformance_group_id [:in %] {:order-by [[:id :asc]]}) group-ids))

(mu/defn grouped-tables-with-ids
  "The id, Database id and group id of the Tables with `table-ids` that are in a TableConformanceGroup."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select [:model/Table :id :db_id :conformance_group_id]
                                     :id [:in %]
                                     :conformance_group_id [:not= nil])
                         table-ids))

(mu/defn field-share-rows
  "The id, Table id and `is_shared` of the Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (app-db/select-batched #(t2/select [:model/Field :id :table_id :is_shared] :id [:in %]) field-ids))

(mu/defn tables-of-conformance-groups :- [:sequential ::warehouse-schema.schema/table]
  "The active Tables of the TableConformanceGroups with `group-ids`, in id order."
  [group-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/Table :conformance_group_id [:in %] :active true {:order-by [[:id :asc]]})
                         group-ids))

(mu/defn fields-with-ids :- [:sequential ::warehouse-schema.schema/field]
  "The Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (app-db/select-batched #(t2/select :model/Field :id [:in %]) field-ids))

(mu/defn shared-field-scan-tables
  "The Tables of other schemas to scan for the FieldValues of the Shared Fields of the Canonical Tables with
  `canonical-table-ids`: for each one, the `limit` active, visible, open Tables of other schemas that have a Shared Field
  showing the FieldValues of one of its Fields, each with the `:canonical_table_id`.

  WARNING: these Tables are in other schemas than the Canonical Table. Scan only the Fields of them that
  [[fields-delegating-values-to]] returns: the Shared Fields."
  [canonical-table-ids :- [:sequential ::lib.schema.id/table]
   limit               :- ms/PositiveInt]
  (app-db/select-batched
   #(t2/select :model/Table
               {:select   [:t.* :ranked.canonical_table_id]
                :from     [[(t2/table-name :model/Table) :t]]
                :join     [[^:allow-subquery
                            {:select [:m.id [:c.id :canonical_table_id]
                                      [[:over [[:row_number]
                                               ^:allow-subquery {:partition-by :c.id
                                                                 :order-by     [[:m.schema :asc] [:m.name :desc]]}]]
                                       :row_num]]
                             :from   [[(t2/table-name :model/Table) :m]]
                             :join   [[(t2/table-name :model/Table) :c] [:in :c.id %]]
                             :where  [:and
                                      [:= :m.active true]
                                      [:= :m.visibility_type nil]
                                      [:= :m.closed_at nil]
                                      (differs-clause :m.schema :c.schema)
                                      [:exists ^:allow-subquery
                                       {:select [[[:inline 1]]]
                                        :from   [[(t2/table-name :model/Field) :f]]
                                        :join   [[(t2/table-name :model/Field) :s] [:= :s.id :f.values_source_field_id]]
                                        :where  [:and
                                                 [:= :f.table_id :m.id]
                                                 [:= :s.table_id :c.id]
                                                 [:= :f.is_shared true]
                                                 [:= :f.active true]]}]]}
                            :ranked]
                           [:and [:= :ranked.id :t.id] [:<= :ranked.row_num limit]]]
                :order-by [[:t.schema :asc] [:t.name :desc]]})
   canonical-table-ids))

;;; ------------------------------------------- Table and Field API -------------------------------------------

(def ^:private group-summary-columns
  [:id :db_id :schema_scope :schema_name :axis :name_template :col_sig :member_count :canonical_table_id
   :declaration_id])

(mu/defn groups-with-ids
  "The summary columns of the TableConformanceGroups with `group-ids`."
  [group-ids :- [:set ms/PositiveInt]]
  (app-db/select-batched #(t2/select (into [:model/TableConformanceGroup] group-summary-columns) :id [:in %])
                         group-ids))

(mu/defn shard-groups-with-signatures
  "The summary columns of the `SHARD` TableConformanceGroups of the Databases with `database-ids` whose Field
  Signature is one of `col-sigs`."
  [database-ids :- [:set ::lib.schema.id/database]
   col-sigs     :- [:set :string]]
  (app-db/select-batched #(t2/select (into [:model/TableConformanceGroup] group-summary-columns)
                                     :db_id   [:in database-ids]
                                     :axis    "SHARD"
                                     :col_sig [:in %])
                         col-sigs))

(mu/defn shared-field-ids :- [:set ::lib.schema.id/field]
  "The ids, among `field-ids`, of the Shared Fields."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (or (app-db/select-batched-set #(t2/select-pks-set :model/Field :id [:in %] :is_shared true) field-ids)
      #{}))

;;; ------------------------------------------------ Inventory ------------------------------------------------

(mu/defn active-tables-for-database
  "The active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/Table :db_id database-id :active true))

(mu/defn active-top-level-fields-for-tables
  "The id, Table id, name and base type of the active, top-level Fields of the Tables with `table-ids` that are not
  sensitive or retired, in position order within each Table."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select [:model/Field :id :table_id :name :base_type :position]
                                     :table_id        [:in %]
                                     :active          true
                                     :parent_id       nil
                                     :visibility_type [:not-in ["sensitive" "retired"]]
                                     {:order-by [[:table_id :asc] [:position :asc] [:name :asc]]})
                         table-ids))

(mu/defn canonical-table-ids-of-groups :- [:map-of ms/PositiveInt ::lib.schema.id/table]
  "The id of the Canonical Table of each of the TableConformanceGroups with `group-ids` that has one, by group id."
  [group-ids :- [:set ms/PositiveInt]]
  (app-db/select-batched-map #(t2/select-pk->fn :canonical_table_id :model/TableConformanceGroup
                                                :id                 [:in %]
                                                :canonical_table_id [:not= nil])
                             group-ids))

(mu/defn table-ids-with-restricted-fields :- [:set ::lib.schema.id/table]
  "The ids, among `table-ids`, of the Tables that have an active, top-level Field that is sensitive or retired."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (into #{}
        (map :table_id)
        (app-db/select-batched #(t2/query {:select-distinct [:table_id]
                                           :from            [(t2/table-name :model/Field)]
                                           :where           [:and
                                                             [:in :table_id %]
                                                             [:= :active true]
                                                             [:= :parent_id nil]
                                                             [:in :visibility_type ["sensitive" "retired"]]]})
                               table-ids)))

;;; ------------------------------------------------ Group API ------------------------------------------------

(mu/defn groups-of-database
  "The summary columns of the TableConformanceGroups of the Database with `database-id`, in id order."
  [database-id :- ::lib.schema.id/database]
  (t2/select (into [:model/TableConformanceGroup] group-summary-columns)
             :db_id database-id
             {:order-by [[:id :asc]]}))

(mu/defn group
  "The summary columns of the TableConformanceGroup with `group-id`, or nil."
  [group-id :- ms/PositiveInt]
  (t2/select-one (into [:model/TableConformanceGroup] group-summary-columns) :id group-id))

(mu/defn tables-with-ids :- [:sequential ::warehouse-schema.schema/table]
  "The Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select :model/Table :id [:in %]) table-ids))

(mu/defn open-table-counts :- [:map-of ms/PositiveInt :int]
  "The number of active Tables with no `closed_at` of each of the TableConformanceGroups with `group-ids` that has any,
  by group id."
  [group-ids :- [:sequential ms/PositiveInt]]
  (into {}
        (map (juxt :group_id :open_count))
        (app-db/select-batched #(t2/query {:select   [[:conformance_group_id :group_id] [[:count :*] :open_count]]
                                           :from     [(t2/table-name :model/Table)]
                                           :where    [:and
                                                      [:in :conformance_group_id %]
                                                      [:= :active true]
                                                      [:= :closed_at nil]]
                                           :group-by [:conformance_group_id]})
                               group-ids)))

(mu/defn close-rule :- [:maybe ::warehouse-schema.schema/table-close-rule]
  "The TableCloseRule of the Database with `database-id` for the Name Template `name-template`, or nil."
  [database-id   :- ::lib.schema.id/database
   name-template :- :string]
  (t2/select-one :model/TableCloseRule :db_id database-id :name_template name-template))

;;; --------------------------------------------- Declaration API ---------------------------------------------

(mu/defn declaration :- [:maybe ::warehouse-schema.schema/table-group-declaration]
  "The TableGroupDeclaration with `declaration-id`, or nil."
  [declaration-id :- ms/PositiveInt]
  (t2/select-one :model/TableGroupDeclaration :id declaration-id))

(mu/defn group-ids-of-declarations :- [:sequential [:map [:id ms/PositiveInt] [:declaration_id ms/PositiveInt]]]
  "The `:id` and `:declaration_id` of the TableConformanceGroups made from the declarations with `declaration-ids`, in
  id order."
  [declaration-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select [:model/TableConformanceGroup :id :declaration_id]
                                     :declaration_id [:in %]
                                     {:order-by [[:id :asc]]})
                         declaration-ids))
