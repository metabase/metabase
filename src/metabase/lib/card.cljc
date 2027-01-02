(ns metabase.lib.card
  (:refer-clojure :exclude [mapv select-keys some empty? not-empty])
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
   [metabase.util.performance :as perf :refer [mapv select-keys some empty? not-empty]]))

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

(defn- legacy-binning-info->binning
  [binning-info]
  (when (map? binning-info)
    (let [m        (perf/update-keys binning-info u/->kebab-case-en)
          strategy (some-> (or (:strategy m) (:binning-strategy m)) keyword)]
      (when strategy
        (-> (select-keys m [:num-bins :bin-width :min-value :max-value])
            (m/filter-vals some?)
            (assoc :strategy strategy))))))

(defn- peel-trailing-colon-part
  [s protected-base]
  (let [sep lib.display-name/column-display-name-separator
        idx (str/last-index-of s sep)]
    (if (and idx
             (pos? idx)
             (< (+ idx (count sep)) (count s))
             (not= s protected-base))
      (subs s 0 idx)
      s)))

(mu/defn- parse-model-column-display-name :- [:map {:closed true}
                                              [:base-display-name :string]
                                              [:join-display-name [:maybe :string]]]
  "Decompose a Model column's saved `display-name` into its undecorated `:base-display-name` and optional
  `:join-display-name` according to the decorations active on `col`."
  [saved-display-name    :- :string
   col-base              :- :string
   has-join?             :- :boolean
   has-binning?          :- :boolean
   has-bucketing?        :- :boolean
   raw-leaf-display-name :- [:maybe :string]]
  (let [join-sep                 lib.display-name/join-display-name-separator
        arrow-idx                (when has-join?
                                   (str/index-of saved-display-name join-sep))
        [join-prefix unprefixed] (if (and arrow-idx
                                          (pos? arrow-idx)
                                          (< (+ arrow-idx (count join-sep)) (count saved-display-name)))
                                   [(subs saved-display-name 0 arrow-idx)
                                    (subs saved-display-name (+ arrow-idx (count join-sep)))]
                                   [nil saved-display-name])
        stripped                 (cond-> unprefixed
                                   has-bucketing? (peel-trailing-colon-part col-base)
                                   has-binning?   (peel-trailing-colon-part col-base))
        base-name                (if (and raw-leaf-display-name (= stripped raw-leaf-display-name))
                                   col-base
                                   stripped)]
    {:base-display-name base-name
     :join-display-name join-prefix}))

(def ^:private strict-visibility-types
  #{:sensitive :retired})

(defn- non-field-mbql-column?
  [col]
  (boolean (or (= (:lib/source col) :source/aggregations)
               (= (:lib/source col) :source/expressions)
               (:lib/expression-name col)
               (:lib/original-expression-name col))))

(mu/defn model-preserved-keys :- [:sequential :keyword]
  "Keys that can survive merging metadata from the database onto metadata computed from the query. When merging
  metadata, the types returned should be authoritative. But things like semantic_type, display_name, and description
  can be merged on top.

  Returns `:id` for native models only."
  [native-model? :- :boolean]
  (cond-> [:description :display-name :semantic-type :fk-target-field-id :settings :visibility-type]
    native-model? (conj :id)))

(mu/defn- apply-model-column-override :- ::lib.schema.metadata/column
  "Overlay one Model column `meta-col` onto computed column `col`."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   col                   :- ::lib.schema.metadata/column
   meta-col              :- :map
   {:keys [native-model? own-model-stage? live-fields-by-id]
    :or   {native-model? false, own-model-stage? false}}
   :- [:map {:closed true}
       [:native-model?     {:optional true} :boolean]
       [:own-model-stage?  {:optional true} :boolean]
       [:live-fields-by-id {:optional true} [:maybe [:map-of ::lib.schema.id/field ::lib.schema.metadata/column]]]]]
  (let [non-field?     (and (not native-model?) (non-field-mbql-column? col))
        nullable-keys  (if non-field?
                         [:description :settings]
                         [:description :semantic-type :fk-target-field-id :settings])
        col'           (reduce (fn [acc k]
                                 (if (contains? meta-col k)
                                   (assoc acc k (get meta-col k))
                                   acc))
                               col
                               nullable-keys)
        col'           (cond-> col'
                         (and non-field?
                              (contains? meta-col :semantic-type)
                              (not= (:semantic-type meta-col) :type/FK))
                         (assoc :semantic-type (:semantic-type meta-col))

                         (and native-model? (pos-int? (:id meta-col)))
                         (assoc :id (:id meta-col))

                         (and native-model? (pos-int? (:table-id meta-col)) (nil? (:table-id col')))
                         (assoc :table-id (:table-id meta-col))

                         (and (nil? (:fingerprint col')) (some? (:fingerprint meta-col)))
                         (assoc :fingerprint (:fingerprint meta-col))

                         (some? (:visibility-type meta-col))
                         (assoc :visibility-type (:visibility-type meta-col)))
        col'           (cond-> col'
                         (not= (:semantic-type col') :type/FK)
                         (as-> $c
                               (if (or (contains? meta-col :fk-target-field-id)
                                       (some? (:fk-target-field-id col)))
                                 (assoc $c :fk-target-field-id nil)
                                 (dissoc $c :fk-target-field-id))))
        live-field     (when-let [field-id (:id col')]
                         (or (get live-fields-by-id field-id)
                             (lib.metadata/field metadata-providerable field-id)))
        col'           (cond-> col'
                         (and live-field (contains? live-field :active))
                         (assoc :active (:active live-field))

                         (and live-field (contains? strict-visibility-types (:visibility-type live-field)))
                         (assoc :visibility-type (:visibility-type live-field)))
        saved-display  (not-empty (:display-name meta-col))]
    (if-not saved-display
      col'
      (let [col-base       (lib.field.util/default-column-display-name col')
            current-join   (if (contains? col' :lib/join-display-name)
                             (:lib/join-display-name col')
                             (or (lib.field.util/fk-join-display-name
                                  metadata-providerable (:fk-field-id col') (:table-id col'))
                                 (:lib/join-alias col')))
            inherited-join (or (:lib/original-join-display-name col')
                               (lib.field.util/fk-join-display-name
                                metadata-providerable (:lib/original-fk-field-id col') (:table-id col'))
                               (:lib/original-join-alias col'))
            has-join?      (boolean (or current-join
                                        inherited-join
                                        (some-> ((some-fn :ident :model/inner-ident) meta-col)
                                                (str/includes? "join["))))
            eff-unit       (let [u (:lib/temporal-unit col')]
                             (if (and u (not= u :default))
                               u
                               (:inherited-temporal-unit col')))
            has-bucketing? (some? eff-unit)
            has-binning?   (some? (or (:lib/binning col') (:lib/original-binning col')))
            raw-leaf-name  (when (and (:parent-id col') live-field)
                             (:display-name live-field))
            {:keys [base-display-name join-display-name]}
            (parse-model-column-display-name saved-display col-base has-join? has-binning? has-bucketing? raw-leaf-name)
            unchanged-agg? (and (:lib/long-display-name col')
                                (= saved-display (:lib/long-display-name col')))
            in-join-stage? (boolean (or (:lib/join-alias col') (:fk-field-id col')))
            effective-join (or join-display-name :none)
            col'           (-> col'
                               (cond-> (not unchanged-agg?)
                                 (-> (assoc :lib/original-display-name base-display-name)
                                     (dissoc :lib/long-display-name)))
                               (cond-> has-join?
                                 (as-> $c
                                       (if in-join-stage?
                                         (-> $c
                                             (assoc :lib/join-display-name effective-join)
                                             (dissoc :lib/original-join-display-name))
                                         (-> $c
                                             (dissoc :lib/join-display-name)
                                             (assoc :lib/original-join-display-name effective-join))))))
            recomputed     (if (and own-model-stage?
                                    (not (and raw-leaf-name (= saved-display raw-leaf-name))))
                             saved-display
                             (lib.metadata.calculation/display-name-method metadata-providerable 0 col' :long))]
        (assoc col' :display-name recomputed)))))

(defn- effective-column-unit
  [col]
  (let [u (:lib/temporal-unit col)]
    (if (and u (not= u :default))
      u
      ((some-fn :inherited-temporal-unit :unit) col))))

(defn- match-stage-metadata-column
  [col meta-cols col-id-counts meta-id-counts used-indexes native-stage?]
  (let [non-field?     (and (not native-stage?) (non-field-mbql-column? col))
        col-id         (when (and (not non-field?) (pos-int? (:id col)))
                         (:id col))
        col-unit       (effective-column-unit col)
        compatible-id? (fn [mc]
                         (let [mc-id (when (pos-int? (:id mc)) (:id mc))]
                           (or native-stage?
                               non-field?
                               (nil? col-id)
                               (nil? mc-id)
                               (= col-id mc-id)
                               ;; Cross-table stale `:id` matches only when neither `:id` belongs to another column.
                               (and (zero? (get meta-id-counts col-id 0))
                                    (zero? (get col-id-counts mc-id 0))))))
        candidates     (keep-indexed (fn [idx mc]
                                       (when-not (contains? used-indexes idx)
                                         [idx mc]))
                                     meta-cols)
        find-candidate (fn [pred]
                         (or (when col-unit
                               (m/find-first (fn [[_idx mc]]
                                               (and (pred mc)
                                                    (= (effective-column-unit mc) col-unit)))
                                             candidates))
                             (m/find-first (fn [[_idx mc]] (pred mc)) candidates)))]
    (or
     ;; 1. Exact `:lib/desired-column-alias` match when both carry it.
     (when-let [desired (:lib/desired-column-alias col)]
       (find-candidate (fn [mc]
                         (and (:lib/desired-column-alias mc)
                              (= (:lib/desired-column-alias mc) desired)))))
     ;; 2. Unique Field `:id` match for legacy metadata without `:lib/desired-column-alias`.
     (when (and col-id
                (= (get col-id-counts col-id) 1)
                (= (get meta-id-counts col-id) 1))
       (find-candidate (fn [mc]
                         (and (nil? (:lib/desired-column-alias mc))
                              (= (:id mc) col-id)))))
     ;; 3. Deduplicated name / `:name` match when either side lacks `:lib/desired-column-alias`.
     (let [col-names (into #{} (keep not-empty) [(:lib/deduplicated-name col)
                                                 (:lib/desired-column-alias col)
                                                 (:name col)])]
       (when (seq col-names)
         (find-candidate (fn [mc]
                           (and (or (nil? (:lib/desired-column-alias col))
                                    (nil? (:lib/desired-column-alias mc)))
                                (compatible-id? mc)
                                (some col-names
                                      (keep not-empty [(:lib/deduplicated-name mc)
                                                       (:name mc)]))))))))))

(mu/defn apply-stage-metadata :- [:sequential ::lib.schema.metadata/column]
  "Apply attached `:lib/stage-metadata` (`stage-metadata`) onto computed stage columns `cols`.
  For Model stages (`:qp/model?`), applies user-configured column overrides and live Field visibility; for regular
  Card stages, backfills missing `:fingerprint`s."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   stage-metadata        :- ::lib.schema.metadata/stage
   cols                  :- [:sequential ::lib.schema.metadata/column]
   {:keys [native-stage? own-model-stage? card-id]
    :or   {native-stage? false, own-model-stage? true}}
   :- [:map {:closed true}
       [:native-stage?    {:optional true} :boolean]
       [:own-model-stage? {:optional true} :boolean]
       [:card-id          {:optional true} [:maybe ::lib.schema.id/card]]]]
  (let [meta-cols (not-empty (:columns stage-metadata))]
    (if-not (and (seq cols) meta-cols)
      cols
      (let [model?            (boolean (:qp/model? stage-metadata))
            col-id-counts     (frequencies (keep (fn [c]
                                                   (when (and (not (non-field-mbql-column? c)) (pos-int? (:id c)))
                                                     (:id c)))
                                                 cols))
            meta-id-counts    (frequencies (keep (fn [mc] (when (pos-int? (:id mc)) (:id mc))) meta-cols))
            field-ids         (when model?
                                (not-empty (into #{}
                                                 (comp (keep :id) (filter pos-int?))
                                                 (concat cols (when native-stage? meta-cols)))))
            live-fields-by-id (when field-ids
                                (u/index-by :id (lib.metadata/bulk-metadata
                                                 metadata-providerable :metadata/column field-ids)))]
        (loop [remaining    cols
               used-indexes #{}
               acc          (transient [])]
          (if-not (seq remaining)
            (persistent! acc)
            (let [col              (cond-> (first remaining)
                                     (and card-id (nil? (:lib/card-id (first remaining))))
                                     (assoc :lib/card-id card-id))
                  [matched-idx mc] (match-stage-metadata-column
                                    col meta-cols col-id-counts meta-id-counts used-indexes native-stage?)
                  col'             (cond
                                     (nil? mc)
                                     col

                                     model?
                                     (apply-model-column-override
                                      metadata-providerable col mc
                                      {:native-model?     native-stage?
                                       :own-model-stage?  own-model-stage?
                                       :live-fields-by-id live-fields-by-id})

                                     (and (nil? (:fingerprint col)) (some? (:fingerprint mc)))
                                     (assoc col :fingerprint (:fingerprint mc))

                                     :else
                                     col)]
              (recur (rest remaining)
                     (cond-> used-indexes (some? matched-idx) (conj matched-idx))
                     (conj! acc col')))))))))

(defn- legacy-source->lib-source
  [raw-source]
  (case (some-> raw-source keyword)
    (:aggregation :aggregations) :source/aggregations
    (:expression :expressions)   :source/expressions
    nil))

(mu/defn- ->card-metadata-column :- ::lib.schema.metadata/column
  "Convert possibly-legacy Card results metadata into a Lib `ColumnMetadata` map."
  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    source-metadata-col   :- :map
    card-id               :- [:maybe ::lib.schema.id/card]
    field-metadata        :- [:maybe ::lib.schema.metadata/column]]
   (->card-metadata-column metadata-providerable source-metadata-col card-id false true field-metadata))

  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    source-metadata-col   :- :map
    card-id               :- [:maybe ::lib.schema.id/card]
    model?                :- :boolean
    native-card?          :- :boolean
    field-metadata        :- [:maybe ::lib.schema.metadata/column]]
   (->card-metadata-column metadata-providerable source-metadata-col card-id model? native-card? field-metadata nil))

  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    source-metadata-col   :- :map
    card-id               :- [:maybe ::lib.schema.id/card]
    model?                :- :boolean
    native-card?          :- :boolean
    field-metadata        :- [:maybe ::lib.schema.metadata/column]
    inferred-agg-col      :- [:maybe ::lib.schema.metadata/column]]
   (let [raw-meta-col   (perf/update-keys source-metadata-col u/->kebab-case-en)
         inferred-src   (or (:lib/source raw-meta-col)
                            (legacy-source->lib-source (:source raw-meta-col)))
         non-field?     (boolean (and (not native-card?)
                                      (or (contains? #{:source/aggregations :source/expressions} inferred-src)
                                          (:expression-name raw-meta-col)
                                          (:lib/expression-name raw-meta-col)
                                          (:lib/original-expression-name raw-meta-col))))
         inherited-unit (some-> (or (:inherited-temporal-unit raw-meta-col)
                                    (:lib/temporal-unit raw-meta-col)
                                    (:unit raw-meta-col))
                                keyword)
         orig-binning   (or (:lib/original-binning raw-meta-col)
                            (:lib/binning raw-meta-col)
                            (legacy-binning-info->binning (:binning-info raw-meta-col)))
         prepared-field (when (and field-metadata (not non-field?))
                          (lib.field.util/prepare-table-field metadata-providerable field-metadata))
         clean-meta-col (-> raw-meta-col
                            (dissoc :unit :lib/temporal-unit :binning :binning-info :lib/binning)
                            (cond->
                             (and (:source-alias raw-meta-col)
                                  (nil? (:lib/join-alias raw-meta-col))
                                  (nil? (:lib/original-join-alias raw-meta-col)))
                              (assoc :lib/original-join-alias (:source-alias raw-meta-col))

                              (and inferred-src (nil? (:lib/source raw-meta-col)))
                              (assoc :lib/source inferred-src)

                              non-field?
                              (dissoc :id :table-id :fk-target-field-id)))
         base-col       (merge
                         {:base-type :type/*, :lib/type :metadata/column}
                         prepared-field
                         (m/filter-vals some? clean-meta-col)
                         (when inherited-unit
                           {:inherited-temporal-unit inherited-unit})
                         (when orig-binning
                           {:lib/original-binning orig-binning})
                         {:lib/type                :metadata/column
                          :lib/source-column-alias ((some-fn :lib/source-column-alias :name) raw-meta-col)})
         join-sep       lib.display-name/join-display-name-separator
         saved-display  (not-empty (:display-name raw-meta-col))
         arrow-idx      (when saved-display
                          (str/index-of saved-display join-sep))
         explicit-join  (or (:lib/original-join-display-name raw-meta-col)
                            (:lib/join-display-name raw-meta-col)
                            (lib.field.util/fk-join-display-name
                             metadata-providerable
                             ((some-fn :fk-field-id :lib/original-fk-field-id) raw-meta-col)
                             (:table-id base-col))
                            (:lib/join-alias raw-meta-col)
                            (:lib/original-join-alias raw-meta-col)
                            (:source-alias raw-meta-col))
         legacy-join?   (boolean (and arrow-idx
                                      (pos? arrow-idx)
                                      (or explicit-join
                                          (some-> ((some-fn :ident :model/inner-ident) raw-meta-col)
                                                  (str/includes? "join[")))))
         inferred-join  (or explicit-join
                            (when legacy-join?
                              (subs saved-display 0 arrow-idx)))
         field-base     (or (:lib/original-display-name prepared-field)
                            (lib.field.util/default-column-display-name base-col))
         peeled-saved   (when saved-display
                          (let [without-join (if (and legacy-join?
                                                      (< (+ arrow-idx (count join-sep)) (count saved-display)))
                                               (subs saved-display (+ arrow-idx (count join-sep)))
                                               saved-display)
                                peeled       (cond-> without-join
                                               inherited-unit (peel-trailing-colon-part field-base)
                                               orig-binning   (peel-trailing-colon-part field-base))
                                raw-leaf     (when (and (:parent-id base-col) field-metadata)
                                               (:display-name field-metadata))]
                            (if (and raw-leaf (= peeled raw-leaf))
                              (:lib/original-display-name prepared-field)
                              peeled)))
         inferred-base  (or (:lib/original-display-name raw-meta-col)
                            (when (and inferred-agg-col
                                       (or model?
                                           (nil? saved-display)
                                           (= saved-display (:lib/long-display-name inferred-agg-col))))
                              (:lib/original-display-name inferred-agg-col))
                            peeled-saved
                            (:lib/original-display-name prepared-field))
         inferred-long  (or (:lib/long-display-name raw-meta-col)
                            (when (and inferred-agg-col
                                       (or model?
                                           (nil? saved-display)
                                           (= saved-display (:lib/long-display-name inferred-agg-col))))
                              (:lib/long-display-name inferred-agg-col)))
         base-col       (cond-> (-> base-col
                                    (m/assoc-some :lib/original-display-name      inferred-base
                                                  :lib/long-display-name          inferred-long
                                                  :lib/original-join-display-name inferred-join))
                          (and (not model?) (not= (:semantic-type base-col) :type/FK))
                          (assoc :fk-target-field-id nil))
         normalized     (-> (lib.normalize/normalize ::lib.schema.metadata/column base-col)
                            lib.field.util/update-keys-for-col-from-previous-stage
                            (merge (when card-id
                                     {:lib/source :source/card, :lib/card-id card-id}))
                            (as-> $col (u/assoc-default $col :effective-type (:base-type $col))))]
     (if model?
       (apply-model-column-override metadata-providerable
                                    normalized
                                    (cond-> raw-meta-col
                                      (and inferred-src (nil? (:lib/source raw-meta-col)))
                                      (assoc :lib/source inferred-src))
                                    {:native-model?     native-card?
                                     :own-model-stage?  false
                                     :live-fields-by-id (when field-metadata
                                                          {(:id field-metadata) field-metadata})})
       (assoc normalized :display-name
              (lib.metadata.calculation/display-name-method metadata-providerable 0 normalized :long))))))

(mu/defn ->card-metadata-columns :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Massage possibly-legacy Card results metadata into Lib ColumnMetadata."
  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    cols                  :- [:maybe [:or
                                      [:sequential ::lib.schema.metadata/lib-or-legacy-column]
                                      [:map
                                       [:columns [:sequential ::lib.schema.metadata/lib-or-legacy-column]]]]]]
   (->card-metadata-columns metadata-providerable nil cols))

  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    card-or-id-or-nil     :- [:maybe [:or ::lib.schema.id/card ::lib.schema.metadata/card]]
    cols                  :- [:maybe [:or
                                      [:sequential ::lib.schema.metadata/lib-or-legacy-column]
                                      [:map
                                       [:columns [:sequential ::lib.schema.metadata/lib-or-legacy-column]]]]]]
   (when-let [cols (not-empty (cond
                                (map? cols)        (:columns cols)
                                (sequential? cols) cols))]
     (let [metadata-provider (lib.metadata/->metadata-provider metadata-providerable)
           card-id           (when card-or-id-or-nil (u/the-id card-or-id-or-nil))
           card              (cond
                               (map? card-or-id-or-nil) card-or-id-or-nil
                               card-id                  (lib.metadata/card metadata-provider card-id))
           model?            (= (:type card) :model)
           ;; Virtual-table cards from the BE may omit `:dataset-query` (#68012); treat missing `:dataset-query` as
           ;; trusting saved `:id`s just like native cards.
           native-card?      (or (empty? (:dataset-query card))
                                 (= (:type (:dataset-query card)) :native)
                                 (boolean (u/ignore-exceptions
                                            (lib.util/native-stage? (lib.query/query metadata-provider
                                                                                     (:dataset-query card))
                                                                    -1))))
           field-ids         (not-empty (into #{} (comp (keep :id) (filter pos-int?)) cols))
           fields            (when field-ids
                               (lib.metadata.protocols/metadatas metadata-provider
                                                                 {:lib/type :metadata/column, :id field-ids}))
           field-id->field   (m/index-by :id fields)
           needs-agg-infer?  (and card
                                  (not native-card?)
                                  (some (fn [c]
                                          (and (nil? (:lib/original-display-name c))
                                               (= (or (:lib/source c) (legacy-source->lib-source (:source c)))
                                                  :source/aggregations)))
                                        cols))
           inferred-aggs     (when needs-agg-infer?
                               (not-empty
                                (filter #(= (:lib/source %) :source/aggregations)
                                        (u/ignore-exceptions
                                          (infer-returned-columns metadata-provider card)))))
           agg-by-alias      (when inferred-aggs
                               (merge (m/index-by :name inferred-aggs)
                                      (m/index-by :lib/deduplicated-name (filter :lib/deduplicated-name inferred-aggs))
                                      (m/index-by :lib/desired-column-alias
                                                  (filter :lib/desired-column-alias inferred-aggs))))]
       (mapv (fn [col]
               (let [col-key ((some-fn :lib/desired-column-alias :lib/deduplicated-name :name) col)]
                 (->card-metadata-column metadata-provider
                                         col
                                         card-id
                                         model?
                                         native-card?
                                         (get field-id->field (:id col))
                                         (when agg-by-alias (get agg-by-alias col-key)))))
             cols)))))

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

(mu/defn normalize-stage-metadata-for-card :- ::lib.schema.metadata/stage
  "Normalize `cols` into a `::lib.schema.metadata/stage` map, marking `:qp/model?` when `model?` is true."
  ([cols   :- [:sequential :map]
    model? :- :boolean]
   (normalize-stage-metadata-for-card cols model? false))

  ([cols    :- [:sequential :map]
    model?  :- :boolean
    native? :- :boolean]
   (let [cleaned-cols (mapv (fn [col]
                              (let [m            (perf/update-keys col u/->kebab-case-en)
                                    inferred-src (or (:lib/source m)
                                                     (legacy-source->lib-source (:source m)))
                                    unit         (some-> (or (:inherited-temporal-unit m)
                                                             (:lib/temporal-unit m)
                                                             (:unit m))
                                                         keyword)
                                    orig-binning (or (:lib/original-binning m)
                                                     (:lib/binning m)
                                                     (legacy-binning-info->binning (:binning-info m)))
                                    source-alias (if native?
                                                   ((some-fn :lib/source-column-alias :lib/original-name :name) m)
                                                   ((some-fn :lib/desired-column-alias
                                                             :lib/deduplicated-name
                                                             :name
                                                             :lib/source-column-alias)
                                                    m))]
                                (-> (dissoc m :unit :binning :binning-info)
                                    (assoc :lib/type :metadata/column)
                                    (u/assoc-default :base-type :type/*)
                                    (cond->
                                     source-alias
                                      (assoc :lib/source-column-alias source-alias)

                                      (and inferred-src (nil? (:lib/source m)))
                                      (assoc :lib/source inferred-src)

                                      (and (:source-alias m)
                                           (nil? (:lib/join-alias m))
                                           (nil? (:lib/original-join-alias m)))
                                      (assoc :lib/original-join-alias (:source-alias m))

                                      (and unit (not (:lib/temporal-unit m)) (not (:inherited-temporal-unit m)))
                                      (assoc :inherited-temporal-unit unit)

                                      (and orig-binning (not (:lib/binning m)) (not (:lib/original-binning m)))
                                      (assoc :lib/original-binning orig-binning)))))
                            cols)]
     (cond-> (lib.normalize/normalize ::lib.schema.metadata/stage
                                      {:lib/type :metadata/results
                                       :columns  cleaned-cols})
       model? (assoc :qp/model? true)))))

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
        result-metadata (not-empty (or (:fields card) (:result-metadata card)))
        model?          (= (:type card) :model)
        underlying      (lib.query/query mp card-query)
        native?         (lib.util/native-stage? underlying -1)]
    (cond-> underlying
      result-metadata
      (lib.util/update-query-stage
       -1 assoc :lib/stage-metadata (normalize-stage-metadata-for-card result-metadata model? native?)))))

(mu/defn- card-cols* :- [:maybe [:sequential ::lib.schema.metadata/column]]
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card                  :- ::lib.schema.metadata/card]
  (when-let [cols (or (not-empty (:fields card))
                      (not-empty (updated-result-metadata metadata-providerable card))
                      (not-empty (infer-returned-columns metadata-providerable card)))]
    ;; Inferred columns come from Lib calculation rather than saved legacy metadata; transition stage keys directly.
    (if (and (empty? (:fields card))
             (empty? (:result-metadata card)))
      (let [card-id (:id card)]
        (mapv (fn [col]
                (-> (lib.normalize/normalize ::lib.schema.metadata/column col)
                    lib.field.util/update-keys-for-col-from-previous-stage
                    (merge (when card-id
                             {:lib/source :source/card, :lib/card-id card-id}))
                    (as-> $col (u/assoc-default $col :effective-type (:base-type $col)))))
              cols))
      (->card-metadata-columns metadata-providerable card cols))))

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

(mu/defn merge-model-metadata :- [:maybe [:sequential ::lib.schema.metadata/column]]
  "Merge metadata from source model columns `model-cols` into `result-cols`.

  Options:
  - `:native-model?`    — when true, also overrides `:id` from model metadata.
  - `:own-model-query?` — when true, aggregation columns are also merged and the Model's own `:display-name` is kept
    without re-appending inner temporal or binning suffixes."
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
     (let [name->model-col (m/index-by :name model-cols)
           alias->model-col (m/index-by :lib/desired-column-alias (filter :lib/desired-column-alias model-cols))]
       (mapv (fn [result-col]
               (if-not (or own-model-query?
                           (not= (:lib/source result-col) :source/aggregations))
                 result-col
                 (if-let [model-col (or (when-let [col-alias ((some-fn :lib/source-column-alias
                                                                       :lib/desired-column-alias)
                                                              result-col)]
                                          (get alias->model-col col-alias))
                                        (get name->model-col (:name result-col)))]
                   (let [preserved-keys (model-preserved-keys native-model?)
                         merged         (reduce (fn [acc k]
                                                  (if (contains? model-col k)
                                                    (assoc acc k (get model-col k))
                                                    acc))
                                                result-col
                                                preserved-keys)
                         merged         (cond-> merged
                                          (and (contains? model-col :semantic-type)
                                               (not= (:semantic-type merged) :type/FK))
                                          (assoc :fk-target-field-id nil)

                                          (:lib/original-display-name model-col)
                                          (assoc :lib/original-display-name (:lib/original-display-name model-col))

                                          (contains? model-col :lib/original-join-display-name)
                                          (u/assoc-dissoc :lib/original-join-display-name
                                                          (:lib/original-join-display-name model-col)))]
                     (if own-model-query?
                       merged
                       (let [temporal-unit (or (lib.temporal-bucket/raw-temporal-bucket result-col)
                                               (:inherited-temporal-unit result-col))
                             binning       (or (lib.binning/->binning-options (lib.binning/binning result-col))
                                               (:lib/original-binning result-col))
                             semantic-type (:semantic-type merged)
                             base-display  (or (:lib/original-display-name model-col)
                                               (:display-name model-col)
                                               (:display-name result-col))
                             join-prefix   (or (:lib/join-display-name result-col)
                                               (:lib/join-alias result-col)
                                               (when (contains? model-col :lib/original-join-display-name)
                                                 (:lib/original-join-display-name model-col))
                                               (:lib/original-join-display-name result-col))]
                         (assoc merged :display-name
                                (cond-> base-display
                                  (string? join-prefix)
                                  (->> (str join-prefix lib.display-name/join-display-name-separator))

                                  binning
                                  (lib.binning/ensure-ends-with-binning binning semantic-type)

                                  temporal-unit
                                  (lib.temporal-bucket/ensure-ends-with-temporal-unit temporal-unit))))))
                   result-col)))
             result-cols)))))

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
                            (card-cols* metadata-providerable model-card))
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
