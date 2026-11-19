(ns metabase-enterprise.sandbox.api.gtap
  "`/api/mt/gtap` endpoints, for CRUD operations and the like on GTAPs (Group Table Access Policies)."
  (:require
   [malli.util :as mut]
   [metabase-enterprise.sandbox.db :as sandbox.db]
   [metabase-enterprise.sandbox.models.sandbox :as sandbox]
   [metabase-enterprise.sandbox.schema :as sandbox.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.open-api :as open-api]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :as premium-features]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Fetch a list of all GTAPs currently in use, or a single GTAP if both `group_id` and `table_id` are provided."
  [_route-params
   {:keys [group_id table_id]} :- [:map {:closed true}
                                   [:group_id {:optional true} [:maybe ms/PositiveInt]]
                                   [:table_id {:optional true} [:maybe ms/PositiveInt]]]]
  (if (and group_id table_id)
    (sandbox/for-api (sandbox.db/sandbox-for-group-and-table group_id table_id))
    (map sandbox/for-api (sandbox.db/sandboxes))))

(api.macros/defendpoint :get "/failed" :- [:map
                                           [:total ms/IntGreaterThanOrEqualToZero]
                                           [:data  [:sequential ::sandbox.schema/failed-sandbox]]]
  "List the sandboxes that failed conversion, in ID order. `limit` caps `data`; `total` counts them all."
  []
  {:total (sandbox.db/failed-conversion-sandbox-count)
   :data  (sandbox.db/failed-conversion-sandboxes (request/limit))})

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Fetch GTAP by `id`"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (sandbox/for-api (api/check-404 (sandbox.db/sandbox id))))

(api.macros/defendpoint :get "/:id/failure" :- ::sandbox.schema/conversion-failure
  "Why the sandbox with `id` failed conversion, found by closing its source question as it is now."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-404 (sandbox/conversion-failure (api/check-404 (sandbox.db/sandbox id)))))

;; TODO - not sure what other endpoints we might need, e.g. for fetching the list above but for a given group or Table

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Create a new GTAP."
  [_route-params
   _query-params
   body :- [:merge
            (mut/dissoc ::sandbox.schema/sandbox.write :id)
            [:map
             [:table_id ms/PositiveInt]
             [:group_id ms/PositiveInt]]]]
  (sandbox/for-api (sandbox/save-prepared-sandbox-write! (sandbox/prepare-sandbox-write body))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update a sandbox. Fields left out of the body are unchanged; `table_id` and `group_id` cannot change."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- (-> ::sandbox.schema/sandbox.write (mut/dissoc :id) (mut/dissoc :table_id) (mut/dissoc :group_id))]
  (sandbox/for-api (sandbox/save-prepared-sandbox-write! (sandbox/prepare-sandbox-write (assoc body :id id)))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/validate"
  "Validate a sandbox which may not have yet been saved. This runs the same validation that is performed when the
  sandbox is saved, but doesn't actually save the sandbox."
  [_route-params
   _query-params
   {:keys [table_id], :as body} :- [:merge
                                    (mut/select-keys ::sandbox.schema/sandbox.write
                                                     [:card_id :dataset_query :source_question_id])
                                    [:map [:table_id ms/PositiveInt]]]]
  (when (or (:source_question_id body) (:dataset_query body))
    (let [db (sandbox.db/database-of-table table_id)]
      (when (not (driver.u/supports? (:engine db) :saved-question-sandboxing db))
        (throw (ex-info (tru "Sandboxing with a saved question is not enabled for this database.")
                        {:status-code 400
                         :message     (tru "Sandboxing with a saved question is not enabled for this database.")})))))
  (sandbox/check-sandbox-write table_id body))

(api.macros/defendpoint :post "/close" :- ::sandbox.schema/close-result
  "Close a sandbox write's query as saving would, without saving. Returns a refusal as data."
  [_route-params
   _query-params
   {:keys [table_id], :as body} :- [:and
                                    [:merge
                                     (mut/select-keys ::sandbox.schema/sandbox.write
                                                      [:card_id :dataset_query :source_question_id])
                                     [:map [:table_id ms/PositiveInt]]]
                                    [:fn {:error/message "dataset_query or source_question_id"}
                                     #(or (some? (:dataset_query %)) (some? (:source_question_id %)))]]]
  (sandbox/close-sandbox-write table_id (dissoc body :table_id)))

(api.macros/defendpoint :delete "/:id" :- ::api/generic-204-no-content
  "Delete a GTAP entry."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-404 (sandbox.db/sandbox id))
  (sandbox/delete-sandboxes! [id])
  api/generic-204-no-content)

(defn- +check-sandboxes-enabled
  "Wrap the Ring handler to make sure sandboxes are enabled before allowing access to the API endpoints."
  [handler]
  (open-api/handler-with-open-api-spec
   (fn [request respond raise]
     (if-not (premium-features/enable-sandboxes?)
       (raise (ex-info (str (tru "Error: sandboxing is not enabled for this instance.")
                            " "
                            (tru "Please check you have set a valid Enterprise token and try again."))
                       {:status-code 403}))
       (handler request respond raise)))
   (fn [prefix]
     (open-api/open-api-spec handler prefix))))

;; All endpoints in this namespace require superuser perms to view
;;
;; TODO - does it make sense to have this middleware
;; here? Or should we just wrap `routes` in the `metabase-enterprise.sandbox.api.routes/routes` table like we do for everything else?
;;
;; TODO - defining the `check-superuser` check *here* means the API documentation function won't pick up on the "this
;; requires a superuser" stuff since it parses the `defendpoint` body to look for a call to `check-superuser`. I
;; suppose this doesn't matter (much) body since this is an enterprise endpoint and won't go in the dox anyway.
(def ^{:arglists '([request respond raise])} routes
  "`/api/mt/gtap` routes."
  (api.macros/ns-handler *ns* api/+check-superuser +check-sandboxes-enabled))
