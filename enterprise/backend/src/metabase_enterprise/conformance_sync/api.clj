(ns metabase-enterprise.conformance-sync.api
  "`/api/ee/conformance-sync/` routes: the text inventory of a Database, its Conformance Groups, the close rules of
  their Name Templates, and the declarations of partitioned Tables and shards."
  (:require
   [metabase-enterprise.conformance-sync.core :as conformance]
   [metabase-enterprise.conformance-sync.db :as conformance-sync.db]
   [metabase-enterprise.conformance-sync.declaration :as declaration]
   [metabase-enterprise.conformance-sync.inventory :as inventory]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.api.util.handlers :as handlers]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.table-close-rule :as table-close-rule]
   [metabase.warehouse-schema.table :as schema.table]
   [metabase.warehouses.core :as warehouses]))

(set! *warn-on-reflection* true)

;;; ----------------------------------------- GET /database/:id/inventory -----------------------------------------

(mr/def ::inventory
  [:map {:closed true}
   [:inventory         {:description "The compressed text inventory of the schemas, tables and columns."} :string]
   [:schemas           {:description "Number of schemas in the inventory."} :int]
   [:tables            {:description "Number of tables in the inventory."} :int]
   [:entries           {:description "Number of table lines in the text. One line can stand for many tables."} :int]
   [:estimated_tokens  {:description "Length of the text in characters, divided by four."} :int]
   [:signatures_folded {:description "True when column types were left out to fit max-tokens."} :boolean]
   [:truncated         {:description "True when lines were cut from the end to fit max-tokens."} :boolean]])

(defn- inventory-field-sources
  "A function from each of `tables` to the id of the Table whose Fields the inventory reads for it.

  The Fields of a Conformance Group are read once, from its Canonical Table, and not once for each Member Table. A
  Table is read itself when it is in no group, when it or the Canonical Table has a sensitive or retired Field, because
  those are set for each Table, or when a sandbox of the current user applies to it, because a sandbox hides columns by
  Field id."
  [tables]
  (let [group->canonical (conformance-sync.db/canonical-table-ids-of-groups
                          (into #{} (keep :conformance_group_id) tables))
        canonical-id     (fn [table] (some-> (:conformance_group_id table) group->canonical))
        members          (filter #(when-let [id (canonical-id %)] (not= id (:id %))) tables)
        restricted?      (conformance-sync.db/table-ids-with-restricted-fields
                          (into [] (comp (mapcat (juxt :id canonical-id)) (distinct)) members))
        sandboxed?       (into #{} (map :table_id) (perms/sandboxes-for-user))]
    (fn [{:keys [id] :as table}]
      (let [canonical (canonical-id table)]
        (if (and canonical
                 (not (restricted? id))
                 (not (restricted? canonical))
                 (not (sandboxed? id)))
          canonical
          id)))))

(defn- apply-sandbox-column-filter
  "Remove from each table in `tables` the fields that the current user's column-restricting sandbox hides."
  [tables]
  (let [fields-by-table (into {} (map (juxt :id :fields)) tables)
        filtered        (schema.table/batch-filter-sandboxed-fields fields-by-table)]
    (mapv (fn [t] (assoc t :fields (get filtered (:id t) (:fields t)))) tables)))

(defn- inventory-tables
  "The Tables of Database `id` that the current user can read, each with the `:fields` the user can see. The Member
  Tables of a Conformance Group share the Fields read from their Canonical Table; see [[inventory-field-sources]]."
  [id include-hidden?]
  (let [tables           (cond->> (mi/readable (conformance-sync.db/active-tables-for-database id))
                           (not include-hidden?) (remove :visibility_type)
                           true                  vec)
        source-id        (inventory-field-sources tables)
        table-id->fields (group-by :table_id (conformance-sync.db/active-top-level-fields-for-tables
                                              (into [] (comp (map source-id) (distinct)) tables)))]
    (apply-sandbox-column-filter
     (for [table tables]
       (assoc table :fields (get table-id->fields (source-id table) []))))))

(api.macros/defendpoint :get "/database/:id/inventory" :- ::inventory
  "A compressed text inventory of the schemas, tables and columns of a `Database`, made to fit in the context window
  of an LLM. It holds the same structure as `GET /api/database/:id/metadata` in far fewer tokens: tables with the same
  columns whose names differ only in a number or a date are written as one template, schemas with the same tables
  are written once, and similar schemas are written as differences from a shared base.

  Only tables the current user can read are included, without sensitive columns. Hidden tables are left out unless
  `include-hidden=true`.

  When the text is longer than `max-tokens`, column types are left out first (`signatures_folded`), then lines are cut
  from the end (`truncated`)."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::lib.schema.id/database]]
   {:keys [include-hidden max-tokens]}
   :- [:map {:closed true}
       [:include-hidden {:default false} [:maybe ms/BooleanValue]]
       [:max-tokens     {:default inventory/default-max-tokens} ms/PositiveInt]]]
  (let [db (warehouses/get-database id)]
    (inventory/inventory (:name db)
                         (inventory-tables id (boolean include-hidden))
                         :max-tokens max-tokens)))

;;; ------------------------------------------------- Groups -------------------------------------------------

(mr/def ::close-rule
  [:map {:closed true}
   [:mode  [:enum "LAST_N" "LOOKBACK"]]
   [:value ms/PositiveInt]])

(mr/def ::group
  [:map {:closed true}
   [:id                 ms/PositiveInt]
   [:axis               [:maybe [:enum "PARTITION" "SHARD"]]]
   [:schema_scope       [:enum "INTRA_SCHEMA" "CROSS_SCHEMA"]]
   [:name_template      :string]
   [:member_count       :int]
   [:canonical_table_id {:description "The Canonical Table, or nil when the current user cannot read it."}
    [:maybe ::lib.schema.id/table]]
   [:canonical_schema   {:description "The schema of the Canonical Table."} [:maybe :string]]
   [:schema             {:description "The schema of an INTRA_SCHEMA group, nil for a CROSS_SCHEMA group."}
    [:maybe :string]]
   [:ordered_parameter  {:description "The placeholder whose values order the Tables, when the group can have a close rule."}
    [:maybe [:enum "DATE" "YYYY_MM" "NUM"]]]
   [:close_rule         {:description "The close rule of the Name Template in the Database, or nil."}
    [:maybe ::close-rule]]
   [:open_count         {:description "The number of member Tables with no closed_at."} :int]
   [:declaration_id     {:description "The declaration that sync made the group from, or nil."} [:maybe ms/PositiveInt]]])

(mr/def ::schema-set
  [:map {:closed true}
   [:label          :string]
   [:declaration_id {:description "The SHARD declaration of the set, or nil for a set that sync found by itself."}
    [:maybe ms/PositiveInt]]
   [:schemas   [:sequential [:maybe :string]]]
   [:group_ids [:sequential ms/PositiveInt]]])

(mr/def ::groups
  [:map {:closed true}
   [:groups      [:sequential ::group]]
   [:schema_sets [:sequential ::schema-set]]])

(mr/def ::group-with-tables
  [:merge
   ::group
   [:map {:closed true}
    [:tables [:sequential [:map {:closed true}
                           [:id           ::lib.schema.id/table]
                           [:schema       [:maybe :string]]
                           [:name         :string]
                           [:display_name [:maybe :string]]
                           [:closed_at    [:maybe ms/TemporalInstant]]]]]]])

(def ^:private cluster conformance/cluster)

(defn- member-group-ids
  "The ids of the groups among `db-groups`, the groups of the Database of `group`, whose Tables are the member Tables
  of `group`. The Tables of a `CROSS_SCHEMA` group point to the `INTRA_SCHEMA` group of their schema when their schema
  has one, so its member Tables are those of every group of its cluster. The member Tables of an `INTRA_SCHEMA` group
  point to it."
  [group db-groups]
  (if (= conformance/cross-schema (:schema_scope group))
    (into [] (comp (filter #(= (cluster group) (cluster %))) (map :id)) db-groups)
    [(:id group)]))

(defn- closable?
  "True if `group` can have a close rule: a `PARTITION` group, or a `CROSS_SCHEMA` group whose cluster holds a
  `PARTITION` group, among `db-groups`, the groups of its Database."
  [group db-groups]
  (or (= conformance/partition-axis (:axis group))
      (and (= conformance/cross-schema (:schema_scope group))
           (boolean (some #(and (= (cluster group) (cluster %)) (= conformance/partition-axis (:axis %))) db-groups)))))

(defn- group-ordered-parameter
  "The ordered parameter of the Name Template of `group` when the group can have a close rule, else nil."
  [group db-groups]
  (when (closable? group db-groups)
    (conformance/ordered-parameter (:name_template group))))

(defn- present-group
  "The API map of `group`, a summary row of a TableConformanceGroup. `context` holds `:db-groups`, all the groups of
  its Database, `:id->canonical`, the Canonical Tables that the current user can read by id, `:rules`, the close
  rules of the Database by Name Template, and `:open-counts`, the number of open Tables by group id."
  [group {:keys [db-groups id->canonical rules open-counts]}]
  (let [parameter (group-ordered-parameter group db-groups)]
    {:id                 (:id group)
     :axis               (:axis group)
     :schema_scope       (:schema_scope group)
     :name_template      (:name_template group)
     :member_count       (:member_count group)
     :canonical_table_id (:id (id->canonical (:canonical_table_id group)))
     :canonical_schema   (:schema (id->canonical (:canonical_table_id group)))
     :schema             (when (= conformance/intra-schema (:schema_scope group)) (:schema_name group))
     :ordered_parameter  parameter
     :close_rule         (when parameter
                           (some-> (rules (:name_template group)) (select-keys [:mode :value])))
     :open_count         (transduce (map #(get open-counts % 0)) + 0 (member-group-ids group db-groups))
     :declaration_id     (:declaration_id group)}))

(defn- group-context
  "The `context` of [[present-group]] for `groups`, some of `db-groups`, the groups of one Database, with the Canonical
  Tables `id->canonical`."
  [db-groups groups id->canonical]
  (let [database-id (:db_id (first db-groups))]
    {:db-groups     db-groups
     :id->canonical id->canonical
     :rules         (if database-id
                      (u/index-by :name_template (conformance-sync.db/close-rules database-id))
                      {})
     :open-counts   (conformance-sync.db/open-table-counts
                     (into [] (comp (mapcat #(member-group-ids % db-groups)) (distinct)) groups))}))

(defn- schema-set-label
  "The label of the sorted schema names `schemas`: the name of a single schema, else their longest common prefix and
  `*` when the prefix has 3 or more characters, else the first schema and the number of the others."
  [schemas]
  (let [names  (map str schemas)
        prefix (conformance/common-prefix names)]
    (cond
      (not (next names))      (first names)
      (>= (count prefix) 3)   (str prefix "*")
      :else                   (format "%s and %d more" (first names) (dec (count names))))))

(defn- schema-sets
  "The sets of schemas that hold the same `SHARD` groups among `groups`, each with its label and the ids of those
  groups, sorted by label. The schemas of a `SHARD` group are those of the member Tables of every group of its
  cluster, among `db-groups`, that the current user can read; see [[member-group-ids]]. The `SHARD` groups of one declaration are one set, labelled
  with the pattern of the declaration, or its name when it has none; `id->declaration` holds the declarations of the
  Database by id."
  [groups db-groups id->declaration]
  (let [shards          (filterv #(= conformance/shard-axis (:axis %)) groups)
        id->members     (into {} (map (juxt :id #(member-group-ids % db-groups))) shards)
        ;; only the schemas of the member Tables that the current user can read
        member->schemas (when (seq shards)
                          (update-vals (group-by :conformance_group_id
                                                 (mi/readable (conformance-sync.db/tables-of-conformance-groups
                                                               (into [] (comp (mapcat val) (distinct)) id->members))))
                                       #(distinct (map :schema %))))
        schemas-of      (fn [group-ids]
                          (vec (sort-by str (distinct (mapcat (comp #(mapcat member->schemas %) id->members)
                                                              group-ids)))))
        ;; a declared set is keyed by its declaration, a set that sync found by its schemas
        set-key         (fn [{:keys [id declaration_id]}]
                          (if declaration_id [:declaration declaration_id] [:schemas (schemas-of [id])]))]
    (->> (group-by set-key shards)
         (keep (fn [[[set-kind declaration-id] set-groups]]
                 (let [ids     (vec (sort (map :id set-groups)))
                       schemas (schemas-of ids)]
                   (when (seq schemas)
                     (if (= :declaration set-kind)
                       (let [{:keys [pattern] declaration-name :name} (id->declaration declaration-id)]
                         {:label          (or pattern declaration-name (schema-set-label schemas))
                          :declaration_id declaration-id
                          :schemas        schemas
                          :group_ids      ids})
                       {:label          (schema-set-label schemas)
                        :declaration_id nil
                        :schemas        schemas
                        :group_ids      ids})))))
         (sort-by (juxt :label :declaration_id))
         vec)))

(defn- readable-canonical-tables
  "A map from id to Table of the Canonical Tables of `groups` that the current user can read."
  [groups]
  (let [ids (into [] (comp (keep :canonical_table_id) (distinct)) groups)]
    (if (empty? ids)
      {}
      (u/index-by :id (mi/readable (conformance-sync.db/tables-with-ids ids))))))

(api.macros/defendpoint :get "/database/:id/groups" :- ::groups
  "The Conformance Groups of a `Database` whose Canonical Table the current user can read, and the sets of schemas that
  hold the same `SHARD` groups. The groups that sync made from one `SHARD` declaration are one set."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::lib.schema.id/database]]]
  (warehouses/get-database id)
  (let [groups        (conformance-sync.db/groups-of-database id)
        id->canonical (readable-canonical-tables groups)
        listed        (filterv (comp id->canonical :canonical_table_id) groups)
        context       (group-context groups listed id->canonical)]
    {:groups      (mapv #(present-group % context) listed)
     :schema_sets (schema-sets listed groups (u/index-by :id (conformance-sync.db/declarations id)))}))

(defn- group-map
  "The API map of the one `group`, all the groups of its Database being `db-groups`."
  [group db-groups]
  (present-group group (group-context db-groups [group] (readable-canonical-tables [group]))))

(defn- member-tables
  "The active member Tables of `group`, among the groups `db-groups` of its Database, sorted by schema then name."
  [group db-groups]
  (->> (conformance-sync.db/tables-of-conformance-groups (member-group-ids group db-groups))
       (sort-by (juxt (comp str :schema) :name))))

(api.macros/defendpoint :get "/group/:id" :- ::group-with-tables
  "A Conformance Group and its active member Tables that the current user can read, sorted by schema then name. The
  member Tables of a `CROSS_SCHEMA` group are the Tables of every group with its Name Template and columns, including
  the Tables of the `INTRA_SCHEMA` group of each schema."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [group     (api/check-404 (conformance-sync.db/group id))
        db-groups (conformance-sync.db/groups-of-database (:db_id group))
        tables    (mi/readable (member-tables group db-groups))]
    (api/check-404 (seq tables))
    (assoc (group-map group db-groups)
           :tables (mapv #(select-keys % [:id :schema :name :display_name :closed_at]) tables))))

(defn- check-can-close
  "Throw unless the current user can set the close rule of the Name Template of `group`, among `db-groups`, the groups
  of its Database:

  - 403 unless the user manages the metadata of every Table of every group of the Database with that Name Template,
    since the rule applies to all of them
  - 400 when the group is not a `PARTITION` group or a `SHARD` group over `PARTITION` groups
  - 400 when the Name Template has no ordered parameter
  - 400 for a `LOOKBACK` rule on a `{NUM}` parameter"
  [group db-groups {:keys [mode]}]
  (let [template-ids (into [] (comp (filter #(= (:name_template group) (:name_template %))) (map :id)) db-groups)
        ;; with the inactive Tables: a group whose Tables are all inactive still needs the permission
        tables       (conformance-sync.db/all-tables-of-conformance-groups template-ids)]
    (api/check-403 (and (seq tables) (declaration/can-manage-all? tables)))
    (api/check-400 (closable? group db-groups)
                   (tru "Only a group of partition tables can close tables."))
    (let [parameter (conformance/ordered-parameter (:name_template group))]
      (api/check-400 parameter
                     (tru "The name template of this group has no date, month or number that orders its tables."))
      (api/check-400 (or (not= "LOOKBACK" mode) (not= "NUM" parameter))
                     (tru "A look-back window needs a date or a month in the name template.")))))

(defn- save-close-rule!
  "Store the close rule `{:mode :value}` of the Name Template `name-template` in the Database with `database-id`, or
  delete it when `mode` is nil."
  [database-id name-template {:keys [mode value]}]
  (let [stored (conformance-sync.db/close-rule database-id name-template)]
    (cond
      (nil? mode)
      (when stored
        (table-close-rule/delete-table-close-rules! [(:id stored)]))

      stored
      (table-close-rule/update-table-close-rules! [{:id (:id stored) :mode mode :value value}])

      :else
      (table-close-rule/create-table-close-rules! [{:db_id database-id :name_template name-template
                                                    :mode mode :value value}]))))

(api.macros/defendpoint :put "/group/:id/close-rule" :- ::group
  "Set which Tables of the Name Template of a Conformance Group stay open, in every schema of its Database. `LAST_N`
  keeps open the `value` Tables with the largest values of the date, month or number of the Name Template.
  `LOOKBACK` keeps open the Tables of the last `value` days (`{DATE}`) or months (`{YYYY_MM}`), UTC. A body with a
  null `mode` removes the rule, which opens all Tables.

  Sync does not read a closed Table. The change takes effect at the next sync; this endpoint runs no sync."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [mode value] :as body} :- [:map {:closed true}
                                     [:mode  [:maybe [:enum "LAST_N" "LOOKBACK"]]]
                                     [:value {:optional true} [:maybe ms/PositiveInt]]]]
  (let [group     (api/check-404 (conformance-sync.db/group id))
        db-groups (conformance-sync.db/groups-of-database (:db_id group))]
    (check-can-close group db-groups body)
    (api/check-400 (or (nil? mode) (some? value)) (tru "A close rule needs a value."))
    (save-close-rule! (:db_id group) (:name_template group) {:mode mode :value value})
    (group-map group db-groups)))

;;; ------------------------------------------------ Declarations ------------------------------------------------

(mr/def ::kind [:enum "PARTITION" "SHARD"])

(mr/def ::declaration
  [:map {:closed true}
   [:id              ms/PositiveInt]
   [:db_id           ::lib.schema.id/database]
   [:kind            ::kind]
   [:name            :string]
   [:schema          {:description "The schema of the Tables of a PARTITION declaration, else nil."} [:maybe :string]]
   [:pattern         [:maybe :string]]
   [:auto_add        :boolean]
   [:table_ids       {:description "The declared Tables of a PARTITION declaration, else empty."}
    [:sequential ::lib.schema.id/table]]
   [:schemas         {:description "The declared schemas of a SHARD declaration, else empty."} [:sequential :string]]
   [:sample_table_id [:maybe ::lib.schema.id/table]]
   [:sample_schema   [:maybe :string]]
   [:group_ids       {:description "The groups that sync made from the declaration."} [:sequential ms/PositiveInt]]])

(mr/def ::preview-member
  [:map {:closed true}
   [:table_id     {:optional true} ::lib.schema.id/table]
   [:schema       [:maybe :string]]
   [:name         {:optional true} :string]
   [:display_name {:optional true} [:maybe :string]]
   [:selected     {:description "False for a member that joins through the pattern only."} :boolean]
   [:same_columns :boolean]
   [:differences  [:sequential :string]]])

(mr/def ::preview
  [:map {:closed true}
   [:name            [:maybe :string]]
   [:schema          [:maybe :string]]
   [:pattern         [:maybe :string]]
   [:key_kind        [:maybe [:enum "DATE" "YYYY_MM" "NUM" "KEY"]]]
   [:members         [:sequential ::preview-member]]
   [:sample_table_id [:maybe ::lib.schema.id/table]]
   [:sample_schema   [:maybe :string]]
   [:tables          {:optional true} [:sequential [:map {:closed true}
                                                    [:name         :string]
                                                    [:same_columns :boolean]]]]
   [:errors          [:sequential :string]]])

(def ^:private declaration-body-keys
  "The keys of a declaration body that both POST and PUT take."
  [[:name            ms/NonBlankString]
   [:pattern         {:optional true} [:maybe :string]]
   [:auto_add        {:optional true} [:maybe :boolean]]
   [:table_ids       {:optional true} [:maybe [:sequential ::lib.schema.id/table]]]
   [:schemas         {:optional true} [:maybe [:sequential :string]]]
   [:sample_table_id {:optional true} [:maybe ::lib.schema.id/table]]
   [:sample_schema   {:optional true} [:maybe :string]]])

(api.macros/defendpoint :post "/declaration/preview" :- ::preview
  "What the form of a declaration shows, written to nothing: the suggested name, pattern (when the body has none) and
  sample, the members with their differences from the sample (the selected ones, then those that join through the
  pattern only), and the errors that keep the declaration from being saved. An empty `pattern` means none. For a
  `SHARD` declaration, also the Tables of the shards. 403 unless the current user manages the metadata of every Table
  named or shown, with those that join through the pattern."
  [_route-params
   _query-params
   {:keys [db_id] :as body} :- [:map {:closed true}
                                [:db_id           ::lib.schema.id/database]
                                [:kind            ::kind]
                                [:table_ids       {:optional true} [:maybe [:sequential ::lib.schema.id/table]]]
                                [:schemas         {:optional true} [:maybe [:sequential :string]]]
                                [:pattern         {:optional true} [:maybe :string]]
                                [:declaration_id  {:optional true} [:maybe ms/PositiveInt]]
                                [:sample_table_id {:optional true} [:maybe ::lib.schema.id/table]]
                                [:sample_schema   {:optional true} [:maybe :string]]]]
  (warehouses/get-database db_id)
  (declaration/check-can-manage body)
  (u/prog1 (declaration/preview body true)
    (declaration/check-can-manage-preview db_id (:kind body) <>)))

(api.macros/defendpoint :get "/declaration" :- [:sequential ::declaration]
  "The declarations of a Database whose Tables the current user can all manage, in id order."
  [_route-params
   {:keys [db-id]} :- [:map {:closed true}
                       [:db-id ::lib.schema.id/database]]]
  (warehouses/get-database db-id)
  (declaration/present (declaration/manageable db-id (conformance-sync.db/declarations db-id))))

(defn- stored-declaration
  "The stored declaration with `id`: 404 when there is none, 403 unless the current user manages all its Tables."
  [id]
  (let [stored (api/check-404 (conformance-sync.db/declaration id))]
    (declaration/check-can-manage-stored stored)
    stored))

(api.macros/defendpoint :get "/declaration/:id" :- ::declaration
  "One declaration."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (first (declaration/present [(stored-declaration id)])))

(api.macros/defendpoint :post "/declaration" :- ::declaration
  "Declare that Tables of one schema are the partitions of one Table (`PARTITION`, with `table_ids`), or that schemas
  are shards (`SHARD`, with `schemas`), then make its groups at once, with no warehouse query. An empty `pattern`
  means none. 400 with the errors of `POST /declaration/preview`, or when a Table or schema is in another
  declaration; 403 unless the current user manages the metadata of every Table named."
  [_route-params
   _query-params
   {:keys [db_id] :as body} :- (into [:map {:closed true}
                                      [:db_id ::lib.schema.id/database]
                                      [:kind  ::kind]]
                                     declaration-body-keys)]
  (warehouses/get-database db_id)
  (declaration/check-can-manage body)
  (declaration/create! body))

(api.macros/defendpoint :put "/declaration/:id" :- ::declaration
  "Change a declaration, then make its groups again at once. A key the body leaves out keeps its value. Errors as for
  `POST /declaration`; 403 also unless the current user manages every Table the declaration named before."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- (into [:map {:closed true}] (update declaration-body-keys 0 (fn [[k schema]] [k {:optional true} schema])))]
  (let [stored (stored-declaration id)]
    (declaration/check-can-manage (merge (declaration/stored->body stored) body))
    (declaration/update! stored body)))

(api.macros/defendpoint :delete "/declaration/:id" :- ::api/generic-204-no-content
  "Delete a declaration. Its groups are deleted at once, and its Tables are grouped by sync alone again."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (declaration/delete! (stored-declaration id))
  api/generic-204-no-content)

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/conformance-sync` routes."
  (handlers/routes
   (api.macros/ns-handler *ns* +auth)))
