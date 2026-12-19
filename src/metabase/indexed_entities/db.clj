(ns ^{:instrument/args true} metabase.indexed-entities.db
  "Application database queries for the indexed entities module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [malli.util :as mut]
   [metabase.app-db.core :as mdb]
   [metabase.indexed-entities.schema :as indexed-entities.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn model-index
  "The RecordIndex with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/RecordIndex :id id))

(mu/defn model-indexes-for-model
  "The RecordIndexes of the model Card with `model-id`."
  [model-id :- ms/PositiveInt]
  (t2/select :model/RecordIndex :model_id model-id))

(mu/defn all-model-indexes
  "Every RecordIndex."
  []
  (t2/select :model/RecordIndex))

(mu/defn model-indexes-except
  "The RecordIndexes whose id is not in `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (let [excluded (set ids)]
    (into [] (remove #(contains? excluded (:id %))) (t2/select :model/RecordIndex))))

(mu/defn field-indexes
  "The RecordIndexes of the Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select :model/RecordIndex :field_id [:in %]) field-ids))

(mu/defn all-field-indexes
  "Every RecordIndex of a Field."
  []
  (t2/select :model/RecordIndex :field_id [:not= nil]))

(mu/defn search-indexed-field-ids :- [:set ::lib.schema.id/field]
  "The ids of the Fields among `field-ids` whose search_indexed is on."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (or (mdb/select-batched-set #(t2/select-pks-set :model/Field :id [:in %] :search_indexed true) field-ids) #{}))

(mu/defn all-search-indexed-field-ids :- [:set ::lib.schema.id/field]
  "The ids of every Field whose search_indexed is on."
  []
  (or (t2/select-pks-set :model/Field :search_indexed true) #{}))

(mu/defn search-indexed-field-ids-of-tables :- [:set ::lib.schema.id/field]
  "The ids of the Fields of the Tables with `table-ids` whose search_indexed is on."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (or (mdb/select-batched-set #(t2/select-pks-set :model/Field :table_id [:in %] :search_indexed true) table-ids) #{}))

(mu/defn fields-by-ids
  "The Fields with `field-ids`."
  [field-ids :- [:sequential ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select :model/Field :id [:in %]) field-ids))

(mu/defn tables-by-ids
  "The Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select :model/Table :id [:in %]) table-ids))

(mu/defn primary-key-fields-of-tables
  "The active primary key Fields of the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select :model/Field :table_id [:in %] :active true :semantic_type :type/PK) table-ids))

(mu/defn field
  "The Field with `field-id`, or nil."
  [field-id :- ::lib.schema.id/field]
  (t2/select-one :model/Field :id field-id))

(mu/defn table
  "The Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one :model/Table :id table-id))

(mu/defn primary-key-fields
  "The active primary key Fields of the Table with `table-id`."
  [table-id :- ::lib.schema.id/table]
  (t2/select :model/Field :table_id table-id :active true :semantic_type :type/PK))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn model-index-values
  "The RecordIndexValues of the RecordIndex with `model-index-id`."
  [model-index-id :- ms/PositiveInt]
  (t2/select :model/RecordIndexValue :model_index_id model-index-id))

(mu/defn model-index-values-reducible
  "A reducible of the RecordIndexValues of the RecordIndex with `model-index-id`."
  [model-index-id :- ms/PositiveInt]
  (t2/reducible-select :model/RecordIndexValue :model_index_id model-index-id))

(mu/defn mark-model-index-error!
  "Record `error-message` on the RecordIndex with `id` and stamp its indexing time, returning the number updated."
  [id            :- ms/PositiveInt
   error-message :- :string]
  (t2/update! :model/RecordIndex :id id {:state      "error"
                                         :error      error-message
                                         :indexed_at [:now]}))

(mu/defn mark-model-index-indexed!
  "Set the RecordIndex with `id` to `state`, clear its error, and stamp its indexing time, returning the number
  updated."
  [id    :- ms/PositiveInt
   state :- :string]
  (t2/update! :model/RecordIndex :id id {:indexed_at [:now]
                                         :error      nil
                                         :state      state}))

(mu/defn delete-model-index-values!
  "Delete the RecordIndexValues of the RecordIndex with `model-index-id` for the model primary keys `model-pks`,
  returning the number deleted."
  [model-index-id :- ms/PositiveInt
   model-pks      :- [:sequential :int]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/RecordIndexValue :model_index_id model-index-id :model_pk [:in %]) model-pks))

(mu/defn insert-model-index-values!
  "Insert the RecordIndexValue `rows`, returning the number inserted."
  [rows :- [:sequential (mut/select-keys ::indexed-entities.schema/model-index-value.update [:model_index_id :model_pk :name])]]
  (t2/insert! :model/RecordIndexValue rows))
