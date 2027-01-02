(ns metabase.lib.card
  (:refer-clojure :exclude [mapv select-keys empty? not-empty])
  (:require
   [medley.core :as m]
   [metabase.lib.binning :as lib.binning]
   [metabase.lib.computed :as lib.computed]
   [metabase.lib.field.util :as lib.field.util]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.normalize :as lib.normalize]
   [metabase.lib.query :as lib.query]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.temporal-bucket :as lib.temporal-bucket]
   [metabase.lib.util :as lib.util]
   [metabase.lib.util.unique-name-generator :as lib.util.unique-name-generator]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf :refer [mapv select-keys empty? not-empty]]))

(defmethod lib.metadata.calculation/display-name-method :metadata/card
  [_query _stage-number card-metadata _style]
  ((some-fn :display-name :name) card-metadata))

(defmethod lib.metadata.calculation/metadata-method :metadata/card
  [_query _stage-number {card-name :name, :keys [display-name], :as card-metadata}]
  (cond-> card-metadata
    (not display-name) (assoc :display-name card-name)))

(defmethod lib.metadata.calculation/display-info-method :metadata/card
  [query stage-number card-metadata]
  (cond-> ((get-method lib.metadata.calculation/display-info-method :default) query stage-number card-metadata)
    (= (:type card-metadata) :question) (assoc :question? true)
    (= (:type card-metadata) :model) (assoc :model? true)
    (= (:type card-metadata) :metric) (assoc :metric? true)
    (= (lib.util/source-card-id query) (:id card-metadata)) (assoc :is-source-card true)))

(mu/defn fallback-display-name :- ::lib.schema.common/non-blank-string
  "If for some reason the metadata is unavailable. This is better than returning nothing I guess."
  [card-id :- ::lib.schema.id/card]
  (i18n/tru "Question {0}" (pr-str card-id)))

(defmethod lib.metadata.calculation/describe-top-level-key-method :source-card
  [query stage-number _k]
  (let [{:keys [source-card]} (lib.util/query-stage query stage-number)]
    (when source-card
      (or (when-let [card-metadata (lib.metadata/card query source-card)]
            (lib.metadata.calculation/display-name query stage-number card-metadata :long))
          (fallback-display-name source-card)))))

(mu/defn- infer-returned-columns :- [:maybe [:sequential ::lib.schema.metadata/column]]
  [metadata-providerable                 :- ::lib.schema.metadata/metadata-providerable
   {card-query :dataset-query :as _card} :- ::lib.schema.metadata/card]
  (when (seq card-query)
    (lib.metadata.calculation/returned-columns (lib.query/query metadata-providerable card-query))))

(mu/defn- ->card-metadata-column :- ::lib.schema.metadata/column
  "Massage possibly-legacy Card results metadata into Lib ColumnMetadata. Note that `card` might be unavailable so we
  accept both `card-id` and `card`.

  * `source-metadata-col` = (possibly snake_cased) column metadata from Card `:source-metadata`
  * `field-metadata`      = Field metadata (`:metadata/column`) from the metadata provider for the Field with ID"
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   source-metadata-col   :- ::lib.schema.metadata/lib-or-legacy-column
   card-id               :- [:maybe ::lib.schema.id/card]
   field-metadata        :- [:maybe ::lib.schema.metadata/column]]
  (let [source-metadata-col (perf/update-keys source-metadata-col u/->kebab-case-en)
        nested-field-meta   (when field-metadata
                              (lib.field.util/add-nested-display-name metadata-providerable field-metadata))
        ;; Upgrade legacy leaf display-names on `:parent-id` fields when saved before nested display-names were stored,
        ;; while preserving explicit user renames.
        source-metadata-col (cond-> source-metadata-col
                              (and nested-field-meta
                                   (:parent-id field-metadata)
                                   (= (:display-name source-metadata-col) (:display-name field-metadata)))
                              (assoc :display-name (:display-name nested-field-meta)))
        ;; Saved Card `result-metadata` (where `:lib/long-display-name` is absent) already holds the Card's finalized
        ;; `:long` or user-edited `:display-name`, even when `:lib/join-alias` was persisted on the column. Raw
        ;; un-exported `lib/returned-columns` maps carry `:lib/long-display-name` for stage-boundary finalization.
        source-metadata-col (if (:lib/long-display-name source-metadata-col)
                              (dissoc source-metadata-col :lib/display-name-overridden?)
                              (cond-> (dissoc source-metadata-col :lib/display-name-overridden?)
                                (:display-name source-metadata-col)
                                (assoc :lib/source-display-name      (:display-name source-metadata-col)
                                       :lib/display-name-overridden? true)))
        col (merge
             {:base-type :type/*, :lib/type :metadata/column}
             nested-field-meta
             (m/filter-vals some? source-metadata-col)
             {:lib/type                :metadata/column
              :lib/source-column-alias ((some-fn :lib/source-column-alias :name) source-metadata-col)})
        col (cond-> col
              (:lib/temporal-unit source-metadata-col)
              (assoc :inherited-temporal-unit (keyword (:lib/temporal-unit source-metadata-col)))

              ;; If the incoming source-metadata-col doesn't have `:semantic-type :type/FK`, drop
              ;; `:fk-target-field-id`. This comes up with metadata on SQL cards, which might be linked to their
              ;; original DB field but should not be treated as FKs unless the metadata is configured
              ;; accordingly.
              (not= (:semantic-type source-metadata-col) :type/FK)
              (assoc :fk-target-field-id nil))]
    (-> (lib.normalize/normalize ::lib.schema.metadata/column col)
        lib.field.util/update-keys-for-col-from-previous-stage
        (merge (when card-id
                 {:lib/source :source/card, :lib/card-id card-id}))
        ;; :effective-type is required, but not always set, see e.g.,
        ;; [[metabase.warehouse-schema-rest.api.table/card-result-metadata->virtual-fields]]
        (as-> $col (u/assoc-default $col :effective-type (:base-type $col))))))

(mu/defn ->card-metadata-columns :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Massage possibly-legacy Card results metadata into Lib ColumnMetadata."
  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    cols                  :- [:maybe [:or
                                      [:sequential ::lib.schema.metadata/lib-or-legacy-column]
                                      [:map {:closed true}
                                       [:columns [:sequential ::lib.schema.metadata/lib-or-legacy-column]]]]]]
   (->card-metadata-columns metadata-providerable nil cols))

  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    card-or-id-or-nil     :- [:maybe [:or ::lib.schema.id/card ::lib.schema.metadata/card]]
    cols                  :- [:maybe [:or
                                      [:sequential ::lib.schema.metadata/lib-or-legacy-column]
                                      [:map {:closed true}
                                       [:columns [:sequential ::lib.schema.metadata/lib-or-legacy-column]]]]]]
   ;; Card `result-metadata` SHOULD be a sequence of column infos, but just to be safe handle a map that
   ;; contains` :columns` as well.
   (when-let [cols (not-empty (cond
                                (map? cols)        (:columns cols)
                                (sequential? cols) cols))]
     (let [metadata-provider (lib.metadata/->metadata-provider metadata-providerable)
           card-id           (when card-or-id-or-nil (u/the-id card-or-id-or-nil))
           field-ids         (not-empty (into #{} (keep :id) cols))
           fields            (when field-ids
                               (lib.metadata.protocols/metadatas metadata-provider {:lib/type :metadata/column, :id field-ids}))
           field-id->field   (m/index-by :id fields)]
       (mapv #(->card-metadata-column metadata-provider % card-id (get field-id->field (:id %))) cols)))))

(mr/def ::column
  [:merge
   ::lib.schema.metadata/column
   [:map
    [:lib/source [:= :source/card]]]])

(mr/def ::maybe-columns
  [:maybe [:sequential {:min 1} ::column]])

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *card-metadata-columns-card-ids*
  "Used to track the ID of Cards we're resolving columns for, to avoid infinite recursion for Cards that have circular
  references between one another."
  #{})

(defn- updated-result-metadata
  "Get `:result-metadata` from Card, but merge in updated values of `:active` and `:visibility-type`."
  [metadata-providerable card]
  (when-let [saved-metadata-cols (not-empty (:result-metadata card))]
    (let [ids                       (into #{} (keep :id) saved-metadata-cols)
          id->metadata-provider-col (u/index-by :id (lib.metadata/bulk-metadata metadata-providerable :metadata/column ids))]
      (mapv (fn [saved-metadata-col]
              (merge
               saved-metadata-col
               (when-let [metadata-provider-col (id->metadata-provider-col (:id saved-metadata-col))]
                 (let [legacy? (contains? saved-metadata-col :base_type)]
                   (cond-> (select-keys metadata-provider-col [:active])
                     (contains? metadata-provider-col :visibility-type)
                     (assoc (if legacy? :visibility_type :visibility-type)
                            (:visibility-type metadata-provider-col)))))))
            saved-metadata-cols))))

(defn columns->stage-metadata
  "Normalize `cols` into a `::lib.schema.metadata/stage` map for attaching under `:lib/stage-metadata`."
  ([cols]
   (columns->stage-metadata cols nil))

  ([cols {:keys [model?]}]
   (when (seq cols)
     (let [stage-metadata (-> (lib.util/->stage-metadata cols)
                              (update :columns #(mapv (fn [col] (u/assoc-default col :base-type :type/*)) %))
                              (->> (lib.normalize/normalize ::lib.schema.metadata/stage)))]
       (cond-> stage-metadata
         model? (assoc :lib/model? true))))))

(mu/defn card->underlying-query :- ::lib.schema/query
  "Given a `card` return the underlying query that would be run if executing the Card directly. This is different from

    (lib/query mp (lib.metadata/card mp card-id))

  in that this creates a query based on the Card's `:dataset-query` (attaching `:result-metadata` to the last stage)
  rather than a query that has an empty stage with a `:source-card`.

  This is useful in cases where we want to splice in a Card's query directly (e.g., sandboxing) or for parameter
  calculation purposes."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (let [mp              (lib.metadata/->metadata-provider metadata-providerable)
        card-query      (:dataset-query card)
        result-metadata (updated-result-metadata mp card)
        stage-metadata  (columns->stage-metadata result-metadata {:model? (= (:type card) :model)})]
    (cond-> (lib.query/query mp card-query)
      stage-metadata (lib.util/update-query-stage -1 assoc :lib/stage-metadata stage-metadata))))

(mu/defn model-preserved-keys :- [:sequential :keyword]
  "Keys that can survive merging metadata from the database onto metadata computed from the query. When merging
  metadata, the types returned should be authoritative. But things like semantic_type, display_name, and description
  can be merged on top.

  Returns `:id` for native models only."
  [native-model? :- :boolean]
  (cond-> [:description :display-name :semantic-type :fk-target-field-id :settings :visibility-type
           :lib/source-display-name]
    native-model? (conj :id)))

(defn match-stage-metadata-column
  "Find the column in `stage-metadata-cols` that corresponds to `col` among `cols`, or `nil` if none matches."
  [col cols stage-metadata-cols]
  (let [desired-alias    (:lib/desired-column-alias col)
        dedup-name       (:lib/deduplicated-name col)
        col-name         (:name col)
        col-id           (:id col)
        col-aliases      (into #{} (keep :lib/desired-column-alias) cols)
        col-dedup-names  (into #{} (keep :lib/deduplicated-name) cols)
        unclaimed-alias? (fn [meta-col]
                           (let [meta-alias (:lib/desired-column-alias meta-col)]
                             (or (nil? meta-alias)
                                 (= meta-alias desired-alias)
                                 (not (contains? col-aliases meta-alias)))))
        unclaimed-dedup? (fn [meta-col]
                           (let [meta-dedup (or (:lib/deduplicated-name meta-col) (:name meta-col))]
                             (and (unclaimed-alias? meta-col)
                                  (or (nil? meta-dedup)
                                      (= meta-dedup dedup-name)
                                      (not (contains? col-dedup-names meta-dedup))))))]
    ;; Fall back from `:lib/desired-column-alias` to `:lib/deduplicated-name` (pre-0.56 joined columns stored only
    ;; `:name "ID_2"`), then non-deduplicated `:name`, then a unique unclaimed `:id`.
    (or (when desired-alias
          (m/find-first #(= (:lib/desired-column-alias %) desired-alias) stage-metadata-cols))
        (when dedup-name
          (m/find-first #(and (unclaimed-alias? %)
                              (= (or (:lib/deduplicated-name %) (:name %)) dedup-name))
                        stage-metadata-cols))
        (when (and col-name (or (nil? dedup-name) (= dedup-name col-name)))
          (m/find-first #(and (unclaimed-dedup? %)
                              (= (:name %) col-name))
                        stage-metadata-cols))
        (when (and (pos-int? col-id)
                   (= 1 (bounded-count 2 (filter #(= (:id %) col-id) cols)))
                   (= 1 (bounded-count 2 (filter #(= (:id %) col-id) stage-metadata-cols))))
          (let [candidate (m/find-first #(= (:id %) col-id) stage-metadata-cols)]
            (when (unclaimed-dedup? candidate)
              candidate))))))

(defn- overlay-model-stage-column
  [query stage-number id->raw native? col meta-col]
  (let [raw-field (get id->raw (if native? (:id meta-col) (:id col)))
        meta-dn   (let [dn (:display-name meta-col)]
                    (if (and dn raw-field (:parent-id raw-field) (= dn (:display-name raw-field)))
                      (or (lib.field.util/nested-field-display-name query raw-field) dn)
                      dn))
        preserved (-> (u/select-non-nil-keys meta-col (model-preserved-keys native?))
                      (dissoc :display-name))
        preserved (cond-> preserved
                    (and raw-field (contains? raw-field :active))
                    (assoc :active (:active raw-field))

                    (and (nil? (:fingerprint col)) (some? (:fingerprint meta-col)))
                    (assoc :fingerprint (:fingerprint meta-col))

                    (contains? #{:sensitive :retired} (:visibility-type raw-field))
                    (assoc :visibility-type (:visibility-type raw-field)))
        clear-fk? (or (and (contains? meta-col :semantic-type)
                           (not= (:semantic-type meta-col) :type/FK))
                      (and native?
                           (not= (:semantic-type preserved (:semantic-type col)) :type/FK)))
        col'      (cond-> (merge col preserved)
                    clear-fk? (assoc :fk-target-field-id nil))]
    (if (some? meta-dn)
      (assoc col'
             :display-name                 meta-dn
             :lib/original-display-name    meta-dn
             :lib/source-display-name      meta-dn
             :lib/long-display-name        meta-dn
             :lib/display-name-overridden? true)
      (assoc col'
             :display-name          (lib.metadata.calculation/display-name query stage-number col')
             :lib/long-display-name (lib.metadata.calculation/display-name query stage-number col' :long)))))

(mu/defn apply-stage-metadata :- [:sequential ::lib.schema.metadata/column]
  "Overlay `:lib/stage-metadata` onto a stage's computed `cols`.
  When `(:lib/model? stage-metadata)` is true, overlays Model column overrides (`:display-name`, `:description`,
  `:semantic-type`, `:fk-target-field-id`, `:settings`, `:visibility-type`, `:fingerprint`, and `:id` when `native?`
  is true). Otherwise, propagates only non-stale `:fingerprint` and native-sandbox coercion keys."
  ([query          :- ::lib.schema/query
    stage-number   :- :int
    cols           :- [:sequential ::lib.schema.metadata/column]
    stage-metadata :- [:maybe ::lib.schema.metadata/stage]]
   (apply-stage-metadata query stage-number cols stage-metadata nil))

  ([query          :- ::lib.schema/query
    stage-number   :- :int
    cols           :- [:sequential ::lib.schema.metadata/column]
    stage-metadata :- [:maybe ::lib.schema.metadata/stage]
    {:keys [native?], :or {native? false}} :- [:maybe [:map {:closed true} [:native? {:optional true} :boolean]]]]
   (let [meta-cols (:columns stage-metadata)]
     (if-not (and (seq cols) (seq meta-cols))
       cols
       (let [stage   (lib.util/query-stage query stage-number)
             model?  (boolean (or (:lib/model? stage-metadata)
                                  (when-some [source-card-id (:qp/stage-is-from-source-card stage)]
                                    (= (:type (lib.metadata/card query source-card-id)) :model))))
             raw-ids (when model?
                       (into #{} (keep :id) (if native? meta-cols cols)))
             id->raw (when (seq raw-ids)
                       (u/index-by :id (lib.metadata/bulk-metadata query :metadata/column raw-ids)))]
         (mapv
          (fn [col]
            (if-some [meta-col (match-stage-metadata-column col cols meta-cols)]
              (if model?
                (overlay-model-stage-column query stage-number id->raw native? col meta-col)
                (cond-> col
                  (and (nil? (:fingerprint col)) (some? (:fingerprint meta-col)))
                  (assoc :fingerprint (:fingerprint meta-col))

                  (:qp/native-sandbox-column.force-coercion-strategy meta-col)
                  (merge (select-keys meta-col [:qp/native-sandbox-column.force-coercion-strategy
                                                :qp/native-sandbox-column.propagate-coercion?]))))
              col))
          cols))))))

(mu/defn- card-cols* :- [:maybe [:sequential ::lib.schema.metadata/column]]
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (if-let [saved-cols (or (not-empty (:fields card))
                          (not-empty (updated-result-metadata metadata-providerable card)))]
    (some->> (->card-metadata-columns metadata-providerable card saved-cols)
             (mapv lib.field.util/strip-expression-field-ids))
    (when-let [inferred-cols (not-empty (infer-returned-columns metadata-providerable card))]
      (let [card-id (:id card)]
        (into []
              (comp (map lib.field.util/strip-expression-field-ids)
                    (map lib.field.util/update-keys-for-col-from-previous-stage)
                    (map (fn [col]
                           (-> (merge col (when card-id {:lib/source :source/card, :lib/card-id card-id}))
                               (u/assoc-default :effective-type (:base-type col))))))
              inferred-cols)))))

(mu/defn- source-model-card :- [:maybe ::lib.schema.metadata/card]
  "If `card` itself has a source card that is a Model, return that source card."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (when-let [card-query (some->> (:dataset-query card) not-empty (lib.query/query metadata-providerable))]
    (when-let [source-card-id (lib.util/source-card-id card-query)]
      (when-not (= source-card-id (:id card))
        (let [source-card (lib.metadata/card metadata-providerable source-card-id)]
          (when (= (:type source-card) :model)
            source-card))))))

(mu/defn merge-model-metadata :- [:sequential ::lib.schema.metadata/column]
  "Merge metadata from source model metadata into result cols.

  Options:
  - `:native-model?`    — when true, also overrides `:id` from model metadata.
  - `:own-model-query?` — when true, aggregation columns are also merged (the model's own aggregation results should
    preserve user-customized names). When false (default), aggregation columns are skipped because the computed name
    (e.g. 'Sum of Price') is better than the model's custom name when the model is used as a source for an outer query."
  ([result-cols :- [:maybe [:sequential ::lib.schema.metadata/column]]
    model-cols  :- [:maybe [:sequential ::lib.schema.metadata/column]]]
   (merge-model-metadata result-cols model-cols {}))
  ([result-cols :- [:maybe [:sequential ::lib.schema.metadata/column]]
    model-cols  :- [:maybe [:sequential ::lib.schema.metadata/column]]
    {:keys [native-model? own-model-query?]
     :or   {native-model? false, own-model-query? false}} :- [:map {:closed true}
                                                              [:native-model?    {:optional true} :boolean]
                                                              [:own-model-query? {:optional true} :boolean]]]
   (cond
     (empty? model-cols)
     (not-empty result-cols)

     (empty? result-cols)
     (not-empty model-cols)

     :else
     (mapv (fn [result-col]
             (merge
              result-col
              (when (or own-model-query?
                        (not (contains? #{:source/aggregations :source/expressions} (:lib/source result-col))))
                (when-let [model-col (match-stage-metadata-column result-col result-cols model-cols)]
                  (let [model-col (u/select-non-nil-keys model-col (model-preserved-keys native-model?))]
                    (if own-model-query?
                      (cond-> model-col
                        (:display-name model-col)
                        (assoc :lib/original-display-name (:display-name model-col)))
                      (let [temporal-unit (lib.temporal-bucket/raw-temporal-bucket result-col)
                            binning       (lib.binning/binning result-col)
                            semantic-type ((some-fn model-col result-col) :semantic-type)
                            model-col     (cond-> model-col
                                            temporal-unit
                                            (update :display-name
                                                    lib.temporal-bucket/ensure-ends-with-temporal-unit
                                                    temporal-unit)

                                            binning
                                            (update :display-name
                                                    lib.binning/ensure-ends-with-binning
                                                    binning
                                                    semantic-type))]
                        (cond-> model-col
                          (:display-name model-col)
                          (assoc :lib/original-display-name (:display-name model-col))))))))))
           result-cols))))

(mu/defn card-returned-columns :- [:maybe ::maybe-columns]
  "Get a normalized version of the saved metadata associated with Card metadata."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (when-not (contains? *card-metadata-columns-card-ids* (:id card))
    (binding [*card-metadata-columns-card-ids* (conj *card-metadata-columns-card-ids* (:id card))]
      (let [result-cols   (card-cols* metadata-providerable card)
            ;; don't pull in metadata from parent model if we ourself are a model
            model-card    (when-not (= (:type card) :model)
                            (source-model-card metadata-providerable card))
            model-cols    (when model-card
                            (card-returned-columns metadata-providerable model-card))
            ;; the BE passes metadata to the FE as virtual tables that contain `:type` and `:fields` but not `:dataset-query`
            ;; in this case we should not override the `:id` and assume that the `card` metadata is up-to-date
            ;; see (metabase#68012) for more details
            native-model? (and (some? model-card)
                               (some? (:dataset-query model-card))
                               (-> (card->underlying-query metadata-providerable model-card)
                                   (lib.util/native-stage? -1)))]
        (not-empty
         (into []
               ;; do not truncate the desired column aliases coming back in card metadata, if the query returns a
               ;; 'crazy long' column name then we need to use that in the next stage.
               ;; See [[metabase.lib.card-test/propagate-crazy-long-identifiers-from-card-metadata-test]]
               (lib.field.util/add-source-and-desired-aliases-xform metadata-providerable (lib.util.unique-name-generator/non-truncating-unique-name-generator))
               (cond-> result-cols
                 (seq model-cols) (merge-model-metadata model-cols {:native-model? native-model?}))))))))

(mu/defn saved-question-metadata :- ::maybe-columns
  "Metadata associated with a Saved Question with `card-id`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card-id               :- ::lib.schema.id/card]
  ;; it seems like in some cases (unit tests) the FE is renaming `:result-metadata` to `:fields`, not 100% sure why
  ;; but handle that case anyway. (#29739)
  (when-let [card (lib.metadata/card metadata-providerable card-id)]
    (card-returned-columns metadata-providerable card)))

(mu/defmethod lib.metadata.calculation/returned-columns-method :metadata/card :- ::lib.metadata.calculation/returned-columns
  [query         :- ::lib.schema/query
   _stage-number :- :int
   card          :- ::lib.schema.metadata/card
   options       :- [:maybe ::lib.metadata.calculation/visible-columns.options]]
  (lib.computed/with-cache-sticky* query
    [::returned-columns (:id card) (lib.metadata.calculation/cacheable-options options)]
    (fn []
      (mapv (fn [col]
              (assoc col :lib/source :source/card, :lib/card-id (:id card)))
            (if (= (:type card) :metric)
              (let [metric-query (-> card
                                     :dataset-query
                                     (lib.util/update-query-stage -1 dissoc :aggregation :breakout))]
                (lib.metadata.calculation/returned-columns
                 (assoc metric-query :lib/metadata (:lib/metadata query))
                 -1
                 (lib.util/query-stage metric-query -1)
                 options))
              (card-returned-columns query card))))))

(mu/defn source-card-type :- [:maybe ::lib.schema.metadata/card.type]
  "The type of the query's source-card, if it has one."
  [query :- ::lib.schema/query]
  (some-> query lib.metadata.calculation/primary-source-card :type))

(mu/defn source-card-is-model? :- :boolean
  "Is the query's source-card a model?"
  [query :- ::lib.schema/query]
  (= (source-card-type query) :model))
