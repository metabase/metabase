(ns metabase.lib.card
  (:refer-clojure :exclude [mapv select-keys empty? not-empty])
  (:require
   [medley.core :as m]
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
   [metabase.lib.util :as lib.util]
   [metabase.lib.util.unique-name-generator :as lib.util.unique-name-generator]
   [metabase.lib.walk.util :as lib.walk.util]
   [metabase.types.core :as types]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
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

(mu/defn- ->card-metadata-column :- ::lib.schema.metadata/column
  "Massage possibly-legacy Card results metadata into Lib ColumnMetadata.

  * `source-metadata-col` = (possibly snake_cased) column metadata from Card `:source-metadata`
  * `field-metadata`      = Field metadata (`:metadata/column`) from the metadata provider for the Field with ID"
  [source-metadata-col :- ::lib.schema.metadata/lib-or-legacy-column
   card-id             :- [:maybe ::lib.schema.id/card]
   field-metadata      :- [:maybe ::lib.schema.metadata/column]]
  (let [source-metadata-col (-> source-metadata-col
                                (perf/update-keys u/->kebab-case-en))
        col (merge
             {:base-type :type/*, :lib/type :metadata/column}
             field-metadata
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
       (mapv #(->card-metadata-column % card-id (get field-id->field (:id %))) cols)))))

(mu/defn- infer-returned-columns :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "The columns that a query on `card` gets from it, as its own query returns them now."
  [metadata-providerable                :- ::lib.schema.metadata/metadata-providerable
   {card-query :dataset-query, :as card} :- ::lib.schema.metadata/card]
  (when (seq card-query)
    ;; the names in saved metadata are long too
    (binding [lib.metadata.calculation/*display-name-style* :long]
      (->> (lib.query/query metadata-providerable card-query)
           lib.metadata.calculation/returned-columns
           (->card-metadata-columns metadata-providerable card)))))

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

(mu/defn- with-current-field-properties :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Give `cols`, the columns from the metadata of `card`, the current `:active` and `:visibility-type` of their Fields,
  and the current types of a Field that doesn't have the coercion that was saved. A model keeps its own
  `:visibility-type`, which people can edit, unless that of the Field is `:sensitive` or `:retired`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card
   cols                  :- [:maybe [:sequential ::lib.schema.metadata/column]]]
  (let [id->field (m/index-by :id (lib.metadata/bulk-metadata metadata-providerable :metadata/column
                                                              (into #{} (keep :id) cols)))]
    (mapv (fn [{:keys [id coercion-strategy], :as col}]
            (let [{:keys [visibility-type], :as field} (id->field id)
                  keep-visibility?                     (and (= (:type card) :model)
                                                            (not (contains? #{:sensitive :retired} visibility-type)))
                  old-coercion?                        (and field
                                                            coercion-strategy
                                                            (not= coercion-strategy (:coercion-strategy field)))]
              (merge (cond-> col
                       old-coercion? (dissoc :coercion-strategy))
                     (select-keys field (cond-> [:active]
                                          (not keep-visibility?) (conj :visibility-type)
                                          old-coercion?          (conj :coercion-strategy :base-type :effective-type))))))
          cols)))

(mu/defn card->underlying-query :- ::lib.schema/query
  "Given a `card` return the underlying query that would be run if executing the Card directly. This is different from

    (lib/query mp (lib.metadata/card mp card-id))

  in that this creates a query based on the Card's `:dataset-query` (attaching `:result-metadata` to the last stage)
  rather than a query that has an empty stage with a `:source-card`.

  This is useful in cases where we want to splice in a Card's query directly (e.g., sanboxing) or for parameter
  calculation purposes."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (let [mp                                                            (lib.metadata/->metadata-provider metadata-providerable)
        {card-query :dataset-query, result-metadata :result-metadata} card]
    (cond-> (lib.query/query mp card-query)
      result-metadata (lib.util/update-query-stage -1 assoc :lib/stage-metadata (lib.normalize/->normalized-stage-metadata result-metadata)))))

(mu/defn model-preserved-keys :- [:sequential :keyword]
  "Keys that can survive merging metadata from the database onto metadata computed from the query. When merging
  metadata, the types returned should be authoritative. But things like semantic_type, display_name, and description
  can be merged on top.

  Returns `:id` for native models only."
  [native-model? :- :boolean]
  (cond-> [:description :display-name :semantic-type :fk-target-field-id :settings :visibility-type]
    native-model? (conj :id)))

(mu/defn- same-columns :- [:sequential [:maybe ::lib.schema.metadata/column]]
  "For each of `cols`, the columns that the query of a Card returns, the same column in `card-cols`, the columns from
  the metadata of that Card, or nil."
  [card-cols :- [:maybe [:sequential ::lib.schema.metadata/column]]
   cols      :- [:maybe [:sequential ::lib.schema.metadata/column]]]
  (let [col-alias    (some-fn :lib/desired-column-alias :lib/source-column-alias :name)
        alias->col   (m/index-by col-alias card-cols)
        id->cols     (group-by :id card-cols)
        col-aliases  (into #{} (map col-alias) cols)
        with-alias   (fn [{:keys [id]} card-alias]
                       (when-some [card-col (get alias->col card-alias)]
                         ;; not a column of another Field that had this name before
                         (when (or (nil? id) (contains? #{nil id} (:id card-col)))
                           card-col)))
        only-with-id (fn [{:keys [id]}]
                       (let [same-id (when id
                                       (get id->cols id))]
                         (when (= (count same-id) 1)
                           (first same-id))))]
    (mapv (fn [{:lib/keys [deduplicated-name], :as col}]
            ;; The alias comes first: a Card can return several columns with one ID (e.g. with different bucketing
            ;; units), and an expression that is only a field has the ID of that field in the columns of the query, but
            ;; not in the metadata of the Card.
            (or (with-alias col (col-alias col))
                ;; on very old saved Card metadata the alias might be something like `ID_2` rather than `Products__ID`
                (only-with-id col)
                (when-not (contains? col-aliases deduplicated-name)
                  (with-alias col deduplicated-name))))
          cols)))

(mu/defn merge-model-metadata :- [:sequential ::lib.schema.metadata/column]
  "Merge the edits of a model into `result-cols`, the result columns of the model's own query. Each column takes the
  values of the [[model-preserved-keys]] from the same column in `model-cols`. Without `result-cols`, returns
  `model-cols`. `native-model?` says whether the query of the model is native."
  [result-cols   :- [:maybe [:sequential ::lib.schema.metadata/column]]
   model-cols    :- [:sequential ::lib.schema.metadata/column]
   native-model? :- :boolean]
  (if (empty? result-cols)
    model-cols
    (mapv (fn [result-col model-col]
            (merge result-col (u/select-non-nil-keys model-col (model-preserved-keys native-model?))))
          result-cols
          ;; the `:id` in a native model is an edit too, so it doesn't tell which column it is
          (same-columns model-cols (cond->> result-cols
                                     native-model? (map #(dissoc % :id)))))))

(mu/defn- known-query-on-cards? :- :boolean
  "Whether `query` uses other Cards, and the metadata provider has everything that it uses."
  [query :- ::lib.schema/query]
  (let [card-ids (lib.walk.util/all-source-card-ids query)]
    (boolean
     (and card-ids
          ;; the provider in the browser has only what was loaded, and that can lack e.g. a Table that a question
          ;; joins. A Table is loaded with all its Fields.
          (perf/every? (fn [[metadata-type ids]]
                         (= (count (lib.metadata/bulk-metadata query metadata-type ids))
                            (count ids)))
                       {:metadata/card    card-ids
                        :metadata/table   (lib.walk.util/all-source-table-ids query)
                        :metadata/column  (lib.walk.util/all-field-ids query)
                        :metadata/segment (lib.walk.util/all-segment-ids query)
                        :metadata/measure (lib.walk.util/all-measure-ids query)})))))

(mu/defn- measured-types :- [:maybe [:map
                                     [:base-type      ::lib.schema.common/base-type]
                                     [:effective-type ::lib.schema.common/base-type]]]
  "The types of `card-col`, a column from the metadata of a Card, which can come from a run, if they still fit `col`,
  the same column as the query of the Card returns it. A run knows more than the query, e.g. that a date plus some hours
  is a datetime."
  [card-col :- [:maybe ::lib.schema.metadata/column]
   col      :- ::lib.schema.metadata/column]
  (let [effective-type (some-fn :effective-type :base-type)]
    (when (and card-col
               ;; the type that a coercion gives is known, and the coercion can be newer than the run
               (not (:coercion-strategy col))
               ;; a saved Date can be older than a change of the source Card that made the column a datetime, and a
               ;; filter on a datetime also works if the column has only dates, but not the other way around
               (or (not (isa? (effective-type col) :type/HasTime))
                   (isa? (effective-type card-col) :type/HasTime))
               (or (= (:base-type col) :type/*)
                   ;; e.g. Integer and Decimal are both numbers
                   (not= (types/most-specific-common-ancestor (effective-type card-col) (effective-type col))
                         :type/*)))
      {:base-type      (:base-type card-col)
       :effective-type (effective-type card-col)})))

(mu/defn add-card-metadata :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Merge what `card-cols`, the columns from the metadata of `card`, decide into `cols`, the columns that its query
  returns: what a run measured, the edits of a model, and the `:id` of a column that has none."
  [card      :- ::lib.schema.metadata/card
   card-cols :- [:maybe [:sequential ::lib.schema.metadata/column]]
   cols      :- [:maybe [:sequential ::lib.schema.metadata/column]]]
  (let [final-keys (cond-> [:fingerprint]
                     (= (:type card) :model) (into (model-preserved-keys false)))]
    (mapv (fn [col card-col]
            (-> (merge col
                       (measured-types card-col col)
                       (u/select-non-nil-keys card-col final-keys))
                ;; running a Card can find the Field of a column that Lib doesn't know, e.g. of an expression of a
                ;; source Card that is only a field
                (u/assoc-default :id (:id card-col))))
          cols
          (same-columns card-cols cols))))

(mu/defn- calculated-columns :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "The columns of `card` as its query returns them now, or nil if the query is broken, e.g. because an expression that
  it uses is gone from its source Card."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (try
    (infer-returned-columns metadata-providerable card)
    (catch #?(:clj Throwable :cljs :default) e
      ;; every read of a broken question logs this, so it has no stack trace
      (log/warnf "Can't calculate the columns of Card %s: %s" (:id card) (ex-message e)))))

(mu/defn- card-cols* :- [:maybe [:sequential ::lib.schema.metadata/column]]
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (let [saved-cols (->> (or (not-empty (:fields card)) (:result-metadata card))
                        (->card-metadata-columns metadata-providerable card)
                        (with-current-field-properties metadata-providerable card))]
    (cond
      (empty? saved-cols)
      (infer-returned-columns metadata-providerable card)

      ;; if someone edits a model, then the saved metadata of the questions that use it is old, but the columns that
      ;; their queries return have the edits
      (and (not= (:type card) :model)
           (not (:lib/saved-columns-only? card))
           (some->> (not-empty (:dataset-query card))
                    (lib.query/query metadata-providerable)
                    known-query-on-cards?))
      (or (some->> (calculated-columns metadata-providerable card)
                   (add-card-metadata card saved-cols))
          saved-cols)

      :else
      saved-cols)))

(mu/defn card-returned-columns :- [:maybe ::maybe-columns]
  "The columns that a query on `card`, a model or a question, gets from it, with the edits of a model applied. If the
  query of a question uses other Cards, and it is broken or the metadata provider doesn't have everything that it uses,
  or the question has `:lib/saved-columns-only?`, then the columns can lack edits made after the question was saved.

  The columns that remappings add to the Card's own results are left out."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (when-not (contains? *card-metadata-columns-card-ids* (:id card))
    (binding [*card-metadata-columns-card-ids* (conj *card-metadata-columns-card-ids* (:id card))]
      (not-empty
       (into []
             ;; do not truncate the desired column aliases coming back in card metadata, if the query returns a
             ;; 'crazy long' column name then we need to use that in the next stage.
             ;; See [[metabase.lib.card-test/propagate-crazy-long-identifiers-from-card-metadata-test]]
             (comp (lib.field.util/add-source-and-desired-aliases-xform
                    metadata-providerable
                    (lib.util.unique-name-generator/non-truncating-unique-name-generator))
                   (remove :remapped-from))
             (card-cols* metadata-providerable card))))))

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
