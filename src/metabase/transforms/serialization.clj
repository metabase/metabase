(ns metabase.transforms.serialization
  "The SerDes of Transforms, TransformJobs and TransformTags."
  (:require
   [medley.core :as m]
   [metabase.serialization.core :as serialization]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util.log :as log]
   [metabase.util.malli.decoder :as mu.decoder]))

(set! *warn-on-reflection* true)

(defn export-strings
  "A transform fn exporting the values as strings, and nil as nil."
  [_store _rows values _opts]
  (mapv #(some-> % str) values))

(def string-transform
  "The transform of a column exported as a string and imported as it is."
  {:export export-strings :import serialization/import-unchanged})

(defn- drop-merge-key-field-ids
  "`target` without the `:field-id`s of its merge unique key. The merge reads only the column names, and
  [[metabase.transforms.models.transform/resolve-merge-key-field-ids]] fills the ids from the target table once it
  syncs, so a reference would only make the import stub out a table the transform has yet to create."
  [target]
  (m/update-existing-in target [:target-incremental-strategy :unique-key]
                        (fn [unique-key] (mapv #(dissoc % :field-id) unique-key))))

(defn- walk-export-source
  "The exported `source` of a transform, its ids replaced by the references `visit` resolves them to. A checkpoint
  field that no longer exists is dropped, since a local id names nothing on another instance."
  [visit source]
  (let [database #(serialization/visit-some :model/Database % visit)]
    (-> source
        (m/update-existing :query #(serialization/walk-export visit %))
        (m/update-existing :source-database database)
        (m/update-existing :source-tables
                           (fn [entries]
                             (mapv #(-> %
                                        (m/update-existing :table_id
                                                           (fn [id] (serialization/visit-some :model/Table id visit)))
                                        (m/update-existing :database_id database))
                                   (transforms-base.u/normalize-source-tables entries))))
        (m/update-existing :source-incremental-strategy
                           (fn [{field-id :checkpoint-filter-field-id :as strategy}]
                             (if-let [field-ref (when field-id
                                                  (serialization/found-or-nil #(visit :model/Field field-id)))]
                               (assoc strategy :checkpoint-filter-field-id field-ref)
                               (dissoc strategy :checkpoint-filter-field-id)))))))

(defn- walk-import-source
  "The `source` of an exported transform with its references replaced by the ids `visit` resolves them to, keeping the
  raw numeric ids of older exports."
  [visit source]
  (let [ref-or-id (fn [model] (fn [v] (if (or (nil? v) (pos-int? v)) v (visit model v))))
        entry     #(-> %
                       (m/update-existing :table_id (ref-or-id :model/Table))
                       (m/update-existing :database_id (ref-or-id :model/Database)))]
    (cond->> (-> source
                 (m/update-existing :query #(serialization/walk-import visit %))
                 (m/update-existing :source-database (ref-or-id :model/Database))
                 (m/update-existing :source-tables
                                    (fn [entries]
                                      (if (map? entries)
                                        (update-vals entries #(if (map? %) (entry %) ((ref-or-id :model/Table) %)))
                                        (mapv entry entries))))
                 (m/update-existing-in [:source-incremental-strategy :checkpoint-filter-field-id]
                                       (ref-or-id :model/Field)))
      (not (serialization/collecting? visit)) ((mu.decoder/decoder ::transforms.schema/transform-source)))))

(defn- export-sources
  "Exports the `source` values `sources` of Transforms with references in place of ids."
  [store _transforms sources _opts]
  (serialization/export-in-bulk store sources walk-export-source))

(defn- import-sources
  "Imports the exported `source` values `sources` of Transforms with ids in place of references, leaving out the
  sources an older export left unresolved."
  [store _entities sources opts]
  (serialization/import-in-bulk
   store
   sources
   opts
   (fn [visit source]
     (cond->> source
       (not (:serdes/unresolved source)) (walk-import-source visit)))))

(def source-transform
  "The transform of the `source` of Transforms."
  {:export export-sources
   :import import-sources})

(defn- export-targets
  "Exports the `target` values `targets` of Transforms with the names of their Databases, and without their table ids and
  merge key field ids."
  [store _transforms targets _opts]
  (serialization/export-in-bulk
   store
   targets
   (fn [visit target]
     (-> (drop-merge-key-field-ids (dissoc target :table_id))
         (m/update-existing :database #(serialization/visit-some :model/Database % visit))))))

(defn- walk-import-target
  "The `target` of an exported transform with its Database replaced by the id `visit` resolves it to, keeping the raw
  numeric id of older exports, and without its merge key field ids."
  [visit target]
  (cond->> (m/update-existing (drop-merge-key-field-ids target) :database
                              #(cond->> % (string? %) (visit :model/Database)))
    (not (serialization/collecting? visit)) ((mu.decoder/decoder ::transforms.schema/transform.target))))

(defn- import-targets
  "Imports the exported `target` values `targets` of Transforms with the ids of their Databases."
  [store _entities targets opts]
  (serialization/import-in-bulk store targets opts walk-import-target))

(def target-transform
  "The transform of the `target` of Transforms."
  {:export export-targets
   :import import-targets})

(defn transform-storage-paths
  "The storage path of each of the Transform `entities`, in the `transforms` folder by its collection."
  [entities ctx]
  (mapv (fn [transform]
          (serialization/storage-default-collection-path transform ctx "transforms"))
        entities))

(defn transform-import-dependencies
  "The `[model ref]` of the Collection, tags, and source and target references of each of the Transform `entities`."
  [entities]
  (mapv (fn [{:keys [collection_id source source_database_id tags target]}]
          (set (concat (when collection_id [[:model/Collection collection_id]])
                       (when source_database_id [[:model/Database source_database_id]])
                       (serialization/walk-dependencies walk-import-target target)
                       (for [{tag-id :tag_id} tags] [:model/TransformTag tag-id])
                       (when-not (:serdes/unresolved source)
                         (serialization/walk-dependencies walk-import-source source)))))
        entities))

(defn transform-loaded-entities
  "The Transform `entities` an import loads, all but those an older export left without their source database."
  [entities]
  (let [{unresolved true resolved false} (group-by #(boolean (get-in % [:source :serdes/unresolved])) entities)]
    (doseq [{:keys [entity_id]} unresolved]
      (log/warnf "Skipping transform %s, since an export from before 66 left it without its deleted source database"
                 entity_id))
    (vec resolved)))

(defn transform-job-storage-paths
  "The storage path of each of the TransformJob `entities`, under `transforms/transform_jobs/` by name."
  [entities _ctx]
  (mapv (fn [job]
          [{:label "transforms"} {:label "transform_jobs"} {:label (:name job) :key (:entity_id job)}])
        entities))

(defn transform-job-import-dependencies
  "The TransformTags each of the TransformJob `entities` depends on."
  [entities]
  (mapv (fn [{:keys [job_tags]}]
          (set (for [{tag-id :tag_id} job_tags]
                 [:model/TransformTag tag-id])))
        entities))

(defn transform-tag-storage-paths
  "The storage path of each of the TransformTag `entities`, under `transforms/transform_tags/` by name."
  [entities _ctx]
  (mapv (fn [tt]
          [{:label "transforms"} {:label "transform_tags"} {:label (:name tt) :key (:entity_id tt)}])
        entities))
