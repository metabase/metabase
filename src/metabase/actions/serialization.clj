(ns metabase.actions.serialization
  "The SerDes of Actions."
  (:require
   [metabase.actions.db :as actions.db]
   [metabase.collections.models.collection :as collection]
   [metabase.serialization.core :as serialization]))

(set! *warn-on-reflection* true)

(defn storage-paths
  "The storage path of each of the Action `entities`, in the data actions folder."
  [entities ctx]
  (mapv (fn [action]
          (serialization/storage-default-collection-path
           action ctx (serialization/collection-namespace-folder collection/data-actions-ns)))
        entities))

(defn import-dependencies
  "The `[model ref]` of the Collection, Database, Table and query references of each of the Action `entities`."
  [entities]
  (mapv (fn [action]
          (set (concat (when-let [collection-id (:collection_id action)]
                         [[:model/Collection collection-id]])
                       (for [{:keys [table_id]} (:implicit action) :when table_id]
                         [:model/Table table_id])
                       (when (= (keyword (:type action)) :query)
                         (let [{:keys [database_id dataset_query]} (first (:query action))]
                           (cond-> (serialization/import-mbql-dependencies dataset_query)
                             database_id (conj [:model/Database database_id])))))))
        entities))

(defn export-dependencies
  "The `[model id]` of the Collection, Database and query references of each of the `actions`."
  [actions]
  (let [queries (when-let [ids (seq (keep #(when (= (keyword (:type %)) :query) (:id %)) actions))]
                  (into {} (map (juxt :action_id identity)) (actions.db/query-actions (vec ids))))]
    (mapv (fn [{:keys [id collection_id]}]
            (set (concat (when collection_id [[:model/Collection collection_id]])
                         (when-let [{:keys [database_id dataset_query]} (get queries id)]
                           (concat (when database_id [[:model/Database database_id]])
                                   (serialization/export-mbql-dependencies dataset_query))))))
          actions)))

(defn loaded-entities
  "The Action `entities` an import loads, all but the HTTP actions and the actions of models it no longer loads."
  [entities]
  (filterv #(not (or (contains? #{:http "http"} (:type %)) (:model_id %))) entities))
