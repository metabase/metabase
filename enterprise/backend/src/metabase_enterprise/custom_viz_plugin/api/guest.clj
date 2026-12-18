(ns metabase-enterprise.custom-viz-plugin.api.guest
  "/api/ee/custom-viz-plugin/guest endpoints: the plugins a guest embed needs, authorized by its signed JWT instead of a
  session. A superuser can also use them for an embed that is not published yet, to preview it. The token of a legacy
  static embed works too: only the frontend keeps custom visualizations out of those."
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
  [object]
  (api/check-404 object)
  (api/check-not-archived object)
  ;; an admin previews an embed before publishing it
  (when-not api/*is-superuser?*
    (api/check (:enable_embedding object)
               [400 (tru "Embedding is not enabled for this object.")])))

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
  "The displays that the resource signed in `token` draws, as a set of strings. Throws a 400 or a 404 when that resource
  can't be embedded; a superuser also gets one that is not published."
  [token]
  (embedding.validation/check-embedding-enabled)
  (let [unsigned                     (embedding.jwt/unsign token)
        {:keys [question dashboard]} (embedding.jwt/get-in-unsigned-token-or-throw unsigned [:resource])
        displays                     (cond
                                       question
                                       (let [card (custom-viz-plugin.db/embedded-card
                                                   (eid-translation/->id-or-404 :model/Card question))]
                                         (check-embeddable card)
                                         [(:display card)])

                                       dashboard
                                       (let [dashboard-id (eid-translation/->id-or-404 :model/Dashboard dashboard)]
                                         (check-embeddable (custom-viz-plugin.db/embedded-dashboard dashboard-id))
                                         (dashboard-displays dashboard-id))

                                       :else
                                       (throw (ex-info (tru "Token is missing a question or a dashboard.")
                                                       {:status-code 400})))]
    (into #{} (map u/qualified-name) displays)))

(defn- token-plugins
  "The enabled, uploaded plugins that draw the resource signed in `token`. None when custom visualizations are off."
  [token]
  (let [displays (token-displays token)]
    (when (custom-viz.settings/custom-viz-enabled)
      (->> (custom-viz-plugin.db/active-enabled-non-blob-plugins)
           (filter #(contains? displays (str "custom:" (:identifier %))))
           ;; a dev-only plugin has no uploaded bundle: it would be fetched from a developer's machine
           (filter :bundle_hash)
           (remove #(manifest/identifier-error (:identifier %)))))))

(api.macros/defendpoint :get "/:token/list" :- [:sequential GuestPluginResponse]
  "List the custom visualization plugins used by the question or dashboard signed in `token`."
  [{:keys [token]} :- [:map {:closed true} [:token ms/NonBlankString]]]
  (mapv (fn [{:keys [id] :as plugin}]
          (assoc (select-keys plugin [:id :identifier :display_name :bundle_hash])
                 :bundle_url (format "/api/ee/custom-viz-plugin/guest/%s/%d/bundle" token id)
                 :icon       nil
                 :warnings   []))
        (token-plugins token)))

(api.macros/defendpoint :get "/:token/:id/bundle" :- :any
  "The JS bundle of a plugin used by the question or dashboard signed in `token`, as plain text, the way GitHub serves
  raw files. It is not `application/javascript`, and `nosniff` stops a browser from guessing it is, so that no page can
  load this URL as a script."
  [{:keys [token id]} :- [:map {:closed true}
                          [:token ms/NonBlankString]
                          [:id    ms/PositiveInt]]]
  (let [plugin (api/check-404 (u/seek #(= id (:id %)) (token-plugins token)))
        bundle (api/check-404 (cache/get-bundle plugin))]
    {:status  200
     :headers {"Content-Type"                 "text/plain; charset=utf-8"
               "X-Content-Type-Options"       "nosniff"
               "Cross-Origin-Resource-Policy" "same-origin"}
     :body    (:content bundle)}))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/custom-viz-plugin/guest` routes."
  (api.macros/ns-handler *ns*))
