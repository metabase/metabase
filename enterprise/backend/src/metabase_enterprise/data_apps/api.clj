(ns metabase-enterprise.data-apps.api
  "Data-app endpoints, mounted at `/api/ee/apps`: manage data apps and the groups that can read their collections, serve
  their bundles, and generate the TypeScript files of their repository."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.data-apps.apps :as data-apps.apps]
   [metabase-enterprise.data-apps.checks :as data-apps.checks]
   [metabase-enterprise.data-apps.config :as data-app.config]
   [metabase-enterprise.data-apps.db :as data-apps.db]
   [metabase-enterprise.data-apps.generate :as data-apps.generate]
   [metabase-enterprise.data-apps.group-access :as data-app.group-access]
   [metabase-enterprise.data-apps.models.data-app :as data-app]
   [metabase.actions.schema :as actions.schema]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.visualization :as lib.schema.visualization]
   [metabase.server.middleware.security :as mw.security]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io ByteArrayInputStream)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Constants ------------------------------------------------

;; Slug must not collide with the literal `repo-status`/`generate` sub-routes.
(def ^:private slug-regex #"(?!repo-status$|generate$)[^/]+")

(def ^:private bundle-cache-control
  ;; `no-cache` so the browser may cache but must revalidate via the content-hash ETag, which we answer with a 304.
  ;; `private` as the response names the actions its viewer runs, which no shared cache may give another.
  "private, no-cache")

(def ^:private bundle-response-headers
  {"Content-Type"                 "application/javascript"
   "X-Content-Type-Options"       "nosniff"
   "Cross-Origin-Resource-Policy" "same-origin"
   "Referrer-Policy"              "no-referrer"
   "Cache-Control"                bundle-cache-control})

(def ^:private runnable-actions-header
  "X-Metabase-Data-App-Runnable-Actions")

;;; ------------------------------------------------ Helpers ------------------------------------------------

(defn- repo-status []
  (let [url (data-apps.apps/repo-url)]
    {:configured (some? url)
     :url        url}))

(defn- if-none-match-hashes
  "Parse an `If-None-Match` header into the set of bare hashes it lists, dropping
   any `W/` weak prefix and surrounding quotes (handles a comma-separated list)."
  [header]
  (->> (some-> header (str/split #"\s*,\s*"))
       (map #(-> % (str/replace-first #"^W/" "") (str/replace #"^\"|\"$" "")))
       set))

;;; ------------------------------------------------ Schemas ------------------------------------------------

(def ^:private DataAppResponse
  [:map
   [:id              ms/PositiveInt]
   [:slug            ms/NonBlankString]
   [:name            ms/NonBlankString]
   [:description     [:maybe :string]]
   [:version         ms/PositiveInt]
   [:outdated        :boolean]
   [:bundle_path     ms/NonBlankString]
   [:enabled         :boolean]
   [:allowed_hosts   [:sequential :string]]
   [:resource_collection_id ms/PositiveInt]
   [:bundle_hash     [:maybe :string]]
   [:allowed_actions {:optional true} [:sequential [:map
                                                    [:id            ms/PositiveInt]
                                                    [:entity_id     ms/NanoIdString]
                                                    [:name          :string]
                                                    [:type          :keyword]
                                                    [:collection_id [:maybe ms/PositiveInt]]
                                                    [:archived      :boolean]]]]
   [:created_at      :any]
   [:updated_at      :any]])

(def ^:private UpdateDataAppRequest
  [:map {:closed true}
   [:enabled :boolean]])

(def ^:private PublicDataAppResponse
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:slug         ms/NonBlankString]
   [:name         ms/NonBlankString]
   [:enabled      :boolean]
   [:outdated     :boolean]])

(def ^:private RepoStatusResponse
  [:map
   [:configured :boolean]
   [:url [:maybe :string]]])

(defn- generated-file-response
  "The response whose body is `text`, a generated TypeScript file, as plain text."
  [text]
  {:status  200
   :headers {"Content-Type" "text/plain; charset=utf-8"}
   :body    text})

(defn- exports-schema
  "A list of `export-schema` with distinct `:name`s."
  [export-schema]
  [:and
   [:sequential export-schema]
   [:fn {:error/message "must have distinct names"} #(or (empty? %) (apply distinct? (map :name %)))]])

(def ^:private GenerateQueriesRequest
  [:map {:closed true}
   [:queries (exports-schema
              [:map {:closed true}
               [:name      ::data-apps.schema/export-name]
               [:entity_id ms/NanoIdString]
               [:query     ::lib-be.schema/maybe-legacy-query]])]])

(def ^:private GenerateActionsRequest
  [:map {:closed true}
   [:actions (exports-schema
              [:multi {:dispatch #(if (= "http_action" (some-> (:type %) name)) :http_action :implicit)}
               [:http_action [:map {:closed true}
                              [:name        ::data-apps.schema/export-name]
                              [:entity_id   ms/NanoIdString]
                              [:type        [:= "http_action"]]
                              [:http_action ::lib.schema.common/open-json.object]]]
               [:implicit [:map {:closed true}
                           [:name      ::data-apps.schema/export-name]
                           [:entity_id ms/NanoIdString]
                           [:kind      ::actions.schema/implicit-action.kind]
                           [:table_id  ::lib.schema.id/table]
                           [:visualization_settings {:optional true}
                            [:maybe ::lib.schema.visualization/visualization-settings]]]]])]])

(def ^:private AddGroupsRequest
  [:map {:closed true}
   [:group_ids [:sequential {:min 1 :max 100} ms/PositiveInt]]])

;;; --------------------------------------------- Repo status ---------------------------------------------

(api.macros/defendpoint :get "/repo-status" :- RepoStatusResponse
  "Status of the connected repository as it relates to data apps. Data apps are
   pulled by the remote-sync import (manual \"Pull changes\", auto-import, or
   saving the settings); the connection is configured on the remote-sync settings page."
  []
  (api/check-superuser)
  (repo-status))

;;; ------------------------------------------------ Apps ------------------------------------------------

(defn- data-app-response
  "Return full data-app metadata, with whether the app is outdated, to superusers and only
   navigational fields to other users."
  [app]
  (cond-> (assoc app :outdated (data-app.config/outdated? app))
    (not api/*is-superuser?*) (select-keys [:id :slug :name :enabled :outdated])))

(defn- check-not-outdated
  "Refuse an app built for an older contract than this Metabase serves with a 409 carrying
   `:error-code \"data-app-outdated\"`, so the client can show what to do. Applied where the
   contract is served: the bundle for everyone, and the metadata for non-superusers, who have no
   other use for it. Superusers still read it, to badge the app and manage its groups."
  [app]
  (when (data-app.config/outdated? app)
    (throw (ex-info (tru (str "This app was built for version {0} of data apps. Migrate it to the current "
                              "version, then rebuild and sync it again.")
                         (:version app))
                    {:status-code 409, :error-code "data-app-outdated"})))
  app)

(api.macros/defendpoint :get "/" :- [:sequential [:or DataAppResponse PublicDataAppResponse]]
  "List the data apps the user can read. Disabled and outdated apps are listed only to superusers, who see them
  badged."
  []
  (->> (data-apps.db/readable-data-apps api/*current-user-id* (boolean api/*is-superuser?*))
       (remove #(and (not api/*is-superuser?*) (data-app.config/outdated? %)))
       (mapv data-app-response)))

;; NOTE on the `slug-regex` constraint: the default path-param matcher allows slashes inside a segment, so `/:slug`
;; would otherwise swallow `/x/bundle`. The regex also excludes the literal `repo-status` and `generate` routes.
(api.macros/defendpoint :put ["/:slug" :slug slug-regex] :- DataAppResponse
  "Enable or disable a data app, which is served to superusers only while disabled and otherwise changes only through
  a repository import."
  [{:keys [slug]} :- [:map {:closed true} [:slug ms/NonBlankString]]
   _query-params
   {:keys [enabled]} :- UpdateDataAppRequest]
  (let [{:keys [id] :as app} (api/check-404 (data-apps.db/data-app-by-slug slug))]
    (api/update-check app {:enabled enabled})
    (data-app/update-data-apps! [{:id id :enabled enabled}])
    (data-app-response (data-apps.db/data-app id))))

(api.macros/defendpoint :post "/generate/queries" :- :any
  "The `src/metabase.queries.ts` file of a data app, as plain text, which declares each question in `queries` under its
  `name`, with its `entity_id` and the columns its `query` returns. Nothing is saved. Superusers only."
  [_route-params
   _query-params
   {:keys [queries]} :- GenerateQueriesRequest]
  (api/check-superuser)
  (generated-file-response (data-apps.generate/queries queries)))

(api.macros/defendpoint :post "/generate/actions" :- :any
  "The `src/metabase.actions.ts` file of a data app, as plain text, which declares each action in `actions` under its
  `name`, with its `entity_id`: an implicit action with the parameters of its `kind` on its Table, and an HTTP action
  with the types of its parameters and result, from its `http_action`. Nothing is saved. Superusers only."
  [_route-params
   _query-params
   {:keys [actions]} :- GenerateActionsRequest]
  (api/check-superuser)
  (generated-file-response (data-apps.generate/actions actions)))

(def ^:private GroupPermissionWarning
  [:map
   [:group_id ms/PositiveInt]
   [:missing_tables
    [:sequential
     [:map
      [:id ms/PositiveInt]
      [:name :string]
      [:schema [:maybe :string]]
      [:database_id ms/PositiveInt]
      [:database_name :string]]]]
   [:missing_actions
    [:sequential
     [:map
      [:id ms/PositiveInt]
      [:name :string]
      [:collection_id [:maybe ms/PositiveInt]]
      [:collection_name [:maybe :string]]]]]])

(api.macros/defendpoint :get ["/:slug/group-permission-warnings" :slug slug-regex]
  :- [:sequential GroupPermissionWarning]
  "Return the tables and the opted-in data actions that the groups listed for this app have no access to."
  [{:keys [slug]} :- [:map {:closed true} [:slug ms/NonBlankString]]]
  (api/check-superuser)
  (data-app.group-access/permission-warnings (api/check-404 (data-apps.db/data-app-by-slug slug))))

(def ^:private AssignedGroup
  [:map
   [:id ms/PositiveInt]
   [:name :string]
   [:member_count ms/IntGreaterThanOrEqualToZero]
   [:is_tenant_group :boolean]])

(api.macros/defendpoint :get ["/:slug/groups" :slug slug-regex] :- [:sequential AssignedGroup]
  "List the groups other than Administrators that can read a data app's resource collection."
  [{:keys [slug]} :- [:map {:closed true} [:slug ms/NonBlankString]]]
  (api/check-superuser)
  (data-app.group-access/assigned-groups (api/check-404 (data-apps.db/data-app-by-slug slug))))

(api.macros/defendpoint :post ["/:slug/groups" :slug slug-regex] :- [:sequential AssignedGroup]
  "Grant a batch of internal or tenant groups read access to a data app's resource collection atomically."
  [{:keys [slug]} :- [:map {:closed true} [:slug ms/NonBlankString]]
   _query-params
   {group-ids :group_ids} :- AddGroupsRequest]
  (api/check-superuser)
  (data-app.group-access/add-groups! (api/check-404 (data-apps.db/data-app-by-slug slug)) group-ids))

(api.macros/defendpoint :delete ["/:slug/groups/:group-id" :slug slug-regex] :- :nil
  "Revoke a group's access to a data app's resource collection."
  [{:keys [slug group-id]} :- [:map {:closed true} [:slug ms/NonBlankString] [:group-id ms/PositiveInt]]]
  (api/check-superuser)
  (data-app.group-access/remove-group! (api/check-404 (data-apps.db/data-app-by-slug slug)) group-id))

(defn- allowed-actions
  "The actions `app` lists in `allowed_actions`, archived ones too, by name."
  [{app-id :id}]
  (->> (data-apps.db/actions-with-collections (vec (get (data-apps.db/opted-in-action-ids [app-id]) app-id)))
       (map #(select-keys % [:id :entity_id :name :type :collection_id :archived]))
       (sort-by (juxt :name :id))
       vec))

;; Not tagged `data-apps:base`, though the bundle route below is — which looks backwards until
;; you place the two callers. `DataAppView` fetches this metadata on the *host* page to decide
;; what iframe to render, before any data-app realm exists, so the request never carries the
;; marker. The bundle is fetched from inside that iframe, where it does.
(api.macros/defendpoint :get ["/:slug" :slug slug-regex] :- [:or DataAppResponse PublicDataAppResponse]
  "Fetch metadata for a single data app by its slug, disabled ones to superusers only, who also read the actions it lists
  in `allowed_actions`."
  [{:keys [slug]} :- [:map {:closed true} [:slug ms/NonBlankString]]]
  (let [app (data-apps.checks/live-app-by-slug slug)]
    (if api/*is-superuser?*
      (assoc (data-app-response app) :allowed_actions (allowed-actions app))
      (data-app-response (check-not-outdated app)))))

(api.macros/defendpoint :get ["/:slug/bundle" :slug slug-regex] :- :any
  "Serve the cached JS bundle and its CSP for a single data app by slug, disabled ones to superusers only, with the
   entity ids of the actions it lists that the user runs through it.
   Honors `If-None-Match` against the content-hash ETag with a 304, which carries those ids too."
  {:scope api-scope/data-app}
  [{:keys [slug]} :- [:map {:closed true} [:slug ms/NonBlankString]]
   _query-params
   _body
   request
   respond
   raise]
  (try
    (let [row      (check-not-outdated (data-apps.checks/live-app-by-slug slug))
          hash     (:bundle_hash row)
          etag     (some->> hash (format "\"%s\""))
          runnable (json/encode (data-apps.checks/runnable-action-entity-ids row))]
      (cond
        (and hash (contains? (if-none-match-hashes (get-in request [:headers "if-none-match"])) hash))
        ;; 304 carries only the cacheable headers (Cache-Control) + ETag — never
        ;; Content-Type or a body, per RFC 9110 §15.4.5. `:body` must be present, even nil:
        ;; without it the endpoint wrapper sends this map as the JSON body of a 200. The runnable actions go too, as
        ;; they change with grants while the bundle doesn't.
        (respond {:status  304
                  :headers {"Cache-Control" bundle-cache-control, "ETag" etag, runnable-actions-header runnable}
                  :body    nil})

        :else
        (let [^bytes bundle (data-apps.db/data-app-bundle (:id row))]
          (if (and bundle (pos? (alength bundle)))
            (respond {:status  200
                      :headers (-> bundle-response-headers
                                   (assoc "X-Metabase-Data-App-Allowed-Hosts"
                                          (json/encode (:allowed_hosts row))
                                          "X-Metabase-Data-App-Content-Security-Policy"
                                          (mw.security/embedded-data-app-content-security-policy (:allowed_hosts row))
                                          runnable-actions-header
                                          runnable)
                                   (cond-> etag (assoc "ETag" etag)))
                      :body    (ByteArrayInputStream. bundle)})
            (respond {:status  404
                      :headers {"Content-Type" "application/json"}
                      :body    "{\"error\":\"This app has no bundle yet\"}"})))))
    (catch Throwable e
      (raise e))))

(def routes
  "`/api/ee/apps` routes."
  (api.macros/ns-handler *ns* +auth))
