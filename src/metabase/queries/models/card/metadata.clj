(ns metabase.queries.models.card.metadata
  "Code related to Card metadata (re)calculation and saving updated metadata asynchronously."
  (:require
   [medley.core :as m]
   [metabase.analyze.core :as analyze]
   [metabase.api.common :as api]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.request.core :as request]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::future
  [:fn {:error/message "A future"} future?])

(mu/defn- legacy-result-metadata-future :- ::future
  [query :- ::lib-be.schema/maybe-legacy-or-empty-query]
  (future
    (try
      ;; card result_metadata is persisted in legacy shape; Lib-shape migration pending
      #_{:clj-kondo/ignore [:deprecated-var]}
      (qp.metadata/legacy-result-metadata query api/*current-user-id*)
      (catch Throwable e
        ;; a native query with a required parameter and no default can't run without a value; that's expected here
        (if (qp.error-type/missing-required-parameter? e)
          (log/debugf "Not calculating result metadata for Card: %s" (ex-message e))
          (log/errorf "Error calculating result metadata for Card: %s" (ex-message e)))
        ;; sentinel: callers distinguish this from "the query produced no columns"
        ::recompute-failed))))

(def ^:private metadata-sync-wait-ms
  "Duration in milliseconds to wait for the metadata before saving the card without the metadata. That metadata will be
saved later when it is ready."
  1500)

(mr/def ::maybe-async-result-metadata
  [:or
   [:map
    [:metadata [:maybe [:sequential :map]]]]
   [:map
    [:metadata-future ::future]]])

(def ^:private ModelResultMetadataOptions
  "Options accepted by [[maybe-async-model-result-metadata]]."
  [:map {:closed true}
   [:original-query    {:optional true} [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]]
   [:query             {:optional true} [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]]
   [:metadata          {:optional true} analyze/ResultsMetadata]
   [:original-metadata {:optional true} analyze/ResultsMetadata]
   [:model?            {:optional true} [:maybe :boolean]]
   [:entity-id         {:optional true} [:maybe ms/NanoIdString]]
   [:valid-metadata?   {:optional true} [:maybe :boolean]]])

(def ^:private model-overridable-legacy-keys
  [:id :description :display_name :semantic_type
   :fk_target_field_id :settings :visibility_type
   :lib/original-display-name :lib/original-join-display-name])

(mu/defn- blend-model-result-metadata :- [:maybe [:sequential :map]]
  [query          :- [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]
   fresh-metadata :- [:maybe [:sequential :map]]
   saved-metadata :- [:maybe analyze/ResultsMetadata]]
  (if-not (and (seq fresh-metadata) (seq saved-metadata))
    fresh-metadata
    (let [mbql5-query (some-> query not-empty lib-be/normalize-query)
          mp          (or (:lib/metadata mbql5-query)
                          (when-let [db-id (or (:database mbql5-query) (:database query))]
                            (when (pos-int? db-id)
                              (lib-be/application-database-metadata-provider db-id))))]
      (if-not mp
        fresh-metadata
        (let [native?      (boolean (or (= (:type query) :native)
                                        (and (map? mbql5-query)
                                             (= (:lib/type mbql5-query) :mbql/query)
                                             (lib/native-stage? mbql5-query -1))))
              fresh-cols   (:columns (lib/normalize-stage-metadata-for-card fresh-metadata false native?))
              stage-meta   (lib/normalize-stage-metadata-for-card saved-metadata true native?)
              blended-cols (lib/apply-stage-metadata mp stage-meta fresh-cols
                                                     {:native-stage?    native?
                                                      :own-model-stage? true})]
          (mapv (fn [raw-col blended-col]
                  (merge (apply dissoc raw-col model-overridable-legacy-keys)
                         (lib/lib-metadata-column->legacy-metadata-column blended-col)))
                fresh-metadata
                blended-cols))))))

(mu/defn- maybe-async-model-result-metadata :- ::maybe-async-result-metadata
  [{:keys [query metadata original-metadata valid-metadata?]} :- ModelResultMetadataOptions]
  (log/debug "Querying for metadata and blending model metadata")
  (let [futur     (legacy-result-metadata-future query)
        metadata' (if valid-metadata?
                    (lib/normalize ::qp.schema/result-metadata.columns metadata)
                    original-metadata)
        result    (deref futur metadata-sync-wait-ms ::timed-out)
        combiner  (fn [result]
                    (blend-model-result-metadata query result metadata'))]
    (cond
      (= result ::timed-out)
      {:metadata-future (future
                          (try
                            (let [awaited @futur]
                              (if (= awaited ::recompute-failed)
                                metadata'
                                (combiner awaited)))
                            (catch Throwable e
                              (future-cancel futur)
                              (log/errorf "Error blending model metadata: %s" (ex-message e))
                              metadata')))}

      (= result ::recompute-failed)
      {:metadata metadata'}

      :else
      {:metadata (combiner result)})))

(mu/defn- maybe-async-recomputed-metadata :- ::maybe-async-result-metadata
  [query             :- ::lib-be.schema/maybe-legacy-or-empty-query
   original-metadata :- [:maybe analyze/ResultsMetadata]]
  (log/debug "Querying for metadata")
  (let [futur  (legacy-result-metadata-future query)
        result (deref futur metadata-sync-wait-ms ::timed-out)]
    (cond
      (= result ::timed-out)      {:metadata-future futur}
      (= result ::recompute-failed) {:metadata original-metadata}
      :else                       {:metadata result})))

(mu/defn maybe-async-result-metadata :- ::maybe-async-result-metadata
  "Return result metadata for the passed in `query`. If metadata needs to be recalculated, waits up to
  [[metadata-sync-wait-ms]] for it to be recalculated; if not recalculated by then, returns a map with
  `:metadata-future`. Otherwise returns a map with `:metadata`.

  Takes the `original-query` so it can determine if existing `metadata` might still be valid. Takes `dataset?` since
  existing metadata might need to be \"blended\" into the fresh metadata to preserve metadata edits from the dataset.

  Note this condition is possible for new cards and edits to cards. New cards can be created from existing cards by
  copying, and they could be datasets, have edited metadata that needs to be blended into a fresh run.

  This is also complicated because everything is optional, so we cannot assume the client will provide metadata and
  might need to save a metadata edit, or might need to use db-saved metadata on a modified dataset."
  [{:keys [original-query query metadata original-metadata model?], :as options}
   :- [:map {:closed true}
       [:original-query    {:optional true} [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]]
       [:query             {:optional true} [:maybe ::lib-be.schema/maybe-legacy-or-empty-query]]
       [:metadata          {:optional true} analyze/ResultsMetadata]
       [:original-metadata {:optional true} analyze/ResultsMetadata]
       [:model?            {:optional true} [:maybe :boolean]]
       [:entity-id         {:optional true} [:maybe ms/NanoIdString]]]]
  (let [valid-metadata? (and metadata
                             (mr/validate analyze/ResultsMetadata metadata))]
    (cond
      (or
       ;; query didn't change, preserve existing metadata
       (and (= (lib-be/normalize-query original-query)
               (lib-be/normalize-query query))
            valid-metadata?)
       ;; only sent valid metadata in the edit. Metadata might be the same, might be different. We save in either case
       (and (nil? query)
            valid-metadata?)
       ;; copying card and reusing existing metadata
       (and (nil? original-query)
            query
            valid-metadata?))
      (do
        (log/debug "Reusing provided metadata")
        {:metadata metadata})

      ;; frontend always sends query. But sometimes programmatic don't (cypress, API usage). Returning an empty channel
      ;; means the metadata won't be updated at all.
      (nil? query)
      (do
        (log/debug "No query provided so not querying for metadata")
        {:metadata nil})

      ;; datasets need to incorporate the metadata either passed in or already in the db. Query has changed so we
      ;; re-run and blend the saved into the new metadata
      (and model? (or valid-metadata? (seq original-metadata)))
      (maybe-async-model-result-metadata (assoc options :valid-metadata? valid-metadata?))

      :else
      (maybe-async-recomputed-metadata query original-metadata))))

(defn- native-only-card-query?
  [query]
  (boolean
   (and (map? query)
        (or (= (keyword (:type query)) :native)
            (and (= (keyword (:lib/type query)) :mbql/query)
                 (lib/native-only-query? query))))))

(defn infer-metadata
  "Infer the default result_metadata to store for MBQL cards, as no user, ignoring any already present."
  [query]
  (when-not (native-only-card-query? query)
    (not-empty (request/with-current-user nil
                 (u/ignore-exceptions
                   (qp.preprocess/query->expected-cols query))))))

(defn infer-metadata-with-model-overrides
  "Does a fresh [[infer-metadata]] for the provided query.

  - If the `card` is not a model, that fresh metadata is returned directly.
  - If the `card` **is** a model, then the fresh metadata is returned, but any existing `:result_metadata` is included
  so model metadata overrides (eg. new display_name or field types) are preserved in the result."
  [query card]
  (let [model?         (= (:type card) :model)
        model-metadata (when model? (:result_metadata card))
        ;; If this is a model, include that model metadata so QP will infer correctly overridden metadata.
        query          (cond-> query
                         model-metadata (update :info merge {:metadata/model-metadata   model-metadata
                                                             :metadata/own-model-query? true}))]
    (infer-metadata query)))

(defn untyped-metadata?
  "Whether `metadata` has columns and none of them has a known base type."
  [metadata]
  (boolean (and (seq metadata)
                (every? #(contains? #{nil :type/*} (:base_type %)) metadata))))

;; TODO: Refactor this to use idents rather than names, so it's more robust.
(defn refresh-metadata
  "Update cached result metadata to reflect changes to the underlying tables.
  For now, this only handles the additional and removal of columns, and does not get into things like type changes."
  [{:keys [result_metadata dataset_query]} {:keys [update-fn] :or {update-fn identity}}]
  (let [new-metadata (infer-metadata dataset_query)
        old-names    (into #{} (map :name) result_metadata)
        new-names    (into #{} (map :name) new-metadata)]
    (vec (concat (filter (comp new-names :name) result_metadata)
                 (->> (remove (comp old-names :name) new-metadata)
                      (map update-fn))))))

(mu/defn populate-result-metadata :- [:map
                                      [:result_metadata {:optional true} [:maybe [:sequential ::lib.schema.metadata/lib-or-legacy-column]]]]
  "When inserting/updating a Card, populate the result metadata column if not already populated by inferring the
  metadata from the query."
  ([card :- ::queries.schema/card]
   (populate-result-metadata card nil))

  ([{query :dataset_query metadata :result_metadata :as card} :- ::queries.schema/card
    changes :- [:maybe ::queries.schema/card]]
   (-> (cond
         ;; not updating the query => no-op
         (and (not-empty changes)
              (not (contains? changes :dataset_query)))
         (do
           (log/debug "Not inferring result metadata for Card: query was not updated")
           card)

         ;; passing in metadata => use that metadata, but replace any placeholder idents in it.
         (or (and (not-empty changes) (contains? changes :result_metadata))
             (and (empty? changes) metadata))
         (do
           (log/debug "Not inferring result metadata for Card: metadata was passed in to insert!/update!")
           card)

         ;; query has changed (or new Card) and this is a native query => set metadata to nil
         ;;
         ;; we can't infer the metadata for a native query without running it, so it's better to have no metadata than
         ;; possibly incorrect metadata.
         (native-only-card-query? query)
         (do
           (log/debug "Can't infer result metadata for Card: query is a native query. Setting result metadata to nil")
           (assoc card :result_metadata nil))

         ;; otherwise, attempt to infer the metadata. If the query can't be run for one reason or another, set metadata to
         ;; nil.
         :else
         (do
           (log/debug "Attempting to infer result metadata for Card")
           (assoc card :result_metadata (infer-metadata-with-model-overrides query card))))
       ;; now normalize the result metadata as needed so it passes the output schema check
       (m/update-existing :result_metadata #(some->> % (lib/normalize [:sequential ::lib.schema.metadata/lib-or-legacy-column]))))))
