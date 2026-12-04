(ns metabase.server.middleware.preview
  "Ring middleware that keeps a preview read-only: a request that runs as a previewed person (see
  [[metabase.server.middleware.session]]) may read, and anything else is refused with a 403 `preview-read-only`."
  (:require
   [clojure.string :as str]
   [clout.core :as clout]
   [metabase.analytics.core :as analytics]
   [metabase.util.i18n :refer [tru]]))

(set! *warn-on-reflection* true)

(def ^:private reading-methods #{:get :head :options})

(def reading-post-routes
  "The POST routes a preview allows, written as `clout` reads them, with `:name` for a parameter: the ones that only
  read (run a query or a saved card, download a result, load filter values). Every POST route of the API was sorted
  once into this list or `refused-post-routes` in `preview_test.clj`, and every other POST is refused. The list is
  complete because `every-post-route-is-decided-test` compares both lists with the POST routes of the OpenAPI spec and
  fails for a route on neither, so a new POST route has to be decided when it is added."
  ["/api/card/pivot/:card-id/query"
   "/api/card/:card-id/query"
   "/api/card/:card-id/query/:export-format"
   "/api/dashboard/pivot/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query"
   "/api/dashboard/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query"
   "/api/dashboard/:dashboard-id/dashcard/:dashcard-id/card/:card-id/query/:export-format"
   "/api/dataset"
   "/api/dataset/native"
   "/api/dataset/parameter/remapping"
   "/api/dataset/parameter/search/:query"
   "/api/dataset/parameter/values"
   "/api/dataset/pivot"
   "/api/dataset/query_metadata"
   "/api/dataset/:export-format"])

(def ^:private reading-post-matchers
  (mapv clout/route-compile reading-post-routes))

(defn- strip-trailing-slash
  [path]
  (str/replace path #"/+$" ""))

(defn- api-request?
  [{:keys [uri]}]
  (boolean (re-find #"^/api(/|$)" (or uri ""))))

(defn- reading-request?
  [{:keys [request-method uri] :as request}]
  (and (api-request? request)
       (or (contains? reading-methods request-method)
           (and (= :post request-method)
                (let [request {:uri (strip-trailing-slash (or uri ""))}]
                  (boolean (some #(clout/route-matches % request) reading-post-matchers)))))))

(defn refuse-unless-reading
  "Middleware that refuses a request of a live preview (one with `:previewing-admin-id`) that isn't a read with a 403
  `preview-read-only`: only GET, HEAD, OPTIONS and the POSTs of [[reading-post-routes]] pass, and only under `/api`,
  since the preview frame sends its token to the API alone and a GET elsewhere (such as the `/auth/sso` callbacks) can
  write as the previewed person. Other requests pass untouched."
  [handler]
  (fn [{:keys [previewing-admin-id] :as request} respond raise]
    (if (and previewing-admin-id (not (reading-request? request)))
      (raise (ex-info (tru "This preview is read-only, so nothing can be changed.")
                      {:status-code 403, :error-code "preview-read-only"}))
      (handler request respond raise))))

(defn forget-embedding-client
  "Middleware that runs a request of a preview with no embedding client: the preview page is built on the embedding
  SDK, but its reads aren't embed views."
  [handler]
  (fn [{:keys [previewing-admin-id] :as request} respond raise]
    (if previewing-admin-id
      (analytics/without-embedding-client
       (handler request respond raise))
      (handler request respond raise))))
