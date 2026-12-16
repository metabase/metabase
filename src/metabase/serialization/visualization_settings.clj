(ns metabase.serialization.visualization-settings
  "Export and import of `:visualization_settings`, and of the visualizer settings of DashboardCards, in bulk. Settings
  hold ids in many places: field refs, column settings keyed by JSON field refs, link cards, click behaviors, pivot
  tables, timelines, dynamic goals, and visualizer column mappings."
  (:require
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.serialization.mbql :as mbql]
   [metabase.serialization.resolve :as resolve]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.visualization-settings.dynamic-goals :as dynamic-goals]))

(set! *warn-on-reflection* true)

(defn- dimension-param-mapping?
  "Whether `mapping` maps a click behavior parameter to a dimension."
  [mapping]
  (= "dimension" (get-in mapping [:target :type])))

(def link-card-model->toucan-model
  "A map from model on linkcards to its corresponding toucan model.

  Link cards are dashcards that link to internal entities like Database/Dashboard/... or an url.

  It's here instead of [[metabase.dashboards.models.dashboard-card]] to avoid cyclic deps."
  {"card"       :model/Card
   "dataset"    :model/Card
   "collection" :model/Collection
   "database"   :model/Database
   "dashboard"  :model/Dashboard
   "document"   :model/Document
   "question"   :model/Card
   "table"      :model/Table})

(defn- update-map
  "`m` with the map under `k` replaced by what `f` returns for it. Anything else, as in a file that holds a value of
  another type, stays as it is, for the schema of the settings to drop."
  [m k f]
  (cond-> m
    (and (map? m) (map? (get m k))) (update k f)))

(defn- walk-viz-link-card
  "`settings` with the id of the entity a link card links to, or the reference to it, replaced by what `visit` returns."
  [visit settings]
  (update-map
   settings
   :link
   (fn [link]
     (update-map link :entity
                 (fn [{:keys [model] :as entity}]
                   (m/update-existing entity :id
                                      (fn [id]
                                        (if-let [model (link-card-model->toucan-model model)]
                                          (resolve/visit-some model id visit)
                                          id))))))))

(defn- walk-dimension-key
  "`json-key`, the JSON of the dimension a click behavior maps to, with the dimension replaced by what `walk` returns."
  [walk json-key]
  (-> json-key u/qualified-name json/decode+kw walk json/encode))

(defn- walk-export-viz-click-behavior-link
  [visit {:keys [linkType type] :as click-behavior}]
  (resolve/found-or-nil
   (fn []
     (cond-> (-> click-behavior
                 (u/update-some :tableId #(visit :model/Table %))
                 (u/update-some :objectDetailDashCardId #(visit :model/DashboardCard %)))
       (= type "link") (-> (u/update-some :targetId
                                          (fn [id]
                                            (if-let [model (link-card-model->toucan-model linkType)]
                                              (visit model id)
                                              id)))
                           (u/update-some :tabId #(visit :model/DashboardTab %)))))))

(defn owned-entity-id
  "The entity id `x` names: itself, or the last of the `[owner-eid eid]` that older exports wrote for the rows of a
  model another model's rows own, like a timeline event or a dashboard tab."
  [x]
  (if (and (vector? x) (= 2 (count x)) (every? mbql/entity-id? x))
    (peek x)
    x))

(defn- walk-import-viz-click-behavior-link
  "The exported `click-behavior` with its references replaced by what `visit` returns for them. The `:tableId` and
  `:objectDetailDashCardId` that older exports wrote as database ids are dropped, and so is a reference to a
  DashboardCard that isn't loaded yet."
  [visit {:keys [linkType type] :as click-behavior}]
  (cond-> (-> click-behavior
              (u/update-some :tableId #(when (vector? %) (visit :model/Table %)))
              (u/update-some :objectDetailDashCardId
                             (fn [x]
                               (let [eid (owned-entity-id x)]
                                 (when (mbql/entity-id? eid)
                                   (resolve/found-or-nil #(visit :model/DashboardCard eid)))))))
    (= type "link") (-> (u/update-some :targetId (fn [eid]
                                                   (when-let [model (link-card-model->toucan-model linkType)]
                                                     (visit model eid))))
                        (u/update-some :tabId #(visit :model/DashboardTab (owned-entity-id %))))))

(defn- walk-export-viz-click-behavior-mapping [visit mapping]
  (-> mapping
      (m/update-existing    :id                  #(walk-dimension-key (partial mbql/walk-export-clause visit) %))
      (m/update-existing-in [:target :id]        #(walk-dimension-key (partial mbql/walk-export-clause visit) %))
      (m/update-existing-in [:target :dimension] #(mbql/walk-export-clause visit %))))

(defn- walk-import-viz-click-behavior-mapping [visit mapping]
  (-> mapping
      (m/update-existing    :id                  #(walk-dimension-key (partial mbql/walk-import-clause visit) %))
      (m/update-existing-in [:target :id]        #(walk-dimension-key (partial mbql/walk-import-clause visit) %))
      (m/update-existing-in [:target :dimension] #(mbql/walk-import-clause visit %))))

(defn- walk-export-viz-click-behavior-mappings
  "The `:parameterMapping` on a `:click_behavior` viz settings is a map of IDs turned into JSON strings, so its keys
  must be parsed, exported, and JSONified again. The values are ported by [[walk-export-viz-click-behavior-mapping]]."
  [visit mappings]
  (into {}
        (map (fn [[k mapping]]
               (if (dimension-param-mapping? mapping)
                 [(walk-dimension-key (partial mbql/walk-export-clause visit) k)
                  (walk-export-viz-click-behavior-mapping visit mapping)]
                 [k mapping])))
        mappings))

(defn- walk-import-viz-click-behavior-mappings
  "The exported form of `:parameterMapping` on a `:click_behavior` viz settings is a map of JSON strings which contain
  fully qualified names. These must be parsed, imported and JSONified again, since that's the form used internally."
  [visit mappings]
  (into {} (for [[json-key mapping] mappings]
             (if (dimension-param-mapping? mapping)
               [(walk-dimension-key (partial mbql/walk-import-clause visit) json-key)
                (walk-import-viz-click-behavior-mapping visit mapping)]
               [json-key mapping]))))

(defn- walk-click-behavior
  "`settings` with the click behavior in them replaced by `walk-link`, without it when that returns nil, and its
  parameter mappings replaced by `walk-mappings`."
  [walk-link walk-mappings settings]
  (cond-> settings
    (and (map? settings) (map? (:click_behavior settings)))
    (u/update-some :click_behavior #(some-> (walk-link %) (update-map :parameterMapping walk-mappings)))))

(defn- walk-export-viz-click-behavior [visit settings]
  (walk-click-behavior (partial walk-export-viz-click-behavior-link visit)
                       (partial walk-export-viz-click-behavior-mappings visit)
                       settings))

(defn- walk-import-viz-click-behavior [visit settings]
  (walk-click-behavior (partial walk-import-viz-click-behavior-link visit)
                       (partial walk-import-viz-click-behavior-mappings visit)
                       settings))

(defn- update-each
  "The value of `k` in `m`, a list, with `f` applied to each of its items; anything else stays as it is."
  [m k f]
  (cond-> m
    (and (map? m) (sequential? (get m k))) (update k (partial mapv f))))

(defn- walk-column-settings-key
  "`column-key`, the JSON `[\"ref\", <reference>]`, `[\"name\", <name>]` or bare reference that a column's settings are
  stored under, with the reference replaced by what `walk-column` returns for it."
  [walk-column column-key]
  (let [decoded (try
                  (json/decode+kw (u/qualified-name column-key))
                  (catch Exception _))]
    (if (sequential? decoded)
      (let [[tag column] decoded]
        (json/encode (if (and (= tag "ref") (= 2 (count decoded)))
                       [tag (walk-column column)]
                       (walk-column decoded))))
      column-key)))

(defn- walk-columns
  "`settings`, those of a chart, with everything that refers to a column in them replaced by what `walk-column` returns
  for it. The column of a table has its reference under `:fieldRef`, and in older settings under one of two other
  spellings of it."
  [walk-column settings]
  (-> settings
      (update-each :table.columns (fn [column]
                                    (cond-> column
                                      (map? column)
                                      (as-> $ (reduce #(m/update-existing %1 %2 walk-column) $
                                                      [:fieldRef :field_ref :fieldref])))))
      (update-each :table.column_formatting #(update-each % :columns walk-column))
      (m/update-existing :pivot_table.column_split
                         #(reduce (fn [split k] (update-each split k walk-column)) % [:rows :columns :values]))
      (m/update-existing :pivot_table.collapsed_rows #(update-each % :rows walk-column))
      (update-map :column_settings #(update-keys % (partial walk-column-settings-key walk-column)))))

(defn- walk-click-behaviors
  "`settings` with the click behavior of the chart and of each of its columns replaced by `walk-click-behavior`."
  [walk-click-behavior settings]
  (-> (walk-click-behavior settings)
      (update-map :column_settings #(update-vals % walk-click-behavior))))

(defn- update-chart-settings
  "`settings` with `f` applied to them and to the settings of the chart that a visualizer dashcard nests in them."
  [settings f]
  (-> (f settings)
      (m/update-existing-in [:visualization :settings] f)))

(defn- walk-export-card-dimension-ref
  [visit s]
  (if-let [[_ card-id] (and (string? s) (re-matches #"^\$_card:(\d+)_name$" s))]
    (str "$_card:" (visit :model/Card (parse-long card-id)) "_name")
    s))

(defn- walk-export-visualizer-source-id
  [visit source-id]
  (when (string? source-id)
    (if-let [card-id (second (re-matches #"^card:(\d+)$" source-id))]
      (str "card:" (visit :model/Card (parse-long card-id)))
      source-id)))

(defn- walk-visualizer-sources
  "Visualizer dashcard `settings` with the sources of each column replaced: a column of a card by `walk-source-id` of
  the `:sourceId` of its map, and the names of all columns of a card, which are a string, by `walk-name-ref`."
  [walk-source-id walk-name-ref settings]
  (let [walk-source #(if (map? %) (m/update-existing % :sourceId walk-source-id) (walk-name-ref %))]
    (m/update-existing-in settings [:visualization :columnValuesMapping] update-vals
                          #(cond->> % (sequential? %) (mapv walk-source)))))

(defn walk-export-visualizer-settings
  "Visualizer dashcard `settings` with their embedded card ids replaced by what `visit` returns for their references."
  [visit settings]
  (walk-visualizer-sources (partial walk-export-visualizer-source-id visit)
                           (partial walk-export-card-dimension-ref visit)
                           settings))

(defn timeline-setting-ids
  "The ids stored under a `:timeline.*` visualization setting. Settings saved before these keys were validated can
  hold anything, so a non-sequential value counts as no ids rather than throwing mid-export."
  [ids]
  (when (sequential? ids) ids))

(defn- walk-export-timeline-fks [visit ids model]
  (u/keepv (fn [id] (when (pos-int? id) (resolve/found-or-nil #(visit model id)))) (timeline-setting-ids ids)))

(defn- walk-export-timeline-events [visit settings]
  (-> settings
      (m/update-existing :timeline.selected_timeline_ids #(walk-export-timeline-fks visit % :model/Timeline))
      (m/update-existing :timeline.excluded_timeline_event_ids
                         #(walk-export-timeline-fks visit % :model/TimelineEvent))))

(defn- update-dynamic-goal-ids
  "`settings` with each entity goal's `:id` replaced by `(f model id)`, nested visualizer settings included. A goal of
  an unknown `:type`, or for which `f` returns nil, becomes nil, so an id never outlives the entity it named."
  [settings f]
  (dynamic-goals/update-dashcard-goal-values
   settings
   (fn [goal-value]
     (if-let [{:keys [type id]} (dynamic-goals/goal-source goal-value)]
       (when-let [model (dynamic-goals/goal-entity-models type)]
         (some->> (f model id) (assoc goal-value :id)))
       goal-value))))

(defn- walk-export-dynamic-goals
  "Dynamic goals with their database ids replaced by what `visit` returns. A goal whose entity is gone becomes nil; any
  other id, like an already exported one, stays as it is."
  [visit settings]
  (update-dynamic-goal-ids settings (fn [model id]
                                      (if (pos-int? id)
                                        (resolve/found-or-nil #(visit model id))
                                        id))))

(defn walk-export-visualization-settings
  "The `:visualization_settings` map with its ids replaced by what `visit` returns for their references."
  [visit settings]
  (when settings
    (->> (update-chart-settings settings
                                #(->> %
                                      (walk-columns (partial mbql/walk-export-column-ref visit))
                                      (walk-click-behaviors (partial walk-export-viz-click-behavior visit))))
         (walk-viz-link-card visit)
         (walk-export-visualizer-settings visit)
         (walk-export-timeline-events visit)
         (walk-export-dynamic-goals visit))))

(defn- walk-import-card-dimension-ref
  [visit s]
  (or (when-let [[_ card-id] (and (string? s) (re-matches #"^\$_card:([A-Za-z0-9_\-]{21})_name$" s))]
        (when-let [resolved (visit :model/Card card-id)]
          (str "$_card:" resolved "_name")))
      s))

(defn- walk-import-visualizer-source-id
  [visit source-id]
  (when (string? source-id)
    (or (when-let [card-entity-id (second (re-matches #"^card:([A-Za-z0-9_\-]{21})$" source-id))]
          (when-let [card-id (visit :model/Card card-entity-id)]
            (str "card:" card-id)))
        source-id)))

(defn walk-import-visualizer-settings
  "Exported visualizer dashcard `settings` with their embedded entity ids replaced by what `visit` returns for them."
  [visit settings]
  (walk-visualizer-sources (partial walk-import-visualizer-source-id visit)
                           (partial walk-import-card-dimension-ref visit)
                           settings))

(defn- walk-import-timeline-fks [visit refs model]
  (u/keepv (fn [x]
             (let [eid (owned-entity-id x)]
               (when (mbql/entity-id? eid)
                 (resolve/found-or-nil #(visit model eid)))))
           (timeline-setting-ids refs)))

(defn- walk-import-timeline-events [visit settings]
  (-> settings
      (m/update-existing :timeline.selected_timeline_ids #(walk-import-timeline-fks visit % :model/Timeline))
      (m/update-existing :timeline.excluded_timeline_event_ids
                         #(walk-import-timeline-fks visit % :model/TimelineEvent))))

(defn- walk-import-dynamic-goals
  "Dynamic goals with their entity ids replaced by what `visit` returns. A goal whose id is not an entity id becomes
  nil, so a source instance's database id can't select an unrelated destination entity."
  [visit settings]
  (update-dynamic-goal-ids settings (fn [model id]
                                      (when (mbql/entity-id? id)
                                        (visit model id)))))

(defn walk-import-visualization-settings
  "The exported `:visualization_settings` map with its references replaced by what `visit` returns for them,
  normalized as their column stores them."
  [visit settings]
  (when settings
    (cond->> (->> (update-chart-settings settings
                                         #(->> %
                                               (walk-columns (partial mbql/walk-import-column-ref visit))
                                               (walk-click-behaviors (partial walk-import-viz-click-behavior visit))))
                  (walk-viz-link-card visit)
                  (walk-import-visualizer-settings visit)
                  (walk-import-timeline-events visit)
                  (walk-import-dynamic-goals visit))
      (not (resolve/collecting? visit))
      (lib/normalize ::lib.schema.visualization/visualization-settings))))

(defn export-visualization-settings
  "Each of the `:visualization_settings` of `xs` exported by [[walk-export-visualization-settings]], with the database
  ids of all of them resolved in `store` at once."
  [store xs]
  (resolve/export-in-bulk store xs walk-export-visualization-settings))

(defn import-visualization-settings
  "Each of the exported `:visualization_settings` of `xs` imported by [[walk-import-visualization-settings]], with the
  references of all of them resolved in `store` at once."
  [store xs opts]
  (resolve/import-in-bulk store xs opts walk-import-visualization-settings))

(def visualization-settings-transform
  "A spec transform of `:visualization_settings`, by [[export-visualization-settings]] and
  [[import-visualization-settings]]."
  {:export (fn [store _ xs _] (export-visualization-settings store xs))
   :import (fn [store _ xs opts] (import-visualization-settings store xs opts))})

(defn import-visualizer-settings
  "Each of the exported visualizer dashcard settings of `xs` imported by [[walk-import-visualizer-settings]], with the
  references of all of them resolved in `store` at once."
  [store xs opts]
  (resolve/import-in-bulk store xs opts walk-import-visualizer-settings))
