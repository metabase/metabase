(ns metabase.dashboards.serialization
  "The SerDes of Dashboards and their dashcards."
  (:require
   [clojure.set :as set]
   [medley.core :as m]
   [metabase.dashboards.db :as dashboards.db]
   [metabase.serialization.core :as serialization]))

(set! *warn-on-reflection* true)

(def dashboard-tab-id-transform
  "The transform of the `dashboard_tab_id` of dashcards, which imports the tab an older export names by its
  `[dashboard-eid tab-eid]` too."
  (update (serialization/fk-transform :model/DashboardTab) :import
          (fn [import-ids]
            (fn [store batch refs opts]
              (import-ids store batch (map serialization/owned-entity-id refs) opts)))))

(def ^:private export-walkers
  "The dependency walkers for Dashboard rows with database ids."
  {:mbql                   serialization/export-mbql-dependencies
   :parameters             serialization/export-parameters-dependencies
   :visualization-settings serialization/export-visualization-settings-dependencies})

(def ^:private import-walkers
  "The dependency walkers for Dashboard entities, which hold references."
  {:mbql                   serialization/import-mbql-dependencies
   :parameters             serialization/import-parameters-dependencies
   :visualization-settings serialization/import-visualization-settings-dependencies})

(defn- dashcard-dependencies
  "The dependencies of a dashcard, found with the `walkers` of [[export-walkers]] or [[import-walkers]]."
  [{:keys [action_id card_id parameter_mappings visualization_settings series]} {:keys [mbql visualization-settings]}]
  (set
   (concat
    (mapcat mbql parameter_mappings)
    (visualization-settings visualization_settings)
    (when card_id   #{[:model/Card card_id]})
    (when action_id #{[:model/Action action_id]})
    (for [s series] [:model/Card (:card_id s)]))))

(defn- dashboard-dependencies
  "The dependencies of a Dashboard with its `:dashcards` and their `:series`, found with `walkers`."
  [dashboard {:keys [parameters] :as walkers}]
  (->> (map #(dashcard-dependencies % walkers) (:dashcards dashboard))
       (reduce set/union #{})
       (set/union (when-let [id (:collection_id dashboard)] #{[:model/Collection id]}))
       (set/union (parameters (:parameters dashboard)))))

(defn- export-dashboard-dependencies
  "The `[model id]` dependencies of a Dashboard row with its `:dashcards` and their `:series`."
  [dashboard]
  (dashboard-dependencies dashboard export-walkers))

(defn- import-dashboard-dependencies
  "The `[model ref]` dependencies of a Dashboard entity."
  [dashboard]
  (dashboard-dependencies dashboard import-walkers))

(defn import-dependencies
  "The `[model ref]` dependencies of each of the Dashboard `entities`."
  [entities]
  (mapv import-dashboard-dependencies entities))

(defn- dashcards-with-series
  "The map from Dashboard id to the dashcards of the Dashboards with `dashboard-ids`, each with its `:series`."
  [dashboard-ids]
  (let [dashcards (when (seq dashboard-ids) (dashboards.db/dashcards-serdes-columns (vec dashboard-ids)))
        series    (group-by :dashboardcard_id (when (seq dashcards)
                                                (dashboards.db/dashcard-series-columns (mapv :id dashcards))))]
    (group-by :dashboard_id (map #(assoc % :series (get series (:id %))) dashcards))))

(defn export-dependencies
  "The `[model id]` dependencies of each of the `dashboards`, rows, with those of their dashcards."
  [dashboards]
  (let [dashcards (dashcards-with-series (keep :id dashboards))]
    (mapv #(export-dashboard-dependencies (assoc % :dashcards (get dashcards (:id %)))) dashboards)))

(defn before-load
  "The Dashboard load `items` without the dashcards of Actions that are not loaded."
  [items]
  (let [action-eids    (into #{} (comp (mapcat (comp :dashcards :entity)) (keep :action_id)) items)
        loaded         (if (seq action-eids) (dashboards.db/action-entity-ids-in action-eids) #{})
        keep-dashcard? #(or (nil? (:action_id %)) (contains? loaded (:action_id %)))]
    (mapv #(m/update-existing-in % [:entity :dashcards] (partial filterv keep-dashcard?)) items)))

(defn- tab-id-resolver
  "The fn from a tab an imported dashcard names, an id or the entity id of a tab the import creates, to the id of the
  tab of `tabs`, the tabs of its Dashboard with their ids, that it names."
  [tabs]
  (let [eid->id (into {} (map (juxt :entity_id :id)) tabs)]
    (fn [x]
      (if (string? x)
        (or (eid->id x)
            (throw (ex-info (format "The dashcard names the tab %s, which its Dashboard does not hold" x)
                            {:entity_id x})))
        x))))

(defn- assoc-pending-link
  "`imported`, the visualization settings `exported` imports to, with the tab and the Dashboard that the link of its
  click behavior names by an entity id that the import creates, which the normalization of the settings leaves out,
  by that entity id."
  [exported imported]
  (let [link (:click_behavior exported)]
    (if (and (= "link" (:type link)) (= "dashboard" (:linkType link)) (map? imported))
      (reduce (fn [settings [k f]]
                (if (and (some? (get link k)) (nil? (get-in settings [:click_behavior k])))
                  (assoc-in settings [:click_behavior k] (f (get link k)))
                  settings))
              imported
              [[:targetId identity] [:tabId serialization/owned-entity-id]])
      imported)))

(def dashcard-visualization-settings-transform
  "The transform of the `visualization_settings` of dashcards, which imports the tab or the Dashboard that the link of
  a click behavior names, when the same import creates it, as its entity id, which the Dashboard's import writes
  resolve."
  (update serialization/visualization-settings-transform :import
          (fn [import-settings]
            (fn [store batch xs opts]
              (mapv assoc-pending-link xs (import-settings store batch xs opts))))))

(defn- assoc-pending-link-part
  "`dashcard`, an imported dashcard, with the tab and the Dashboard its click behavior names by entity id moved from its
  settings to its `:pending_link`, the tab by its id among `tabs` (see [[tab-id-resolver]])."
  [dashcard tab-id]
  (let [{:keys [tabId targetId]} (get-in dashcard [:visualization_settings :click_behavior])
        pending                  (cond-> {}
                                   (string? tabId)    (assoc :tabId (tab-id tabId))
                                   (string? targetId) (assoc :targetId targetId))]
    (if (seq pending)
      (-> dashcard
          (update-in [:visualization_settings :click_behavior] #(apply dissoc % (keys pending)))
          (assoc :pending_link pending))
      dashcard)))

(defn dashboard-parts
  "`row`, an imported Dashboard row that holds the rows of its `:tabs` and `:dashcards` (see
  [[metabase.serialization.spec]]), with its parts as the Dashboard write functions take them: a new tab with a
  temporary negative id, the tab of a dashcard by its id, the tab and the Dashboard its click behavior names, when the
  import creates them, as its `:pending_link`, and the series of a dashcard as the ids of its Cards in order of
  position."
  [row]
  (let [tabs   (into [] (map-indexed (fn [i tab] (cond-> tab (nil? (:id tab)) (assoc :id (- (inc i))))))
                     (:tabs row))
        tab-id (tab-id-resolver tabs)]
    (cond-> row
      (contains? row :tabs)      (assoc :tabs tabs)
      (contains? row :dashcards) (update :dashcards
                                         (partial mapv
                                                  (fn [dashcard]
                                                    (cond-> (-> dashcard
                                                                (m/update-existing :dashboard_tab_id tab-id)
                                                                (assoc-pending-link-part tab-id))
                                                      (contains? dashcard :series)
                                                      (update :series #(mapv :card_id (sort-by :position %))))))))))
