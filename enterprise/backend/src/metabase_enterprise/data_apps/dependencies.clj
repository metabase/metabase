(ns metabase-enterprise.data-apps.dependencies
  "The functions of the dependencies spec of a DataApp."
  (:require
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase.actions.core :as actions]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(defn hydrate
  "The DataApps `data-apps` with the ids of the cards and the actions of their resource collections, as `:card_ids`
  and `:action_ids`, the latter with the HTTP actions their allowed list names, which exist."
  [data-apps]
  (let [collection-ids (into [] (keep :resource_collection_id) data-apps)
        by-collection  (fn [rows] (u/group-by :collection_id :id conj #{} rows))
        card-ids       (when (seq collection-ids) (by-collection (data-apps.db/cards-in-collections collection-ids)))
        action-ids     (when (seq collection-ids) (by-collection (data-apps.db/actions-in-collections collection-ids)))
        app-ids        (into [] (map :id) data-apps)
        allowed        (when (seq app-ids) (data-apps.db/allowed-actions-by-data-app-ids app-ids))
        http-ids       (when (seq allowed)
                         (into {}
                               (map (juxt :entity_id :id))
                               (actions/unarchived-http-actions
                                (into [] (comp (map :action_entity_id) (distinct)) allowed))))
        allowed-ids    (u/group-by :data_app_id #(get http-ids (:action_entity_id %)) conj #{} allowed)]
    (mapv (fn [{collection-id :resource_collection_id, app-id :id :as data-app}]
            (assoc data-app
                   :card_ids   (get card-ids collection-id #{})
                   :action_ids (into (get action-ids collection-id #{}) (remove nil?) (get allowed-ids app-id))))
          data-apps)))

(defn dependencies
  "The dependencies of the hydrated `data-app`: the cards and the actions of its resource collection, and the HTTP
  actions it may call."
  [{card-ids :card_ids, action-ids :action_ids}]
  {:card   card-ids
   :action action-ids})
