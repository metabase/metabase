(ns metabase.query-processor.middleware.fetch-source-query
  (:refer-clojure :exclude [some empty?])
  (:require
   [metabase.driver :as driver]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.card :as lib.card]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.util.persisted-cache :as qp.persisted]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :refer [trs tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [some empty?]]
   [weavejester.dependency :as dep]))

;;; TODO -- consider whether [[normalize-card-query]] should be moved into [[metabase.lib.card]], seems like it would
;;; make sense but it would involve teasing out some QP-specific stuff to make it work.
(mu/defn- fix-mongodb-first-stage :- ::lib.schema/stages
  "MongoDB native queries consist of a collection and a pipelne (query).

  TODO -- it's not great that this code lives here. This should be part of the MongoDB driver. We should NOT be
  hardcoding driver-specific behavior in generic QP middleware."
  [stages :- ::lib.schema/stages]
  (letfn [(update-first-stage [first-stage]
            (cond-> first-stage
              (and (= driver/*driver* :mongo)
                   (= (:lib/type first-stage) :mbql.stage/native))
              (update :native (fn [x]
                                (if (map? x)
                                  x
                                  {:collection  (:collection first-stage)
                                   :projections (:projections first-stage)
                                   :query       x})))))]
    (update (vec stages) 0 update-first-stage)))

(def ^:private qp-owned-stage-keys
  [:persisted-info/native
   :qp/stage-is-from-source-card
   :qp/stage-had-source-card
   :source-query/model?
   :source-query/native-model?])

(mu/defn normalize-card-query :- ::lib.schema.metadata/card
  "Convert Card's query (`:dataset-query`) to MBQL 5 as needed; splice in stage metadata and some extra keys."
  [metadata-providerable   :- ::lib.schema.metadata/metadata-providerable
   {card-id :id, :as card} :- ::lib.schema.metadata/card]
  (let [persisted-info (:lib/persisted-info card)
        persisted?     (qp.persisted/can-substitute? card persisted-info)]
    (when persisted?
      (log/infof "Found substitute cached query for card %s from %s.%s"
                 card-id
                 (ddl.i/schema-name {:id (:database-id card)} (system/site-uuid))
                 (:table-name persisted-info)))
    (letfn [(clear-qp-owned-keys [query]
              (lib.walk/walk query
                             (fn [_query _path-type _path stage-or-join]
                               (apply dissoc stage-or-join qp-owned-stage-keys))))
            ;; The CTEs end up apart from the stages of the Card, so their stages have to tell where they are from too.
            ;; The stages of a join are never marked, since they stay in a stage that is.
            (mark-cte-stages [query]
              (lib.walk/walk query
                             (fn [_query path-type path stage]
                               (when (and (= path-type :lib.walk/stage)
                                          (= (first path) :ctes)
                                          (not-any? #{:joins} path))
                                 (assoc stage :qp/stage-is-from-source-card card-id)))))
            (update-stages [stages]
              (if (empty? stages)
                stages
                (let [stages        (fix-mongodb-first-stage stages)
                      stages        (for [stage stages]
                                      ;; This is for detecting circular refs below, and is later used as part of
                                      ;; permissions enforcement
                                      (assoc stage :qp/stage-is-from-source-card card-id))
                      ;; TODO (Cam 2026-02-25) Check if attaching the metadata is even necessary anymore
                      card-metadata (into []
                                          (remove :remapped-from)
                                          (lib.card/card-returned-columns metadata-providerable card))
                      last-stage    (cond-> (last stages)
                                      (seq card-metadata)
                                      (assoc :lib/stage-metadata {:lib/type :metadata/results, :columns card-metadata})
                                      ;; This will be applied, if still appropriate, by
                                      ;; the [[metabase.query-processor.middleware.persistence]] middleware
                                      ;;
                                      ;; TODO -- not 100% sure I did this right, there are almost no tests for this
                                      persisted? (assoc :persisted-info/native
                                                        (qp.persisted/persisted-info-native-query
                                                         (:database-id card)
                                                         persisted-info)))]
                  (conj (vec (butlast stages)) last-stage))))
            (update-query [query]
              (cond-> (-> (lib/query metadata-providerable query)
                          ;; Now that cards' queries can come out of the AppDB already in MBQL 5, complete with
                          ;; `:lib/uuid`s, a card getting joined twice creates duplicate UUID errors! This safely
                          ;; re-rolls all the `:lib/uuid`s on the card's query so they won't collide.
                          lib.util/fresh-uuids-preserving-refs
                          clear-qp-owned-keys
                          mark-cte-stages)
                ;; Stage-tagging is pipeline-only; set-operation outer queries have no `:stages`, and updating
                ;; unconditionally would set `:stages nil` while `:set-operation` is also present, breaking the
                ;; schema.
                (seq (:stages query))
                (update :stages update-stages)))]
      (update card :dataset-query update-query))))

(mu/defn- card :- ::lib.schema.metadata/card
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   card-id               :- ::lib.schema.id/card]
  (let [card (or (lib.metadata/card metadata-providerable card-id)
                 (throw (ex-info (tru "Card {0} does not exist." (pr-str card-id))
                                 {:type qp.error-type/invalid-query, :card-id card-id})))]
    ;; make sure the Card has a valid query
    (when-not (:dataset-query card)
      (throw (ex-info (tru "Missing source query in Card {0}" card-id)
                      {:type qp.error-type/invalid-query, :card-id card-id})))
    ;; make sure this Card is from the same Database as the one we're running queries against.
    (let [source-database-id (u/the-id (lib.metadata/database metadata-providerable))]
      (when-not (= (:database-id card) source-database-id)
        (throw (ex-info (tru "Card {0} is from a different Database." (pr-str card-id))
                        {:type               qp.error-type/invalid-query
                         :source-database-id source-database-id
                         :card-database-id   (:database-id card)}))))
    (normalize-card-query metadata-providerable card)))

(mu/defn- resolve-source-cards-in-stage :- [:maybe ::lib.walk/spliced-query]
  "The query to replace `stage` with if it has a `:source-card`: that of the Card, with `stage` as an additional stage."
  [query     :- ::lib.schema/query
   stage     :- ::lib.schema/stage
   dep-graph :- (lib.schema.common/instance-of-class clojure.lang.Volatile)]
  (when (and (= (:lib/type stage) :mbql.stage/mbql)
             (:source-card stage))
    ;; make sure nested queries are enabled before resolving them.
    (when-not (lib-be/enable-nested-queries)
      (throw (ex-info (trs "Nested queries are disabled")
                      {:type qp.error-type/disabled-feature, :card-id (:source-card stage)})))
    ;; If the first stage came from a different source card (i.e., we are doing recursive resolution) record the
    ;; dependency of the previously-resolved source card on the one we're about to resolve. We can check for circular
    ;; dependencies this way.
    (when (:qp/stage-is-from-source-card stage)
      (u/prog1 (vswap! dep-graph
                       dep/depend
                       (tru "Card {0}" (:qp/stage-is-from-source-card stage))
                       (tru "Card {0}" (:source-card stage)))
        ;; This will throw if there's a cycle
        (dep/topo-sort <>)))
    (let [card          (card query (:source-card stage))
          card-query    (:dataset-query card)
          model?        (= (:type card) :model)
          native-model? (when model?
                          (-> (lib.card/card->underlying-query query card)
                              (lib/native-stage? -1)))
          ;; TODO this information WAS used
          ;; by [[metabase.query-processor.middleware.annotate/col-info-for-field-clause*]] which doesn't exist anymore
          ;; -- do we still need it? -- Cam
          stage'        (-> stage
                            ;; these keys are used by the [[metabase.query-processor.middleware.annotate]] middleware to
                            ;; decide whether to "flow" the Card's metadata or not (whether to use it preferentially over
                            ;; the metadata associated with Fields themselves)
                            (assoc :qp/stage-had-source-card (:id card)
                                   :source-query/model? model?)
                            (cond-> model? (assoc :source-query/native-model? native-model?))
                            (dissoc :source-card))]
      {:stages (conj (vec (:stages card-query)) stage')
       :ctes   (:ctes card-query)})))

(def ^:private max-recursion-depth 50)

(defn- resolve-source-cards* [original-query recursion-depth dep-graph]
  ;; this is mostly to catch programmer bugs and avoid infinite loops, thus not i18n'ed. Dep graph should circular
  ;; dependencies if they occur
  (assert (<= recursion-depth max-recursion-depth)
          (format "Source Cards not fully resolved after %d iterations." max-recursion-depth))
  (let [updated-query                              (lib.walk/splice-queries
                                                    original-query
                                                    (fn [query _path stage]
                                                      (resolve-source-cards-in-stage query stage dep-graph)))
        card-id                                    (some :qp/stage-had-source-card
                                                         (reverse (:stages updated-query)))
        ;; `:qp/source-card-id` is used by [[metabase.query-processor.middleware.results-metadata/record-metadata!]] to
        ;; decide whether to record metadata as well as by the [[add-dataset-info]] post-processing middleware, and
        ;; by [[metabase.query-processor.middleware.permissions/check-query-permissions*]]
        updated-query                              (cond-> updated-query
                                                     card-id  (-> (update :qp/source-card-id #(or % card-id))
                                                                  (update-in [:info :card-id] #(or % card-id))))]
    (if (= updated-query original-query)
      original-query
      ;; if any resolution happened, recursively resolve things in the updated query in case we need to do MORE.
      (recur updated-query (inc recursion-depth) dep-graph))))

(mu/defn resolve-source-cards :- ::lib.schema/query
  "If a stage has a `:source-card`, fetch the Card and prepend its underlying stages to the pipeline. The CTEs of the
  Card's query are added to those of `query`."
  [query :- ::lib.schema/query]
  (let [query (dissoc query :source-card-id :qp/source-card-id)] ; `:source-card-id` was the old key
    (resolve-source-cards* query 0 (volatile! (dep/graph)))))

(defn add-dataset-info
  "Post-processing middleware that adds `:model` and `:dataset` (for historic reasons) `true` or `false` to queries with
  a source card.

  TODO -- we should remove remove the `:dataset` key and make sure nothing breaks, and make sure everything is looking
  at `:model` instead."
  [{:qp/keys [source-card-id], :as preprocessed-query} rff]
  (if-not source-card-id
    rff
    (let [model? (= (:type (lib.metadata/card preprocessed-query source-card-id)) :model)]
      (fn rff' [metadata]
        (rff (cond-> metadata model? (assoc :dataset model?, :model model?)))))))
