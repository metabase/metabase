(ns metabase.queries.recent-views
  "The recent views of Cards, Models and Metrics."
  (:require
   [metabase.activity-feed.recent-views.render :as recent-views.render]
   [metabase.collections.curation :as curation]
   [metabase.collections.models.collection :as collection]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features]
   [metabase.queries.db :as queries.db]))

(defn- model-curation
  [models]
  (let [verified? (premium-features/has-feature? :content-verification)
        official? (premium-features/has-feature? :official-collections)
        library?  (premium-features/has-feature? :library)
        roots     (if library? (collection/root-collection-types models) (repeat nil))]
    (into {}
          (map (fn [model root-type]
                 [(:id model)
                  (curation/curated? {:model                "dataset"
                                      :verified             (and verified? (= "verified" (:moderated-status model)))
                                      :official_collection  (and official?
                                                                 (= "official"
                                                                    (some-> (:collection_authority_level model) name)))
                                      :root_collection_type root-type})])
               models roots))))

(defn load-cards
  "Load recent Cards with canonical curation verdicts for Models, independent of search pagination."
  [card-ids]
  (let [cards         (queries.db/recent-view-cards card-ids)
        models        (filterv #(= :model (:type %)) cards)
        curated-by-id (when (seq models) (model-curation models))]
    (mapv (fn [card]
            (cond-> card
              (= :model (:type card)) (assoc :curated (get curated-by-id (:id card)))))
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
  "The recent view item of the loaded Model `dataset`, or nil when it must not be shown."
  [dataset {:keys [model_id timestamp]}]
  (when-let [dataset (and (mi/can-read? dataset)
                          (recent-views.render/parent-collection-valid? dataset)
                          (recent-views.render/elide-archived dataset))]
    {:id                model_id
     :name              (:name dataset)
     :database_id       (:database_id dataset)
     :description       (:description dataset)
     :model             :dataset
     :curated           (:curated dataset)
     :result_metadata   (:result_metadata dataset)
     :can_write         (mi/can-write? dataset)
     :timestamp         (str timestamp)
     :moderated_status  (:moderated-status dataset)
     :parent_collection (recent-views.render/parent-collection dataset)}))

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
