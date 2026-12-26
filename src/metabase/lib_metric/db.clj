(ns ^{:instrument/args true} metabase.lib-metric.db
  "Application database queries for the lib metric module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn field-search-columns
  "The id, `has_field_values`, base type and effective type of the Fields with `field-ids`."
  [field-ids :- [:set ::lib.schema.id/field]]
  (app-db/select-batched #(t2/select [:model/Field :id :has_field_values :base_type :effective_type] :id [:in %])
                         field-ids))

(mu/defn field-names :- [:map-of ::lib.schema.id/field :string]
  "The names of the Fields with `field-ids`, by id."
  [field-ids :- [:set ::lib.schema.id/field]]
  (app-db/select-batched-map #(t2/select-pk->fn :name :model/Field :id [:in %]) field-ids))

(mu/defn card-table-and-database-id
  "The `:table_id` and `:database_id` of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one [:model/Card :table_id :database_id] :id card-id))

(mu/defn table-database-id
  "The Database id of the Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one-fn :db_id :model/Table :id table-id))

(def ^:private metadata-spec-list-keys
  "The keys of a metadata spec that hold lists, which reads bind in partitions."
  [:id :name :table-ids :card-ids])

(defn- metric-where
  "The `:where` map for the metric Cards picked out by `metadata-spec` (its `:id`, `:name`,
  `:table-ids`, and `:card-ids` keys), or unarchived ones when neither `:id` nor `:name` is given."
  [{id-set :id, name-set :name, :keys [table-ids card-ids]}]
  (let [active-only? (not (or id-set name-set))]
    (reduce sql.helpers/where {}
            (cond-> [[:= :type "metric"]]
              id-set       (conj [:in :id id-set])
              name-set     (conj [:in :name name-set])
              table-ids    (conj [:in :table_id table-ids])
              table-ids    (conj [:= :source_card_id nil])
              card-ids     (conj [:in :source_card_id card-ids])
              active-only? (conj [:= :archived false])))))

(mu/defn metrics
  "The metric Cards (`:metadata/metric`) picked out by `metadata-spec`."
  [metadata-spec :- [:map {:closed true}
                     [:lib/type  {:optional true} [:= :metadata/metric]]
                     [:id        {:optional true} [:maybe [:set ms/PositiveInt]]]
                     [:name      {:optional true} [:maybe [:set :string]]]
                     [:table-ids {:optional true} [:maybe [:set ::lib.schema.id/table]]]
                     [:card-ids  {:optional true} [:maybe [:set ::lib.schema.id/card]]]]]
  (app-db/select-batched-by-keys #(t2/select :metadata/metric (h2x/assert-map-or-nil! (metric-where %)))
                                 metadata-spec metadata-spec-list-keys))

(defn- measure-where
  "The `:where` map for the `:metadata/measure` rows picked out by `metadata-spec` (its `:id`, `:name`, and
  `:table-ids` keys), or unarchived ones when neither `:id` nor `:name` is given."
  [{id-set :id, name-set :name, :keys [table-ids]}]
  (let [active-only? (not (or id-set name-set))]
    (reduce sql.helpers/where {}
            (cond-> []
              id-set       (conj [:in :measure/id id-set])
              name-set     (conj [:in :measure/name name-set])
              table-ids    (conj [:in :measure/table_id table-ids])
              active-only? (conj [:= :measure/archived false])))))

(mu/defn measures
  "The `:metadata/measure` rows picked out by `metadata-spec`."
  [metadata-spec :- [:map {:closed true}
                     [:lib/type  {:optional true} [:= :metadata/measure]]
                     [:id        {:optional true} [:maybe [:set ms/PositiveInt]]]
                     [:name      {:optional true} [:maybe [:set :string]]]
                     [:table-ids {:optional true} [:maybe [:set ::lib.schema.id/table]]]]]
  (app-db/select-batched-by-keys #(t2/select :metadata/measure (h2x/assert-map-or-nil! (measure-where %)))
                                 metadata-spec metadata-spec-list-keys))
