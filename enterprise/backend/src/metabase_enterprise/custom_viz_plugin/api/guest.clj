(ns metabase-enterprise.custom-viz-plugin.api.guest
  "/api/ee/custom-viz-plugin/guest endpoints: the plugins a guest embed needs, authorized by its signed JWT instead of a
  session. Only an item published as a guest embed gets plugins: the token of a deprecated static embed gets none, so
  the embed shows the default visualization.

  The admin-only previews of these endpoints are in [[metabase.embedding-rest.api.preview-embed]], which calls the
  `defenterprise` functions here."
  (:require
   [metabase-enterprise.custom-viz-plugin.cache :as cache]
   [metabase-enterprise.custom-viz-plugin.db :as custom-viz-plugin.db]
   [metabase-enterprise.custom-viz-plugin.manifest :as manifest]
   [metabase-enterprise.custom-viz-plugin.settings :as custom-viz.settings]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.embedding.jwt :as embedding.jwt]
   [metabase.embedding.validation :as embedding.validation]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private GuestPluginResponse
  [:map {:closed true}
   [:id           ms/PositiveInt]
   [:identifier   ms/NonBlankString]
   [:display_name ms/NonBlankString]
   [:bundle_url   ms/NonBlankString]
   [:bundle_hash  ms/NonBlankString]
   ;; present to match the shape of `/api/ee/custom-viz-plugin/list`, but never disclosed to a guest
   [:icon         :nil]
   [:warnings     [:= []]]])

(defn- check-embeddable
  [object preview?]
  (api/check-404 object)
  (api/check-not-archived object)
  (when-not preview?
    (api/check (:enable_embedding object)
               [400 (tru "Embedding is not enabled for this object.")])))

(defn- guest-embed?
  "Whether `object` was published as a guest embed, not as a deprecated static embed. A preview has no such need: an
  unpublished object has no `:embedding_type`."
  [object preview?]
  (or preview? (= "guest-embed" (:embedding_type object))))

(defn- dashboard-displays
  "The displays that the dashboard draws from the main card of each dashcard."
  [dashboard-id]
  ;; an action is drawn as a button, and a visualizer card with a built-in chart: neither draws its card's own display
  (when-let [card-ids (->> (custom-viz-plugin.db/dashboard-dashcards dashboard-id)
                           (remove :action_id)
                           (remove (comp :visualization :visualization_settings))
                           (keep :card_id)
                           not-empty)]
    (custom-viz-plugin.db/unarchived-card-displays card-ids)))

(defn- token-displays
  "The displays that the resource named in `unsigned-token` draws, as a set of strings, none unless it is published as a
  guest embed. Throws a 400 or a 404 when that resource can't be embedded; with `preview?`, it need not be published."
  [unsigned-token preview?]
  (let [{:keys [question dashboard]} (embedding.jwt/get-in-unsigned-token-or-throw unsigned-token [:resource])
        displays                     (cond
                                       question
                                       (let [card (custom-viz-plugin.db/embedded-card
                                                   (eid-translation/->id-or-404 :model/Card question))]
                                         (check-embeddable card preview?)
                                         (when (guest-embed? card preview?)
                                           [(:display card)]))

                                       dashboard
                                       (let [dashboard-id (eid-translation/->id-or-404 :model/Dashboard dashboard)
                                             dashboard    (custom-viz-plugin.db/embedded-dashboard dashboard-id)]
                                         (check-embeddable dashboard preview?)
                                         (when (guest-embed? dashboard preview?)
                                           (dashboard-displays dashboard-id)))

                                       :else
                                       (throw (ex-info (tru "Token is missing a question or a dashboard.")
                                                       {:status-code 400})))]
    (into #{} (map u/qualified-name) displays)))

(defn- token-plugins
  "The enabled, uploaded plugins that draw the resource named in `unsigned-token`. None when custom visualizations are
  off."
  [unsigned-token preview?]
  (let [displays (token-displays unsigned-token preview?)]
    (when (custom-viz.settings/custom-viz-enabled)
      (->> (custom-viz-plugin.db/active-enabled-non-blob-plugins)
           (filter #(contains? displays (str "custom:" (:identifier %))))
           ;; a dev-only plugin has no uploaded bundle: it would be fetched from a developer's machine
           (filter :bundle_hash)
           (remove #(manifest/identifier-error (:identifier %)))))))

(defn- plugin-list
  "What a guest gets to know of `plugins`, with their bundles served under `base-path`."
  [plugins base-path]
  (mapv (fn [{:keys [id] :as plugin}]
          (assoc (select-keys plugin [:id :identifier :display_name :bundle_hash])
                 :bundle_url (format "%s/%d/bundle" base-path id)
                 :icon       nil
                 :warnings   []))
        plugins))

(defn- bundle-response
  "The bundle of the plugin with `id`, as plain text. Throws a 404 when it is not one of `plugins`."
  [plugins id]
  (let [plugin (api/check-404 (u/seek #(= id (:id %)) plugins))
        bundle (api/check-404 (cache/get-bundle plugin))]
    {:status  200
     :headers {"Content-Type"                 "text/plain; charset=utf-8"
               "X-Content-Type-Options"       "nosniff"
               "Cross-Origin-Resource-Policy" "same-origin"}
     :body    (:content bundle)}))

(defn- check-and-unsign [token]
  (embedding.validation/check-embedding-enabled)
  (embedding.jwt/unsign token))

(api.macros/defendpoint :get "/:token/list" :- [:sequential GuestPluginResponse]
  "List the custom visualization plugins used by the question or dashboard signed in `token`."
  [{:keys [token]} :- [:map {:closed true} [:token ms/NonBlankString]]]
  (plugin-list (token-plugins (check-and-unsign token) false)
               (str "/api/ee/custom-viz-plugin/guest/" token)))

(api.macros/defendpoint :get "/:token/:id/bundle" :- :any
  "The JS bundle of a plugin used by the question or dashboard signed in `token`, as plain text, the way GitHub serves
  raw files. It is not `application/javascript`, and `nosniff` stops a browser from guessing it is, so that no page can
  load this URL as a script."
  [{:keys [token id]} :- [:map {:closed true}
                          [:token ms/NonBlankString]
                          [:id    ms/PositiveInt]]]
  (bundle-response (token-plugins (check-and-unsign token) false) id))

(defenterprise preview-custom-viz-plugins
  "The custom visualization plugins used by the question or dashboard named in `unsigned-token`, which need not be
  published, with their bundles served under `base-path`. The caller checks that the user is an admin."
  :feature :custom-viz
  [unsigned-token base-path]
  (plugin-list (token-plugins unsigned-token true) base-path))

(defenterprise preview-custom-viz-bundle
  "The response with the JS bundle of the plugin with `id`, when the question or dashboard named in `unsigned-token`,
  which need not be published, uses it. The caller checks that the user is an admin."
  :feature :custom-viz
  [unsigned-token id]
  (bundle-response (token-plugins unsigned-token true) id))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/custom-viz-plugin/guest` routes."
  (api.macros/ns-handler *ns*))
