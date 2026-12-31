(ns metabase.lib.card
  (:refer-clojure :exclude [mapv select-keys empty? not-empty])
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.lib.binning :as lib.binning]
   [metabase.lib.computed :as lib.computed]
   [metabase.lib.display-name :as lib.display-name]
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
  "The `:result-metadata` of `card` with the current `:active` and `:visibility-type` of each Field. A model keeps its
  own `:visibility-type`, which people can edit, except for a column that must not be offered in queries at all."
  [metadata-providerable card]
  (when-let [saved-metadata-cols (not-empty (:result-metadata card))]
    (let [ids                       (into #{} (keep :id) saved-metadata-cols)
          id->metadata-provider-col (u/index-by :id (lib.metadata/bulk-metadata metadata-providerable :metadata/column ids))]
      (mapv (fn [saved-metadata-col]
              (merge
               saved-metadata-col
               (when-let [metadata-provider-col (id->metadata-provider-col (:id saved-metadata-col))]
                 (let [visibility-key   (if (contains? saved-metadata-col :base_type) :visibility_type :visibility-type)
                       visibility-type  (:visibility-type metadata-provider-col)
                       keep-visibility? (and (= (:type card) :model)
                                             (not (contains? #{:sensitive :retired} visibility-type))
                                             (some? (get saved-metadata-col visibility-key)))]
                   (cond-> (select-keys metadata-provider-col [:active])
                     (and (contains? metadata-provider-col :visibility-type)
                          (not keep-visibility?))
                     (assoc visibility-key visibility-type))))))
            saved-metadata-cols))))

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

(mu/defn merge-model-metadata :- [:sequential ::lib.schema.metadata/column]
  "Merge the edits of a model into `result-cols`, the result columns of the model's own query: the values of the
  [[model-preserved-keys]] that the column of `model-cols` with the same name has. `native-model?` says whether the
  query of the model is native."
  [result-cols   :- [:maybe [:sequential ::lib.schema.metadata/column]]
   model-cols    :- [:maybe [:sequential ::lib.schema.metadata/column]]
   native-model? :- :boolean]
  (cond
    (empty? model-cols)
    (not-empty result-cols)

    (empty? result-cols)
    (not-empty model-cols)

    :else
    (let [name->model-col (m/index-by :name model-cols)]
      (mapv (fn [result-col]
              (merge result-col
                     (some-> (get name->model-col (:name result-col))
                             (u/select-non-nil-keys (model-preserved-keys native-model?)))))
            result-cols))))

(def ^:private join-keys
  "Keys that say which join inside a Card a column is from, and that add the name of that join to its display name."
  [:lib/original-fk-field-id
   :lib/original-fk-field-name
   :lib/original-fk-join-alias
   :lib/original-join-alias])

(mu/defn- add-bucket-names :- [:maybe :string]
  "Add the names of the temporal unit and the binning that `col` has from inside a Card to `display-name`."
  [display-name                                                                       :- [:maybe :string]
   {:keys [semantic-type inherited-temporal-unit], :lib/keys [original-binning], :as _col} :- ::lib.schema.metadata/column]
  (cond-> display-name
    inherited-temporal-unit (lib.temporal-bucket/ensure-ends-with-temporal-unit inherited-temporal-unit)
    original-binning        (lib.binning/ensure-ends-with-binning original-binning semantic-type)))

(mu/defn- keep-display-name :- ::lib.schema.metadata/column
  "Update what the display name of `model-col` is calculated from, so that everything calculated later starts from the
  display name that the model gives the column, which people can edit. The names of a join, a temporal unit and a
  binning that Lib added to the display name are not part of it: Lib adds them again."
  [{:keys     [display-name]
    :lib/keys [original-display-name original-join-alias original-fk-field-id]
    :as       model-col} :- ::lib.schema.metadata/column]
  (let [separator    lib.display-name/join-display-name-separator
        joined-name? (cond
                       (nil? display-name)  false
                       original-fk-field-id (str/includes? display-name separator)
                       original-join-alias  (str/starts-with? display-name (str original-join-alias separator)))
        own-name     (cond-> display-name
                       joined-name? lib.display-name/strip-join-display-name)
        calculated?  (and original-display-name
                          (= own-name (add-bucket-names original-display-name model-col)))]
    (cond-> model-col
      ;; without these the name of the join is not added
      (not joined-name?)               (as-> $col (apply dissoc $col join-keys))
      (and own-name (not calculated?)) (assoc :lib/original-display-name own-name))))

(mu/defn- card-cols* :- [:maybe [:sequential ::lib.schema.metadata/column]]
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (if-let [saved-cols (or (not-empty (:fields card))
                          (not-empty (updated-result-metadata metadata-providerable card)))]
    (cond->> (->card-metadata-columns metadata-providerable card saved-cols)
      (= (:type card) :model) (mapv keep-display-name))
    (some->> (not-empty (infer-returned-columns metadata-providerable card))
             (->card-metadata-columns metadata-providerable card))))

(mu/defn- source-model-card :- [:maybe ::lib.schema.metadata/card]
  "If `card` itself has a source card that is a Model, return that source card."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (when-let [card-query (some->> (:dataset-query card) not-empty (lib.query/query metadata-providerable))]
    (when-let [source-card-id (lib.util/source-card-id card-query)]
      ;; TODO (eric 2026-01-29): this self-reference check is not reachable from the current callers.
      ;; I suggest we delete this check.
      (when-not (= source-card-id (:id card))
        (let [source-card (lib.metadata/card metadata-providerable source-card-id)]
          (when (= (:type source-card) :model)
            source-card))))))

(mu/defn- same-column? :- :boolean
  "Whether `col`, a column of a question on a model, can be the column `model-col` of that model, which has the same
  name. It can't if it is from another join or expression. Metadata without the Lib keys doesn't say where a column is
  from, so then it can."
  [col       :- ::lib.schema.metadata/column
   model-col :- ::lib.schema.metadata/column]
  ;; IDs can't tell: metadata saved by 55 has wrong ones (#65532), and the ID of a column of a native model can be
  ;; edited.
  (perf/every? (fn [k]
                 (or (nil? (k col))
                     (= (k col) (k model-col))))
               [:lib/original-join-alias :lib/original-fk-field-id :lib/original-expression-name]))

(mu/defn- merge-source-model-columns :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Update `cols`, the columns of a question on `model-card`, with the current metadata of the model."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   model-card            :- ::lib.schema.metadata/card
   cols                  :- [:maybe [:sequential ::lib.schema.metadata/column]]]
  (let [name->model-col (m/index-by :name (card-cols* metadata-providerable model-card))
        ;; the BE passes metadata to the FE as virtual tables that contain `:type` and `:fields` but not `:dataset-query`
        ;; in this case we should not override the `:id` and assume that the `card` metadata is up-to-date
        ;; see (metabase#68012) for more details
        native-model?   (and (some? (:dataset-query model-card))
                             (-> (card->underlying-query metadata-providerable model-card)
                                 (lib.util/native-stage? -1)))]
    (mapv (fn [col]
            (let [model-col (get name->model-col (:name col))]
              (if (and model-col (same-column? col model-col))
                (let [edited-keys (conj (model-preserved-keys native-model?) :lib/original-display-name)
                      col         (merge col (u/select-non-nil-keys model-col edited-keys))]
                  (m/update-existing col :display-name add-bucket-names col))
                col)))
          cols)))

(mu/defn card-returned-columns :- [:maybe ::maybe-columns]
  "The columns that Lib gives a query that uses `card` as its source, with the edits of a model applied, so that the
  query doesn't have to know whether they are from a model. They come from the saved metadata of `card`, or from its
  query if it has none. If the saved metadata of a question is old, its results can have newer values.

  The columns that remappings add to the Card's own results are left out."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (when-not (contains? *card-metadata-columns-card-ids* (:id card))
    (binding [*card-metadata-columns-card-ids* (conj *card-metadata-columns-card-ids* (:id card))]
      (let [cols       (card-cols* metadata-providerable card)
            ;; don't pull in metadata from parent model if we ourself are a model
            model-card (when-not (= (:type card) :model)
                         (source-model-card metadata-providerable card))]
        (not-empty
         (into []
               ;; do not truncate the desired column aliases coming back in card metadata, if the query returns a
               ;; 'crazy long' column name then we need to use that in the next stage.
               ;; See [[metabase.lib.card-test/propagate-crazy-long-identifiers-from-card-metadata-test]]
               (comp (lib.field.util/add-source-and-desired-aliases-xform metadata-providerable (lib.util.unique-name-generator/non-truncating-unique-name-generator))
                     (remove :remapped-from))
               (if model-card
                 (merge-source-model-columns metadata-providerable model-card cols)
                 cols)))))))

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
