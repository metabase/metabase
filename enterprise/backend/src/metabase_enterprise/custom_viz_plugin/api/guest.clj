(ns metabase-enterprise.custom-viz-plugin.api.guest
  "/api/ee/custom-viz-plugin/guest endpoints: the plugins a guest embed needs, authorized by its signed JWT instead of a
  session."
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
   ;; present to match the shape of `/list`, but never disclosed to a guest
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

(defn- token-displays
  "The displays of the cards that the resource signed in `token` shows, as a set of strings. Throws a 400 or a 404 unless
  that resource can be embedded."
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
                                         (custom-viz-plugin.db/dashboard-card-displays dashboard-id))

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

(api.macros/defendpoint :get "/:token/:id/bundle" :- [:map {:closed true} [:source :string]]
  "The JS bundle of a plugin used by the question or dashboard signed in `token`, as a JSON string so that no page can
  load this URL as a script."
  [{:keys [token id]} :- [:map {:closed true}
                          [:token ms/NonBlankString]
                          [:id    ms/PositiveInt]]]
  (let [plugin (api/check-404 (u/seek #(= id (:id %)) (token-plugins token)))
        bundle (api/check-404 (cache/get-bundle plugin))]
    {:source (:content bundle)}))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/custom-viz-plugin/guest` routes."
  (api.macros/ns-handler *ns*))
