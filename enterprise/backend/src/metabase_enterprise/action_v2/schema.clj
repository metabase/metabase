(ns metabase-enterprise.action-v2.schema
  "Malli schemas for the action-v2 module."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::undo.row-pk
  "The `:row_pk` column of a Undo, decoded: a warehouse table's primary-key columns, whose keys and values that table owns."
  [:map {:closed false}])

(mr/def ::undo.raw-before
  "The `:raw_before` column of a Undo, decoded: a warehouse table row, whose keys and values that table owns."
  [:map {:closed false}])

(mr/def ::undo.raw-after
  "The `:raw_after` column of a Undo, decoded: a warehouse table row, whose keys and values that table owns."
  [:map {:closed false}])

(def ^:private properties
  "The schema of each property of an Undo."
  {:batch_num  :int
   :table_id   ::lib.schema.id/table
   :row_pk     ::undo.row-pk
   :user_id    ::lib.schema.id/user
   :scope      [:or :keyword :string]
   :undoable   :boolean
   :raw_before ::undo.raw-before
   :raw_after  ::undo.raw-after
   :undone     :boolean
   :created_at ms/TemporalInstant
   :updated_at ms/TemporalInstant
   :id         ms/PositiveInt})

(mr/def ::undo
  "A Undo as selected from the app DB: every column of `:data_edit_undo_chain`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:batch_num :table_id :row_pk :user_id :scope :undoable :raw_before :raw_after :undone :created_at
               :updated_at]}))

(mr/def ::action-mapping
  "A `:mapping` produced by `default-mapping`: which table the action targets and where the row data plugs in."
  [:map {:closed true}
   [:table-id {:optional true} ::lib.schema.id/table]
   [:row      :keyword]])

(mr/def ::action-expression
  "The internal representation used by our APIs, after we've parsed the relevant ids and fetched their configuration."
  ;; Expected extensions:
  ;; - data app actions (with their mappings)
  ;; - action expressions (e.g., unsaved data app actions. might not need these with auto save)
  ;; - dashboard buttons (unless we deprecate them instead)
  [:or
   [:map {:closed true}
    [:model-action-id ms/PositiveInt]]
   [:map {:closed true}
    [:action-kw :keyword]
    [:mapping [:maybe ::action-mapping]]]])

(mr/def ::undo.update
  "What an update (or insert) of a Undo accepts: every column of `:data_edit_undo_chain` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:batch_num :table_id :row_pk :user_id :scope :undoable :raw_before :raw_after :undone :created_at
               :updated_at]}))
