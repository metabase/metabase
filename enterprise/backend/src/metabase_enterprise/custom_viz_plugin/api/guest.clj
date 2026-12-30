(ns metabase-enterprise.custom-viz-plugin.api.guest
  "/api/ee/custom-viz-plugin/guest endpoints: the custom visualizations a guest embed needs, authorized by its signed JWT
  instead of a session. The token of a static embed works too: only the frontend keeps custom visualizations out of
  those.

  The `preview-*` functions serve the same data for an admin's embed preview, where the question or dashboard need not
  be published."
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
   ;; the frontend reads the same fields for every plugin, but a guest has no session to fetch an icon with
   [:icon         :nil]
   [:warnings     [:= []]]])

(defn- check-embeddable
  [object preview?]
  (api/check-404 object)
  (api/check-not-archived object)
  (when-not preview?
    (api/check (:enable_embedding object)
               [400 (tru "Embedding is not enabled for this object.")])))

(defn- dashboard-displays
  "The displays that the dashboard draws from the main card of each dashcard."
  [dashboard-id]
  (when-let [card-ids (->> (custom-viz-plugin.db/dashboard-dashcards dashboard-id)
                           ;; an action shows a button, not its card's display
                           (remove :action_id)
                           ;; a visualizer card shows a built-in chart, not its card's display
                           (remove (comp :visualization :visualization_settings))
                           (keep :card_id)
                           not-empty)]
    (custom-viz-plugin.db/unarchived-card-displays card-ids)))

(defn- token-displays
  "The displays that the resource named in `unsigned-token` draws, as a set of strings. Throws a 400 or a 404 when that
  resource can't be embedded; with `preview?`, it need not be published."
  [unsigned-token preview?]
  (let [{:keys [question dashboard]} (embedding.jwt/get-in-unsigned-token-or-throw unsigned-token [:resource])
        displays                     (cond
                                       question
                                       (let [card (custom-viz-plugin.db/embedded-card
                                                   (eid-translation/->id-or-404 :model/Card question))]
                                         (check-embeddable card preview?)
                                         [(:display card)])

                                       dashboard
                                       (let [dashboard-id (eid-translation/->id-or-404 :model/Dashboard dashboard)]
                                         (check-embeddable (custom-viz-plugin.db/embedded-dashboard dashboard-id)
                                                           preview?)
                                         (dashboard-displays dashboard-id))

                                       :else
                                       (throw (ex-info (tru "Token is missing a question or a dashboard.")
                                                       {:status-code 400})))]
    (into #{} (map u/qualified-name) displays)))

(defn- token-plugins
  "The enabled, uploaded custom visualization plugins that draw the resource named in `unsigned-token`. None when custom
  visualizations are off."
  [unsigned-token preview?]
  (let [displays (token-displays unsigned-token preview?)]
    (when (custom-viz.settings/custom-viz-enabled)
      (->> (custom-viz-plugin.db/active-enabled-non-blob-plugins)
           (filter #(contains? displays (str "custom:" (:identifier %))))
           ;; a dev-only plugin has no uploaded bundle: it would be fetched from a developer's machine
           (filter :bundle_hash)
           (remove #(manifest/identifier-error (:identifier %)))))))

(defn- plugin->guest-response
  "What a guest gets to know of `plugin`, with its bundle served under `base-path`."
  [{:keys [id] :as plugin} base-path]
  (assoc (select-keys plugin [:id :identifier :display_name :bundle_hash])
         :bundle_url (format "%s/%d/bundle" base-path id)
         :icon       nil
         :warnings   []))

(defn- bundle-response
  "The response with the bundle of the plugin with `id`, as plain text. A 404 response when `plugins` has no such plugin,
  or when its bundle can't be read."
  [plugins id]
  (let [plugin (u/seek #(= id (:id %)) plugins)
        entry  (some-> plugin cache/get-bundle)]
    (if entry
      {:status  200
       :headers {"Content-Type"                 "text/plain; charset=utf-8"
                 "X-Content-Type-Options"       "nosniff"
                 "Cross-Origin-Resource-Policy" "same-origin"
                 "Referrer-Policy"              "no-referrer"}
       :body    (:content entry)}
      ;; returned, not thrown, because the guest routes answer a thrown error with a 400
      {:status 404
       :body   (tru "Not found.")})))

(defn- check-and-unsign [token]
  (embedding.validation/check-embedding-enabled)
  (embedding.jwt/unsign token))

(api.macros/defendpoint :get "/:token/list" :- [:sequential GuestPluginResponse]
  "List the custom visualization plugins used by the question or dashboard signed in `token`."
  [{:keys [token]} :- [:map {:closed true} [:token embedding.jwt/EncodedToken]]]
  (let [base-path (str "/api/ee/custom-viz-plugin/guest/" token)]
    (mapv #(plugin->guest-response % base-path)
          (token-plugins (check-and-unsign token) false))))

(api.macros/defendpoint :get "/:token/:id/bundle" :- :any
  "The JS bundle of a plugin used by the question or dashboard signed in `token`, as plain text, so that no page can
  load this URL as a script."
  [{:keys [token id]} :- [:map {:closed true}
                          [:token embedding.jwt/EncodedToken]
                          [:id    ms/PositiveInt]]]
  (bundle-response (token-plugins (check-and-unsign token) false) id))

(defenterprise preview-custom-viz-plugins
  "The custom visualization plugins used by the question or dashboard named in `unsigned-token`, with their bundles
  served under `base-path`. The question or dashboard need not be published, so the caller must check that the user is
  an admin."
  :feature :custom-viz
  [unsigned-token base-path]
  (mapv #(plugin->guest-response % base-path)
        (token-plugins unsigned-token true)))

(defenterprise preview-custom-viz-bundle
  "The response with the JS bundle of the plugin with `id`, or a 404 response when the question or dashboard named in
  `unsigned-token` does not use that plugin or the bundle can't be read. The question or dashboard need not be
  published, so the caller must check that the user is an admin."
  :feature :custom-viz
  [unsigned-token id]
  (bundle-response (token-plugins unsigned-token true) id))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/custom-viz-plugin/guest` routes."
  (api.macros/ns-handler *ns*))
