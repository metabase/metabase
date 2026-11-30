(ns metabase.server.middleware.preview
  "Ring middleware that keeps a preview read-only: a request that runs as a previewed person (see
  [[metabase.server.middleware.session]]) may read, and anything else is refused with a 403 `preview-read-only`."
  (:require
   [clojure.string :as str]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(def ^:private reading-methods #{:get :head :options})

(def reading-post-routes
  "The POST routes that only read, written as the `paths` keys of the OpenAPI spec are: they run a query, a saved
  question or a dashboard card as the current user, download its result, or load filter values. Every other POST is
  refused in a preview, and `metabase.server.middleware.preview-test` fails for a POST route that is on neither this
  list nor its list of refused routes."
  ["/api/card/pivot/{card-id}/query"
   "/api/card/{card-id}/query"
   "/api/card/{card-id}/query/{export-format}"
   "/api/dashboard/pivot/{dashboard-id}/dashcard/{dashcard-id}/card/{card-id}/query"
   "/api/dashboard/{dashboard-id}/dashcard/{dashcard-id}/card/{card-id}/query"
   "/api/dashboard/{dashboard-id}/dashcard/{dashcard-id}/card/{card-id}/query/{export-format}"
   "/api/dataset"
   "/api/dataset/native"
   "/api/dataset/parameter/remapping"
   "/api/dataset/parameter/search/{query}"
   "/api/dataset/parameter/values"
   "/api/dataset/pivot"
   "/api/dataset/query_metadata"
   "/api/dataset/{export-format}"])

(def ^:private reading-post-patterns
  (mapv (fn [template]
          (->> (str/split template #"/" -1)
               (map #(if (re-matches #"\{[^}/]+\}" %) "[^/]+" (java.util.regex.Pattern/quote %)))
               (str/join "/")
               (#(re-pattern (str "^" % "$")))))
        reading-post-routes))

(defn- reading-request?
  [{:keys [request-method uri]}]
  (or (contains? reading-methods request-method)
      (and (= :post request-method)
           (let [path (str/replace (or uri "") #"/+$" "")]
             (boolean (some #(re-matches % path) reading-post-patterns))))))

(defn refuse-unless-reading
  "Middleware that refuses a request of a live preview (one with `:previewing-admin-id`) that isn't a read with a 403
  `preview-read-only`: only GET, HEAD, OPTIONS and the POSTs of [[reading-post-routes]] pass. Other requests pass
  untouched. It must run inside the exception handler, so the refusal is formatted like any other API error."
  [handler]
  (fn [{:keys [previewing-admin-id] :as request} respond raise]
    (if (and previewing-admin-id (not (reading-request? request)))
      (raise (ex-info (str (tru "This preview is read-only, so nothing can be changed."))
                      {:status-code 403, :error-code "preview-read-only"}))
      (handler request respond raise))))
