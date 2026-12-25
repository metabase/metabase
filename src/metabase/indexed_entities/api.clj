(ns metabase.indexed-entities.api
  (:require
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.indexed-entities.db :as indexed-entities.db]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.indexed-entities.schema :as indexed-entities.schema]
   [metabase.indexed-entities.task.index-values :as task.index-values]
   ;; legacy usage, do not use this in new code
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.legacy-mbql.normalize :as mbql.normalize]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

(defn- ensure-type
  "Ensure that the ref exists and is of type required for indexing."
  [t ref query columns]
  (if-let [field (lib/find-column-for-legacy-ref
                  query
                  ;; the refs are legacy MBQL
                  #_{:clj-kondo/ignore [:deprecated-var]} (mbql.normalize/normalize-field-ref ref)
                  columns)]
    (let [type-slot (case t
                      :type/PK                   :semantic-type
                      (:type/Integer :type/Text) :effective-type)]
      (when-not (isa? (type-slot field) t)
        (throw (ex-info (tru "Field is not of {0} `{1}`" (u/->snake_case_en type-slot) t)
                        {:status-code   400
                         :expected-type t
                         :type          (:effective-type field)
                         :field         (:name field)
                         :response/keys #{:expected-type :field}}))))
    (throw (ex-info (tru "Could not identify field by ref {0}" ref)
                    {:status-code 400
                     :ref         ref
                     :fields      columns}))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Create ModelIndex."
  [_route-params
   _query-params
   {:keys [model_id pk_ref value_ref] :as _model-index} :- [:map {:closed true}
                                                            [:model_id  ms/PositiveInt]
                                                            [:pk_ref    ::indexed-entities.schema/model-index.pk-ref]
                                                            [:value_ref ::indexed-entities.schema/model-index.value-ref]]]
  (let [model (api/write-check :model/Card model_id)]
    (when-not (= (:type model) :model)
      (throw (ex-info (tru "Question {0} is not a model" model_id)
                      {:model_id    model_id
                       :status-code 400})))
    (when-not (seq (:result_metadata model))
      (throw (ex-info (tru "Model has no metadata. Cannot index")
                      {:model-id model_id})))
    (let [metadata-provider (lib-be/application-database-metadata-provider (:database_id model))
          query             (lib/query metadata-provider (lib.metadata/card metadata-provider model_id))
          columns           (lib/saved-question-metadata metadata-provider model_id)]
      (ensure-type :type/PK pk_ref query columns)
      (ensure-type :type/Integer pk_ref query columns)
      (ensure-type :type/Text value_ref query columns))
    ;; todo: do we care if there's already an index on that model?
    (let [model-index (first (model-index/create-model-indexes! [{:model-id   model_id
                                                                  :pk-ref     pk_ref
                                                                  :value-ref  value_ref
                                                                  :creator-id api/*current-user-id*}]))]
      (analytics/track-event! :snowplow/model
                              {:event    :index-model-entities-enabled
                               :model-id model_id})
      (task.index-values/add-indexing-job model-index)
      (model-index/add-values! model-index)
      (indexed-entities.db/model-index (:id model-index)))))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Retrieve list of ModelIndex."
  [_route-params
   {:keys [model_id]} :- [:map {:closed true}
                          [:model_id ms/PositiveInt]]]
  (let [model (api/read-check :model/Card model_id)]
    (when-not (= (:type model) :model)
      (throw (ex-info (tru "Question {0} is not a model" model_id)
                      {:model_id model_id
                       :status-code 400})))
    (indexed-entities.db/model-indexes-for-model model_id)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Retrieve ModelIndex."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [model-index (api/check-404 (indexed-entities.db/model-index id))
        model       (api/read-check :model/Card (:model_id model-index))]
    (when-not (= (:type model) :model)
      (throw (ex-info (tru "Question {0} is not a model" id)
                      {:model_id id
                       :status-code 400})))
    model-index))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :delete "/:id"
  "Delete ModelIndex."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/let-404 [model-index (indexed-entities.db/model-index id)]
    (api/write-check :model/Card (:model_id model-index))
    (model-index/delete-model-indexes! [id])
    1))
