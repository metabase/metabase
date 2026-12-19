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
