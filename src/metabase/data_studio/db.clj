(ns ^{:instrument/args true} metabase.data-studio.db
  "Application database queries for the data studio module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private TableSelectors
  "A map of `:database_ids`, `:schema_ids`, and/or `:table_ids` picking out a set of Tables."
  [:map {:closed true}
   [:database_ids {:optional true} [:or [:set ::lib.schema.id/database] [:sequential ::lib.schema.id/database]]]
   [:schema_ids   {:optional true} [:or [:set :string] [:sequential :string]]]
   [:table_ids    {:optional true} [:or [:set ::lib.schema.id/table] [:sequential ::lib.schema.id/table]]]])

(defn- table-column
  "The key of `column` qualified with the app-DB table name of `:model/Table`, such as `:metabase_table.id`."
  [column]
  (u/qualified-key (t2/table-name :model/Table) column))

(defn- table-selectors-where
  "The `:where` clause for the Tables picked out by `selectors`, a map of `:database_ids`, `:schema_ids`,
  and/or `:table_ids`."
  [{:keys [database_ids table_ids schema_ids]}]
  (let [schema-expr (fn [s]
                      (let [[schema-db-id schema-name] (str/split s #"\:")]
                        [:and
                         [:= (table-column :db_id) (parse-long schema-db-id)]
                         [:= (table-column :schema) schema-name]]))]
    (cond-> [:or false]
      (seq database_ids) (conj [:in (table-column :db_id) (sort database_ids)])
      (seq table_ids)    (conj [:in (table-column :id)    (sort table_ids)])
      (seq schema_ids)   (conj (into [:or] (map schema-expr) (sort schema_ids))))))

(defn- select-by-selectors
  "The rows, each once by `:id`, that `select-fn` returns for the `:where` clause of each partition of each list of
  `selectors`."
  [select-fn selectors]
  (into []
        (comp (mapcat (fn [[k values]]
                        (app-db/select-batched #(select-fn (table-selectors-where {k %})) values)))
              (m/distinct-by :id))
        selectors))

(mu/defn fk-remapped-table-ids-for-tables
  "The `:table_id`s reached through external Dimensions from the Tables with `table-ids`, reading the Table id
  of the `input-table-id` column and returning that of the `output-table-id` column, excluding ids already in
  `exclude-table-ids`."
  [input-table-id     :- :keyword
   output-table-id    :- :keyword
   table-ids          :- [:set ::lib.schema.id/table]
   exclude-table-ids  :- [:set ::lib.schema.id/table]]
  (eduction (comp (mapcat #(t2/reducible-query {:select [[output-table-id :table_id]]
                                                :from   [[(t2/table-name :model/Dimension) :dim]]
                                                :join   [[(t2/table-name :model/Field) :source_field]
                                                         [:= :dim.field_id :source_field.id]
                                                         [(t2/table-name :model/Field) :target_field]
                                                         [:= :dim.human_readable_field_id :target_field.id]]
                                                :where  [:and
                                                         [:= :dim.type "external"]
                                                         [:in input-table-id %]]}))
                  (remove (comp exclude-table-ids :table_id)))
            (app-db/select-partitions table-ids)))

(mu/defn fk-remapped-table-ids-for-selectors
  "The `:table_id`s reached through external Dimensions from the Tables picked out by `selectors`, reading the
  Table id of the `input-table-id` column and returning that of the `output-table-id` column, excluding Tables
  also picked out by `selectors`."
  [input-table-id  :- :keyword
   output-table-id :- :keyword
   selectors       :- TableSelectors]
  (let [where (table-selectors-where selectors)]
    (t2/reducible-query {:select [[output-table-id :table_id]]
                         :from   [[(t2/table-name :model/Dimension) :dim]]
                         :join   [[(t2/table-name :model/Field) :source_field]
                                  [:= :dim.field_id :source_field.id]
                                  [(t2/table-name :model/Field) :target_field]
                                  [:= :dim.human_readable_field_id :target_field.id]]
                         :where  [:and
                                  [:= :dim.type "external"]
                                  [:in input-table-id ^:allow-subquery
                                   {:select [:id] :from [(t2/table-name :model/Table)] :where where}]
                                  [:not [:exists ^:allow-subquery
                                         {:select [1]
                                          :from   [(t2/table-name :model/Table)]
                                          :where  [:and where [:= (table-column :id) output-table-id]]}]]]})))

(mu/defn databases
  "The Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(t2/select :model/Database :id [:in %]) database-ids))

(mu/defn tables-matching-selectors
  "The Tables picked out by `selectors`, a map of `:database_ids`, `:schema_ids`, and/or `:table_ids`."
  [selectors :- TableSelectors]
  (select-by-selectors #(t2/select :model/Table {:where %}) selectors))

(mu/defn tables-matching-selectors-in-id-order
  "The Tables picked out by `selectors`, in id order."
  [selectors :- TableSelectors]
  (vec (sort-by :id (select-by-selectors #(t2/select :model/Table {:where %, :order-by [[:id]]}) selectors))))

(mu/defn tables
  "The Tables with `table-ids`."
  [table-ids :- [:set ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select :model/Table :id [:in %]) table-ids))

(def ^:private selection-columns
  "The select list for the id, database, name, display name, schema, and published flag of a Table, for a query with
  [[settings-join]], where the flag is nil when the settings do not set it."
  [:model/Table :id :db_id :name :display_name :schema :s.is_published])

(defn- settings-join
  "The `:left-join` value that joins the TableUserSettings of each Table as `s`."
  []
  [[(t2/table-name :model/TableUserSettings) :s] [:= :s.table_id (table-column :id)]])

(mu/defn selection-columns-for-selectors
  "Up to `limit` id, database, name, display name, schema, and published flag (nil when not set) of the Tables picked
  out by `selectors`."
  [selectors :- TableSelectors
   limit     :- ms/PositiveInt]
  (into [] (take limit) (select-by-selectors #(t2/select selection-columns {:left-join (settings-join), :where %, :limit limit})
                                             selectors)))

(mu/defn selection-columns-for-tables
  "The id, database, name, display name, schema, and published flag (nil when not set) of the Tables with `table-ids`."
  [table-ids :- [:set ::lib.schema.id/table]]
  (app-db/select-batched #(t2/select selection-columns {:left-join (settings-join), :where [:in (table-column :id) %]})
                         table-ids))
