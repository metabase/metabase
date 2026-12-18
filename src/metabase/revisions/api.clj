(ns metabase.revisions.api
  (:require
   [clojure.set :as set]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.config.core :as config]
   [metabase.models.interface :as mi]
   [metabase.parameters.params :as params]
   [metabase.queries.core :as queries]
   [metabase.query-permissions.core :as query-perms]
   [metabase.revisions.db :as revisions.db]
   [metabase.revisions.models.revision :as revision]
   [metabase.util.malli.schema :as ms]
   [metabase.util.regex :as u.regex]
   [toucan2.core :as t2]
   [toucan2.model :as t2.model]))

(def ^:private entity->model
  (cond-> {"card"      :model/Card
           "dashboard" :model/Dashboard
           "document"  :model/Document
           "measure"   :model/Measure
           "segment"   :model/Segment
           "transform" :model/Transform}
    config/ee-available? (assoc "transform-test" :model/TransformTest
                                "card-test"      :model/CardTest
                                "action-test"    :model/ActionTest
                                "segment-test"   :model/SegmentTest
                                "measure-test"   :model/MeasureTest)))

(def ^:private Entity
  "Schema for a valid revisionable entity name."
  (into
   [:enum {:api/regex (u.regex/re-or (keys entity->model))}]
   (keys entity->model)))

(defn- entity-model
  "The model named by `entity-name`, with its namespace loaded."
  [entity-name]
  (let [model (entity->model entity-name)]
    (assert (keyword? model))
    ;; Load the model namespace first: it defines the model's revision methods.
    (t2.model/resolve-model model)
    model))

(defn- model-and-instance [entity-name id]
  (let [model (entity-model entity-name)]
    [model (revisions.db/entity model id)]))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Get revisions of an object."
  [_route-params
   {:keys [entity id]} :- [:map {:closed true}
                           [:id     ms/PositiveInt]
                           [:entity Entity]]]
  (let [[model instance] (model-and-instance entity id)]
    (when (api/read-check instance)
      (revision/revisions+details model id))))

(defn- dashcard-card-ids
  [dashcard]
  (cons (:card_id dashcard) (:series dashcard)))

(defn- revision-card-references
  [revision]
  (let [{:keys [cards parameters]} (:object revision)]
    (into (set (queries/values-source-card-ids parameters))
          (comp (mapcat dashcard-card-ids) (filter pos-int?))
          cards)))

(defn- stored-card-references
  [model id]
  (let [parameter-cards (set (revisions.db/parameter-card-ids (if (= model :model/Dashboard)
                                                                "dashboard"
                                                                "card")
                                                              id))]
    (if (= model :model/Dashboard)
      (into parameter-cards
            (concat (revisions.db/dashboard-card-ids id)
                    (revisions.db/dashboard-series-card-ids id)))
      parameter-cards)))

(defn- revision-parameter-field-ids
  [model revision]
  (let [{:keys [cards parameters dataset_query]} (:object revision)
        resolve-target (fn [target query]
                         (when target
                           (params/param-target->field-id target {:dataset_query query})))]
    (case model
      :model/Card
      (into [] (keep #(resolve-target (:target %) dataset_query)) parameters)

      :model/Dashboard
      (let [mappings       (for [dashcard cards
                                 mapping  (:parameter_mappings dashcard)]
                             mapping)
            card-ids       (into #{} (keep :card_id) mappings)
            card-id->query (when (seq card-ids)
                             (revisions.db/card-queries card-ids))]
        (into [] (keep (fn [{:keys [target card_id]}]
                         (resolve-target target (card-id->query card_id))))
              mappings))

      nil)))

(defn- check-new-revision-card-references
  [model id revision]
  (let [card-ids (vec (set/difference (revision-card-references revision)
                                      (stored-card-references model id)))
        id->card (into {} (map (juxt :id identity)) (t2/hydrate (revisions.db/cards-by-ids card-ids) :can_read))]
    (doseq [card-id card-ids]
      (api/read-check (get id->card card-id))))
  (query-perms/check-parameter-field-permissions (revision-parameter-field-ids model revision)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/revert"
  "Revert an object to a prior revision."
  [_route-params
   _query-params
   {:keys [entity id], revision-id :revision_id} :- [:map {:closed true}
                                                     [:id          ms/PositiveInt]
                                                     [:entity      Entity]
                                                     [:revision_id ms/PositiveInt]]]
  (let [model    (entity-model entity)
        instance (revisions.db/entity model id)
        _        (api/write-check instance)
        revision (api/check-404 (revisions.db/revision (name model) id revision-id))]
    ;; if reverting a Card, make sure we have *data* permissions to run the query we're reverting to
    (when (= model :model/Card)
      ;; TODO -- we should be using something like `api/read-check` for this, but unfortunately the impl for Cards
      ;; doesn't actually check important stuff like this.
      ;; restoring saved content, so a reverted query may keep referencing columns marked "Do not include"
      (query-perms/check-run-permissions-for-queries [(dissoc (get-in revision [:object :dataset_query]) :query-permissions/perms)]
                                                     {:allow-sensitive-fields? true}))
    (when (contains? #{:model/TransformTest :model/CardTest :model/ActionTest :model/SegmentTest :model/MeasureTest} model)
      (api/check-403 (mi/can-write? (t2/hydrate (merge instance (:object revision)) :can_write))))
    (when (contains? #{:model/Transform :model/Segment :model/Measure :model/Dashboard :model/Card
                       :model/TransformTest :model/CardTest :model/ActionTest :model/SegmentTest :model/MeasureTest} model)
      (api/update-check instance (:object revision)))
    (when (contains? #{:model/Dashboard :model/Card} model)
      (when (api/column-will-change? (:dashboard_id instance) (get (:object revision) :dashboard_id ::api/not-provided))
        (let [dashboard-ids (vec (keep identity [(:dashboard_id instance)
                                                 (:dashboard_id (:object revision))]))
              id->dashboard (into {}
                                  (map (juxt :id identity))
                                  (t2/hydrate (revisions.db/dashboards-by-ids dashboard-ids) :can_write))]
          (doseq [dashboard-id dashboard-ids]
            (api/write-check (get id->dashboard dashboard-id)))))
      (check-new-revision-card-references model id revision))
    ;; ok, we're g2g
    (revision/revert!
     {:entity      model
      :id          id
      :user-id     api/*current-user-id*
      :revision-id revision-id})))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:entity/:id"
  "Fetch `Revisions` for an object with ID."
  [{:keys [id entity]} :- [:map {:closed true}
                           [:entity Entity]
                           [:id     ms/PositiveInt]]]
  (let [model (entity-model entity)]
    (api/read-check model id)
    (revision/revisions+details model id)))

(def ^:private RevisionVsCurrent
  "A Revision with the snapshot it recorded, the snapshot of its object now, and the diff between them."
  [:map {:closed true}
   [:revision [:map {:closed true}
               [:id        ms/PositiveInt]
               [:timestamp ms/TemporalInstant]
               [:user      [:map {:closed true}
                            [:id          ms/PositiveInt]
                            [:first_name  [:maybe :string]]
                            [:last_name   [:maybe :string]]
                            [:common_name [:maybe :string]]]]
               [:object    :map]]]
   [:current  :map]
   [:diff     [:maybe :map]]])

(defn- comparable
  "The `snapshot` of `model` decoded with the schema of its spec, as a revert decodes it, so that a stored snapshot,
  read back from JSON, equals a fresh one that records the same; for an older snapshot that no longer decodes, only the
  keys of the schema, as the history's diffs show it. Either way the keys that the schema does not list are left out."
  [model snapshot]
  (or (revision/normalized-or-nil model snapshot)
      (revision/stripped model snapshot)))

(api.macros/defendpoint :get "/:entity/:id/:revision-id" :- RevisionVsCurrent
  "Fetch the Revision `revision-id` of an object, with the snapshot it recorded under `:object`, the snapshot of the
  object now under `:current`, and the `:diff` from the first to the second, in the shape of the diffs that the history
  of the object lists. 404 when the object has no Revision `revision-id`: it was pruned, or it is a Revision of another
  object. 403 when the caller may not read the object, or may not read that snapshot, as the history leaves it out."
  [{:keys [entity id revision-id]} :- [:map {:closed true}
                                       [:entity      Entity]
                                       [:id          ms/PositiveInt]
                                       [:revision-id ms/PositiveInt]]]
  (let [[model instance]                (model-and-instance entity id)
        _                               (api/read-check instance)
        revision                        (api/check-404 (revisions.db/revision (name model) id revision-id))
        _                               (api/check-403 (first (revision/revisions-readable? model [(:object revision)])))
        object                          (comparable model (:object revision))
        current                         (comparable model (revision/snapshot model instance))]
    {:revision (-> (t2/hydrate revision :user)
                   (select-keys [:id :timestamp :user])
                   (assoc :object object)
                   (update :user select-keys [:id :first_name :last_name :common_name]))
     :current  current
     :diff     (revision/diff model object current)}))
