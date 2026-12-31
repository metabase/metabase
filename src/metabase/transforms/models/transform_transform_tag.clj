(ns metabase.transforms.models.transform-transform-tag
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.transforms.db :as transforms.db]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ---------------------------------------------------- Setup -----------------------------------------------------

(methodical/defmethod t2/table-name :model/TransformTransformTag [_model] :transform_transform_tag)

(doto :model/TransformTransformTag
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(mu/defn create-transform-transform-tags! :- [:sequential (ms/InstanceOf :model/TransformTransformTag)]
  "Insert the TransformTransformTag `rows` and return the inserted instances in the order of `rows`."
  [rows :- [:sequential ::transforms.schema/transform-transform-tag.create]]
  (transforms.db/insert-transform-tag-links! rows))

(mu/defn update-transform-transform-tags! :- :nil
  "Apply `updates`, each the `:id` of a TransformTransformTag and the columns to change."
  [updates :- [:sequential [:merge
                            ::transforms.schema/transform-transform-tag.update
                            [:map {:closed true} [:id ms/PositiveInt]]]]]
  (transforms.db/update-transform-tag-links-by-ids! updates)
  nil)

(mu/defn delete-transform-transform-tags! :- :nil
  "Delete the TransformTransformTags with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (transforms.db/delete-transform-tag-links-by-ids! ids)
  nil)

(mu/defn update-transform-transform-tags-for-transform! :- :nil
  "Give the TransformTransformTags linking the Transform with `transform-id` to the tags in `positions`, a map from tag
  id to position, their positions."
  [transform-id :- ::lib.schema.id/transform
   positions    :- [:map-of ::lib.schema.id/transform-tag :int]]
  (when (seq positions)
    (transforms.db/update-transform-tag-link-positions! transform-id positions))
  nil)

(mu/defn delete-transform-transform-tags-for-transform! :- :nil
  "Delete the TransformTransformTags linking the Transform with `transform-id` to the tags with `tag-ids`."
  [transform-id :- ::lib.schema.id/transform
   tag-ids      :- [:set ::lib.schema.id/transform-tag]]
  (transforms.db/delete-transform-tag-links! transform-id tag-ids)
  nil)

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defmethod app-db-copy/spec :model/TransformTransformTag [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/TransformTransformTag [_]
  {:schema    ::transforms.schema/external-transform-transform-tag
   :copy      [:entity_id :position]
   :parent    {:model :model/Transform :key :transform_id :order (juxt :position :entity_id)}
   :transform {:transform_id serialization/import-only-transform
               :tag_id (serialization/fk-transform :model/TransformTag)}
   :insert!   create-transform-transform-tags!
   :update!   #(do (update-transform-transform-tags! %) %)
   :delete!   delete-transform-transform-tags!})

(defmethod remote-sync/spec :model/TransformTransformTag
  [_model]
  {:synced-filter-clause transforms.db/synced-transform-transform-tags-clause})
