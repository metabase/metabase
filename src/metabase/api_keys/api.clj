(ns metabase.api-keys.api
  "/api/api-key endpoints for CRUD management of API Keys"
  (:require
   [medley.core :as m]
   [metabase.api-keys.core :as-alias api-keys]
   [metabase.api-keys.db :as api-keys.db]
   [metabase.api-keys.models.api-key :as api-key]
   [metabase.api-keys.schema :as api-keys.schema]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.secret :as u.secret]
   [toucan2.core :as t2]))

(defn- maybe-expose-key [api-key]
  (if (contains? api-key :unmasked_key)
    (update api-key :unmasked_key u.secret/expose)
    api-key))

(defn- present-api-key
  "Takes an ApiKey and hydrates/selects keys as necessary to put it into a standard form for responses"
  [api-key]
  (-> api-key
      (t2/hydrate :group :updated_by :paused_by)
      (select-keys [:created_at
                    :updated_at
                    :updated_by
                    :id
                    :group
                    :unmasked_key
                    :name
                    :masked_key
                    :last_used_at
                    :paused_at
                    :paused_by])
      ;; only scoped keys carry a scope, so an unscoped key's response keeps its shape
      (m/assoc-some :scope (:scope api-key))
      (maybe-expose-key)
      (update :updated_by #(select-keys % [:common_name :id]))
      (update :paused_by #(some-> % (select-keys [:common_name :id])))))

(mr/def ::user-ref
  [:map {:closed true}
   [:id          pos-int?]
   [:common_name [:maybe :string]]])

(mr/def ::presented-api-key
  [:map {:closed true}
   [:id           ::api-keys.schema/id]
   [:name         ::api-keys.schema/name]
   [:masked_key   ::api-keys.schema/key.masked]
   [:group        [:map {:closed true}
                   [:id   [:maybe pos-int?]]
                   [:name [:maybe :string]]]]
   [:created_at   ::api-keys.schema/timestamp]
   [:updated_at   ::api-keys.schema/timestamp]
   [:updated_by   [:or ::user-ref [:map {:closed true}]]]
   [:last_used_at [:maybe ::api-keys.schema/timestamp]]
   [:paused_at    [:maybe ::api-keys.schema/timestamp]]
   [:paused_by    [:maybe ::user-ref]]
   [:scope        {:optional true} ::api-keys.schema/scope]])

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Create a new API key (and an associated `User`) with the provided name and group ID. With `scope`
  `workspace-manager`, the key is accepted only on the workspace manager endpoints (403 elsewhere), which also need its
  group to be Administrators."
  [_route-params
   _query-params
   {group-id :group_id, key-name :name, scope :scope, :as _body}
   :- [:map {:closed true}
       [:group_id ::api-keys.schema/id]
       [:name     ms/NonBlankString]
       [:scope    {:optional true} [:maybe [:enum {:decode/api keyword} :workspace-manager]]]]]
  (api/check-superuser)
  (-> (api-key/create-api-key-with-new-user! (cond-> {:key-name key-name, :group-id group-id}
                                               scope (assoc :scope scope)))
      present-api-key))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/count"
  "Get the count of API keys in the DB with the default or the `workspace-manager` scope."
  []
  (api/check-superuser)
  (api-keys.db/admin-listed-api-key-count))

(mr/def ::set-by-pause-and-resume
  "Set only by the pause and resume endpoints."
  (mu/never {:error/message "set only by the pause and resume endpoints"}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update an API key by changing its group and/or its name"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {group-id :group_id, key-name :name} :- [:map {:closed true}
                                            [:group_id     {:optional true} [:maybe ms/PositiveInt]]
                                            [:name         {:optional true} [:maybe ::api-keys.schema/name]]
                                            [:paused       {:optional true} ::set-by-pause-and-resume]
                                            [:paused_at    {:optional true} ::set-by-pause-and-resume]
                                            [:paused_by    {:optional true} ::set-by-pause-and-resume]
                                            [:paused_by_id {:optional true} ::set-by-pause-and-resume]]]
  (api/check-superuser)
  (api/let-404 [api-key-before (api-keys.db/api-key id)]
    (api-key/update-api-keys! [(m/assoc-some {:id id} ::api-keys/group-id group-id, :name key-name)]
                              {:context {:details {:previous-group (:group (t2/hydrate api-key-before :group))}}})
    (present-api-key (api-keys.db/api-key id))))

(api.macros/defendpoint :post "/pause-all" :- [:map {:closed true}
                                               [:paused :int]]
  "Pause every active API key with the default or the `workspace-manager` scope, the caller's own key included, and
  return how many were paused. Each must be resumed on its own."
  []
  (api/check-superuser)
  {:paused (api-key/pause-all-api-keys! api/*current-user-id*)})

(api.macros/defendpoint :put "/:id/pause" :- ::presented-api-key
  "Pause an API key: it stops authenticating until it is resumed. Pausing a paused key keeps when and by whom it was
  first paused."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::api-keys.schema/id]]]
  (api/check-superuser)
  (api/check-404 (api-keys.db/admin-listed-api-key id))
  (api-key/pause-api-keys! [id] api/*current-user-id*)
  (present-api-key (api-keys.db/api-key id)))

(api.macros/defendpoint :put "/:id/resume" :- ::presented-api-key
  "Resume a paused API key. Resuming an active key changes nothing."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::api-keys.schema/id]]]
  (api/check-superuser)
  (api/check-404 (api-keys.db/admin-listed-api-key id))
  (api-key/resume-api-keys! [id] api/*current-user-id*)
  (present-api-key (api-keys.db/api-key id)))

(api.macros/defendpoint :put "/:id/regenerate" :- [:map
                                                   [:id           ::api-keys.schema/id]
                                                   [:unmasked_key ::api-keys.schema/key.raw]
                                                   [:masked_key   ::api-keys.schema/key.masked]
                                                   [:prefix       ::api-keys.schema/prefix]]
  "Regenerate an API Key"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::api-keys.schema/id]]]
  (api/check-superuser)
  (api/check-404 (api-keys.db/api-key-exists? id))
  (let [regenerated (api-key/regenerate! id)]
    {:id           id
     :unmasked_key (u.secret/expose (:unmasked-key regenerated))
     :masked_key   (:masked-key regenerated)
     :prefix       (:prefix regenerated)}))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Get a list of API keys with the default or the `workspace-manager` scope. Non-paginated."
  []
  (api/check-superuser)
  (let [api-keys (t2/hydrate (api-keys.db/admin-listed-api-keys) :group :updated_by)]
    (map present-api-key api-keys)))

(api.macros/defendpoint :delete "/:id" :- ::api/generic-204-no-content
  "Delete an ApiKey"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ::api-keys.schema/id]]]
  (api/check-superuser)
  (api/let-404 [api-key (api-keys.db/api-key id)]
    (api-key/delete-api-keys! [id] {:context {:details {:previous-group (:group (t2/hydrate api-key :group))}}}))
  api/generic-204-no-content)

(comment
  (require '[metabase.api.open-api])

  ;; check the generated docs
  (metabase.api.open-api/open-api-spec (api.macros/ns-handler) "/api/api-key"))
