(ns metabase.queries.serialization
  "The SerDes of Cards."
  (:require
   [medley.core :as m]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.metrics.core :as metrics]
   [metabase.queries.models.card.metadata :as card.metadata]
   [metabase.queries.schema :as queries.schema]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(def ^:private export-walkers
  "The dependency walkers for a Card row with database ids."
  {:mbql                   serialization/export-mbql-dependencies
   :clause                 #(serialization/walk-dependencies serialization/walk-export-clause %)
   :parameter-mappings     serialization/export-parameter-mappings-dependencies
   :parameters             serialization/export-parameters-dependencies
   :visualization-settings serialization/export-visualization-settings-dependencies})

(def ^:private import-walkers
  "The dependency walkers for Card entities, which hold references."
  {:mbql                   serialization/import-mbql-dependencies
   :clause                 #(serialization/walk-dependencies serialization/walk-import-clause %)
   :parameter-mappings     serialization/import-parameter-mappings-dependencies
   :parameters             serialization/import-parameters-dependencies
   :visualization-settings serialization/import-visualization-settings-dependencies})

(defn- result-metadata-dependencies
  "The dependencies of a Card's `:result_metadata`: what their field refs refer to, found with `clause`."
  [metadata {:keys [clause]}]
  (into #{} (comp (keep :field_ref) (mapcat clause)) metadata))

(defn storage-paths
  "The storage path of each of the Card `entities`, in the directory of its Dashboard or Document when it has one."
  [entities ctx]
  (mapv (fn [card]
          (let [base (serialization/storage-default-collection-path card ctx)]
            (cond
              (:dashboard_id card)
              (let [dash-segment (get (:dashboards ctx) (:dashboard_id card))]
                (if dash-segment
                  (into (vec (butlast base)) [dash-segment (last base)])
                  base))

              (:document_id card)
              (let [doc-segment (get (:documents ctx) (:document_id card))]
                (if doc-segment
                  (into (vec (butlast base)) [doc-segment (last base)])
                  base))

              :else base)))
        entities))

(defn- model-card?
  "Whether `card` is a model."
  [card]
  (= (keyword (:type card)) :model))

(defn- model-override-keys
  "The keys of a model's result metadata columns that a user can override, which export keeps for models."
  []
  (into #{:name} (map u/->snake_case_en) (lib/model-preserved-keys false)))

(defn- without-card-table-id
  "`column` without a `:table_id` that stands for a Card, as `card__<id>` does, instead of a Table."
  [column]
  (cond-> column
    (string? (:table_id column)) (dissoc :table_id)))

(defn- walk-export-result-metadata
  "The exported `result_metadata` of `card`, its ids replaced by what `visit` resolves them to. Native cards, models
  included, keep the keys of their columns, which can't be derived from the query without running it; other models
  keep the keys a model preserves, unless their overrides are known; other cards export none."
  [visit {:keys [result_metadata dataset_query] :as card}]
  (let [field #(serialization/visit-some :model/Field % visit)]
    (cond
      (or (empty? result_metadata) (queries.schema/result-metadata-derived? card))
      nil

      (lib/native? dataset_query)
      (mapv (fn [column]
              (-> (select-keys column [:name :base_type :effective_type :field_ref :database_type :display_name
                                       :semantic_type :description :visibility_type :settings :fk_target_field_id
                                       :id :table_id])
                  without-card-table-id
                  (m/update-existing :table_id #(serialization/visit-some :model/Table % visit))
                  (m/update-existing :id field)
                  (m/update-existing :field_ref #(serialization/walk-export-clause visit %))
                  (m/update-existing :fk_target_field_id field)))
            result_metadata)

      (model-card? card)
      (mapv (fn [column]
              (-> (select-keys column (model-override-keys))
                  (m/update-existing :fk_target_field_id field)
                  (m/update-existing :id field)))
            result_metadata)

      :else
      nil)))

(defn- walk-import-result-metadata
  "The `result_metadata` of an exported card with its references replaced by what `visit` resolves them to, normalized
  like the stored column."
  [visit result-metadata]
  (cond->> (some->> result-metadata
                    (mapv (fn [column]
                            (-> column
                                without-card-table-id
                                (m/update-existing :table_id #(serialization/visit-some :model/Table % visit))
                                (m/update-existing :id #(serialization/visit-some :model/Field % visit))
                                (m/update-existing :field_ref #(serialization/walk-import-clause visit %))
                                (m/update-existing :fk_target_field_id
                                                   #(if (number? %) % (serialization/visit-some :model/Field % visit)))))))
    (and (some? result-metadata) (not (serialization/collecting? visit)))
    (lib/normalize ::queries.schema/card.result-metadata)))

(defn- export-database-ids
  "A transform fn exporting the Database of each card whose query doesn't name it, the only reference of an empty
  query; the rest leave it out."
  [store cards ids _opts]
  (mapv (fn [{:keys [dataset_query]} db-name]
          (when-not (and (seq dataset_query) (:database dataset_query))
            db-name))
        cards
        (serialization/column-refs store :model/Database ids)))

(def database-id-transform
  "The transform of the `database_id` of Cards, which exports only the Database of a card whose query doesn't name it."
  (assoc serialization/database-transform :export export-database-ids))

(defn- export-result-metadata
  "Exports the `result_metadata` of `cards` with references in place of ids."
  [store cards _values _opts]
  (serialization/export-in-bulk store cards walk-export-result-metadata))

(defn- import-result-metadata
  "Imports the exported `result_metadata` values `xs` with ids in place of references."
  [store _entities xs opts]
  (serialization/import-in-bulk store xs opts walk-import-result-metadata))

(def result-metadata-transform
  "The transform of the `result_metadata` of Cards."
  {:export export-result-metadata
   :import import-result-metadata})

(defn- walk-result-metadata-overrides
  "The `overrides` of a model, its Field ids or references replaced by what `visit` resolves them to."
  [visit overrides]
  (let [field #(serialization/visit-some :model/Field % visit)]
    (some-> overrides
            (update-vals #(-> %
                              (m/update-existing :fk_target_field_id field)
                              (m/update-existing :id field))))))

(defn- export-result-metadata-overrides
  "Exports the `result_metadata_overrides` of `cards` with references in place of ids."
  [store cards _values _opts]
  (serialization/export-in-bulk store cards #(walk-result-metadata-overrides %1 (:result_metadata_overrides %2))))

(defn- walk-import-result-metadata-overrides
  "The exported `overrides` of a model with ids in place of references, normalized like the stored column."
  [visit overrides]
  (cond->> (walk-result-metadata-overrides visit overrides)
    (not (serialization/collecting? visit))
    (lib/normalize [:maybe ::queries.schema/card.result-metadata-overrides])))

(defn- import-result-metadata-overrides
  "Imports the exported `result_metadata_overrides` values `xs` with ids in place of references."
  [store _entities xs opts]
  (serialization/import-in-bulk store xs opts walk-import-result-metadata-overrides))

(def result-metadata-overrides-transform
  "The transform of the `result_metadata_overrides` of Cards."
  {:export export-result-metadata-overrides
   :import import-result-metadata-overrides})

(mr/def ::transform-options
  "The options that the serialization framework passes to a transform; the transforms here use none of them."
  [:maybe :map])

(mu/defn- import-curated-dimensions :- [:sequential [:maybe ::lib-metric.schema/curated-dimensions]]
  "Imports the exported `curated_dimensions` values `xs` of metrics, with the keyword values a file reads back as
  strings."
  [_store    :- ::serialization/store
   _entities :- [:sequential :map]
   xs        :- [:sequential [:maybe [:sequential :map]]]
   _opts     :- ::transform-options]
  (mapv (fn [curated-dimensions]
          (some->> curated-dimensions (mapv metrics/normalize-curated-dimension)))
        xs))

(def curated-dimensions-transform
  "The transform of the `curated_dimensions` of Cards, which are exported as they are."
  {:export serialization/export-unchanged
   :import import-curated-dimensions})

(defn- import-dimensions
  "Imports the exported `dimensions` values `xs` of metrics with ids in place of references."
  [store _entities xs opts]
  (serialization/import-in-bulk store xs opts metrics/walk-import-dimensions))

(def dimensions-transform
  "The transform of the `dimensions` of Cards in an export made before `curated_dimensions` existed. That key holds a
  metric's dimension list, which [[before-load]] converts to `curated_dimensions`. Nothing is exported for it."
  {:as     :dimensions
   :import import-dimensions})

(defn- import-dimension-mappings
  "Imports the exported `dimension_mappings` values `xs` of metrics with ids in place of references."
  [store _entities xs opts]
  (serialization/import-in-bulk store xs opts metrics/walk-import-dimension-mappings))

(def dimension-mappings-transform
  "The transform of the `dimension_mappings` of Cards, the other half of the dimension list that
  [[dimensions-transform]] imports. Nothing is exported for it."
  {:as     :dimension_mappings
   :import import-dimension-mappings})

(defn- dimension-list-dependencies
  "The dependencies of the `dimensions` and `mappings` a Card entity of an older export holds: the Fields of their
  sources, and the Tables and the targets of the mappings."
  [dimensions mappings]
  (concat (for [{:keys [sources]}  dimensions
                {:keys [field-id]} sources
                :when (vector? field-id)]
            [:model/Field field-id])
          (for [{:keys [table-id]} mappings :when (vector? table-id)]
            [:model/Table table-id])
          (mapcat (:clause import-walkers) (keep :target mappings))))

(defn- card-dependencies
  "The dependencies of a Card, found with the `walkers` of [[export-walkers]] or [[import-walkers]]."
  [{:keys [collection_id dataset_query parameter_mappings result_metadata source_card_id
           dashboard_id document_id] :as card}
   {:keys [mbql parameter-mappings parameters visualization-settings] :as walkers}]
  (set
   (concat
    (parameter-mappings parameter_mappings)
    (parameters (:parameters card))
    (when source_card_id #{[:model/Card source_card_id]})
    (when collection_id #{[:model/Collection collection_id]})
    (when dashboard_id #{[:model/Dashboard dashboard_id]})
    (when document_id #{[:model/Document document_id]})
    (result-metadata-dependencies result_metadata walkers)
    (mbql dataset_query)
    (visualization-settings (:visualization_settings card)))))

(defn- export-card-dependencies
  "The `[model id]` dependencies of a Card row, its Database included."
  [{:keys [database_id result_metadata_overrides] :as card}]
  (cond-> (into (card-dependencies (cond-> card (queries.schema/result-metadata-derived? card) (dissoc :result_metadata)) export-walkers)
                (for [column   (vals result_metadata_overrides)
                      field-id [(:id column) (:fk_target_field_id column)]
                      :when    field-id]
                  [:model/Field field-id]))
    database_id (conj [:model/Database database_id])))

(defn- import-card-dependencies
  "The `[model ref]` dependencies of a Card entity."
  [{:keys [database_id dimensions dimension_mappings result_metadata result_metadata_overrides] :as card}]
  (cond-> (into (into (card-dependencies card import-walkers)
                      (dimension-list-dependencies dimensions dimension_mappings))
                (mapcat (fn [{:keys [id table_id fk_target_field_id]}]
                          (concat (when (vector? table_id) [[:model/Table table_id]])
                                  (for [field-ref [id fk_target_field_id] :when (vector? field-ref)]
                                    [:model/Field field-ref]))))
                (concat result_metadata (vals result_metadata_overrides)))
    database_id (conj [:model/Database database_id])))

(defn import-dependencies
  "The `[model ref]` dependencies of each of the Card `entities`."
  [entities]
  (mapv import-card-dependencies entities))

(defn export-dependencies
  "The `[model id]` dependencies of each of the `cards`, rows."
  [cards]
  (mapv export-card-dependencies cards))

(defn- overrides-stored?
  "Whether each column of `metadata`, the exported overrides of a model, matches the column of `stored` metadata at
  its position in the keys a user can override."
  [metadata stored]
  (let [ks (model-override-keys)]
    (and (= (count metadata) (count stored))
         (every? true? (map (fn [column stored-column]
                              (let [column (select-keys column ks)]
                                (= column (select-keys stored-column (keys column)))))
                            metadata stored)))))

(defn- with-model-metadata
  "The imported `row` of a Card that writes a model, without the exported overrides of its metadata when the `local`
  row, nil for a new Card, stores them, with the exported metadata of a native query, whose columns can't be inferred
  without running it, or with the overrides applied to freshly inferred metadata, as an update of its query would
  store them."
  [row local]
  (let [{query :dataset_query metadata :result_metadata card-type :type} row]
    (cond
      (not (and query (seq metadata) (= :model (keyword card-type)) (not-any? :id metadata)))
      row

      (overrides-stored? metadata (:result_metadata local))
      (dissoc row :result_metadata)

      (lib/native-only-query? query)
      row

      :else
      (let [overrides (mapv #(select-keys % (model-override-keys)) metadata)]
        (assoc row :result_metadata
               (or (card.metadata/infer-metadata-with-model-overrides query (assoc row :result_metadata overrides))
                   metadata))))))

(defn- derive-metadata
  "The imported `row` of a model whose result metadata the export leaves out. Its result metadata comes from its query
  and its overrides, or is left out when the `local` row, nil for a new Card, has the same overrides."
  [{query :dataset_query :as row} local]
  (cond
    (empty? query)
    row

    (= (:result_metadata_overrides row) (:result_metadata_overrides local))
    (dissoc row :result_metadata)

    :else
    (assoc row :result_metadata
           (card.metadata/infer-metadata-with-model-overrides query (dissoc row :result_metadata)))))

(defn- keep-local-metadata
  "The imported `row` of an existing Card, keeping the local `:result_metadata` and `:database_id` when it has none."
  [row]
  (cond-> row
    (nil? (:result_metadata row)) (dissoc :result_metadata)
    (nil? (:database_id row))     (dissoc :database_id)))

(defn new-card-row
  "The imported `row` of a new Card, its model metadata applied."
  [row]
  (if (queries.schema/result-metadata-derived? row)
    (derive-metadata row nil)
    (with-model-metadata row nil)))

(defn updated-card-row
  "The imported `row` of the Card `local`, holding its primary key and the columns that change, keeping the local
  Database and result metadata that the export leaves out, unless the result metadata has to be derived again."
  [row local]
  (let [row     (keep-local-metadata row)
        card    (merge local row)
        derived (cond
                  (queries.schema/result-metadata-derived? card) (derive-metadata card local)
                  (contains? row :result_metadata)               (with-model-metadata card local))]
    (if (contains? derived :result_metadata)
      (assoc row :result_metadata (:result_metadata derived))
      (dissoc row :result_metadata))))

(mr/def ::load-item
  "A load item of a Card: `:row` is the row its entity deserializes to."
  [:map [:row :map]])

(mu/defn before-load :- [:sequential ::load-item]
  "The load `items` of Cards (see [[metabase.serialization.core/before-load]]) with the dimension list of each metric
  as curated dimensions. An item from an export made before `curated_dimensions` holds its list under
  `:dimensions_for_downgrade` and `:dimension_mappings_for_downgrade`. That list becomes a curated list with the same
  dimensions, in the same order and with the same ids, and the two keys are removed from every item, so that an import
  never writes those columns. An item that holds a curated list keeps it."
  [items :- [:sequential ::load-item]]
  ;; An item's own curated list wins, so its list in the earlier format is not converted.
  (let [converted (metrics/stored-lists->curated-dimensions
                   (mapv (fn [{:keys [row]}]
                           (if (some? (:curated_dimensions row))
                             (assoc row :dimensions nil, :dimension_mappings nil)
                             (assoc row
                                    :dimensions         (:dimensions_for_downgrade row)
                                    :dimension_mappings (:dimension_mappings_for_downgrade row))))
                         items))]
    (mapv (fn [item curated-dimensions]
            (update item :row #(cond-> (dissoc % :dimensions_for_downgrade :dimension_mappings_for_downgrade)
                                 (some? curated-dimensions) (assoc :curated_dimensions curated-dimensions))))
          items converted)))
