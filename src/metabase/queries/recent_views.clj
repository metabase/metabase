(ns metabase.queries.recent-views
  "The recent views of Cards, Models and Metrics."
  (:require
   [metabase.activity-feed.recent-views.render :as recent-views.render]
   [metabase.collections.curation :as curation]
   [metabase.models.interface :as mi]
   [metabase.queries.curation :as queries.curation]
   [metabase.queries.db :as queries.db]))

(defn- curated-model-ids
  "The ids of the curated Models among `models`, read from the source tables as Metabot reads them."
  [models]
  (into #{}
        (comp (filter (comp curation/curated? second))
              (map first))
        (queries.curation/card-curation-signals "dataset" (mapv :id models))))

(defn load-cards
  "Load recent Cards with canonical curation verdicts for Models, independent of search pagination.
  A verdict counts only the signals whose premium feature is active now, as Metabot does. The search index stores
  an ungated verdict ([[metabase.collections.curation/curated?]]), so after a feature is lost a Model can be curated
  in search results and not in recents."
  [card-ids]
  (let [cards       (queries.db/recent-view-cards card-ids)
        models      (filterv #(= :model (:type %)) cards)
        curated-ids (when (seq models) (curated-model-ids models))
        personal-ids (when (seq curated-ids)
                       (queries.db/personal-collection-card-ids
                        (filterv #(contains? curated-ids (:id %)) models)))]
    (mapv (fn [card]
            (cond-> card
              (= :model (:type card)) (assoc :curated (contains? curated-ids (:id card)))
              (contains? personal-ids (:id card)) (assoc :collection_is_personal true)))
          cards)))

(defn render-card
  "The recent view item of the loaded Question `card`, or nil when it must not be shown."
  [card {:keys [model_id timestamp]}]
  (when-let [card (and (mi/can-read? card)
                       (recent-views.render/parent-collection-valid? card)
                       (recent-views.render/elide-archived card))]
    {:id                     model_id
     :dashboard              (when (:dashboard_id card)
                               {:name (:dashboard_name card)
                                :id   (:dashboard_id card)})
     :name                   (:name card)
     :database_id            (:database_id card)
     :description            (:description card)
     :display                (some-> card :display name)
     :result_metadata        (:result_metadata card)
     :dataset_query          (:dataset_query card)
     :entity_id              (:entity_id card)
     :visualization_settings (:visualization_settings card)
     :model                  :card
     :can_write              (mi/can-write? card)
     :timestamp              (str timestamp)
     :moderated_status       (:moderated-status card)
     :parent_collection      (recent-views.render/parent-collection card)}))

(defn render-model
  "The recent view item of the loaded Model `dataset`, or nil when it must not be shown. The item has `:curated` only
  when `dataset` was loaded with a verdict by [[load-cards]]."
  [dataset {:keys [model_id timestamp]}]
  (when-let [dataset (and (mi/can-read? dataset)
                          (recent-views.render/parent-collection-valid? dataset)
                          (recent-views.render/elide-archived dataset))]
    (cond-> {:id                model_id
             :name              (:name dataset)
             :database_id       (:database_id dataset)
             :description       (:description dataset)
             :model             :dataset
             :result_metadata   (:result_metadata dataset)
             :can_write         (mi/can-write? dataset)
             :timestamp         (str timestamp)
             :moderated_status  (:moderated-status dataset)
             :parent_collection (recent-views.render/parent-collection dataset)}
      (contains? dataset :curated) (assoc :curated (:curated dataset))
      (:collection_is_personal dataset) (assoc :collection_is_personal true))))

(defn render-metric
  "The recent view item of the loaded Metric `metric`, or nil when it must not be shown."
  [metric {:keys [model_id timestamp]}]
  (when-let [metric (and (mi/can-read? metric)
                         (recent-views.render/parent-collection-valid? metric)
                         (recent-views.render/elide-archived metric))]
    {:id                model_id
     :name              (:name metric)
     :description       (:description metric)
     :display           (some-> metric :display name)
     :model             :metric
     :result_metadata   (:result_metadata metric)
     :can_write         (mi/can-write? metric)
     :timestamp         (str timestamp)
     :moderated_status  (:moderated-status metric)
     :parent_collection (recent-views.render/parent-collection metric)}))
