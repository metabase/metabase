(ns metabase.actions.serialization
  "The SerDes of Actions."
  (:require
   [metabase.actions.db :as actions.db]
   [metabase.actions.http-action :as actions.http-action]
   [metabase.collections.models.collection :as collection]
   [metabase.serialization.core :as serialization]))

(set! *warn-on-reflection* true)

(defn storage-paths
  "The storage path of each of the Action `entities`: in the data actions folder when it has no model."
  [entities ctx]
  (mapv (fn [{:keys [model_id] :as action}]
          (serialization/storage-default-collection-path
           action ctx (if (nil? model_id)
                        (serialization/collection-namespace-folder collection/data-actions-ns)
                        "main")))
        entities))

(defn nests-details?
  "Whether the Action `row` nests the QueryAction and ImplicitAction keys: every type but an HTTP action, whose
  definition is a column of its own, so its file has neither key."
  [row]
  (not (actions.http-action/http-type? row)))

(defn- without-http-values
  "`values`, those of a column of the Actions `actions`, with nil for each HTTP action."
  [actions values]
  (mapv #(when-not (actions.http-action/http-type? %1) %2) actions values))

(def creator-transform
  "The serialization transform of the creator of an Action, by email, but none for an HTTP action either way: git,
  where its file lives, records authorship, and importing an email the instance doesn't know would create a user."
  {:export (fn [store actions creator-ids opts]
             ((:export serialization/user-transform) store actions (without-http-values actions creator-ids) opts))
   :import (fn [store entities emails opts]
             ((:import serialization/user-transform) store entities (without-http-values entities emails) opts))})

(def definition-transform
  "The serialization transform of `http_action`, the definition of an HTTP action: exported as it is, and imported
  without the keys its schema doesn't declare."
  {:export serialization/export-unchanged
   :import (fn [_store _entities definitions _opts]
             (mapv #(some-> % actions.http-action/without-unknown-keys) definitions))})

(defn import-dependencies
  "The `[model ref]` of the Collection, model, Database, Table, query and service references of each of the Action
  `entities`."
  [entities]
  (mapv (fn [action service]
          (set (concat (when-let [collection-id (:collection_id action)]
                         [[:model/Collection collection-id]])
                       (when-let [model-id (:model_id action)]
                         [[:model/Card model-id]])
                       (for [{:keys [table_id]} (:implicit action) :when table_id]
                         [:model/Table table_id])
                       (when (= (keyword (:type action)) :query)
                         (let [{:keys [database_id dataset_query]} (first (:query action))]
                           (cond-> (serialization/import-mbql-dependencies dataset_query)
                             database_id (conj [:model/Database database_id]))))
                       service)))
        entities
        (actions.http-action/import-dependencies entities)))

(defn export-dependencies
  "The `[model id]` of the Collection, model, Database, query and service references of each of the `actions`."
  [actions]
  (let [queries (when-let [ids (seq (keep #(when (= (keyword (:type %)) :query) (:id %)) actions))]
                  (into {} (map (juxt :action_id identity)) (actions.db/query-actions (vec ids))))]
    (mapv (fn [{:keys [id collection_id model_id]} service]
            (set (concat (when collection_id [[:model/Collection collection_id]])
                         (when model_id [[:model/Card model_id]])
                         (when-let [{:keys [database_id dataset_query]} (get queries id)]
                           (concat (when database_id [[:model/Database database_id]])
                                   (serialization/export-mbql-dependencies dataset_query)))
                         service)))
          actions
          (actions.http-action/export-dependencies actions))))

(defn loaded-entities
  "The Action `entities` an import loads, all but the HTTP actions it no longer loads."
  [entities]
  (filterv #(not (contains? #{:http "http"} (:type %))) entities))
