(ns metabase.api.docs
  "OpenAPI documentation for our API."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [compojure.core :refer [GET]]
   [metabase.api.docs.regenerate :as docs.regenerate]
   [metabase.api.open-api :as open-api]
   [metabase.api.util.handlers :as handlers]
   [metabase.config.core :as config]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [potemkin :as p]
   [ring.middleware.content-type :as content-type]
   [ring.util.response :as response]))

(set! *warn-on-reflection* true)

;; kept on this namespace so existing callers (metabase.api-routes.cmd) are unaffected by the split
(p/import-vars
 [docs.regenerate
  openapi-file-path
  request-spec-regeneration!
  write-openapi-spec-to-file!])

(defn- read-openapi-spec-from-file
  "Read the OpenAPI specification from the local file.
  Returns the parsed JSON content, or nil if the file doesn't exist or can't be read."
  []
  (try
    (let [file (io/file openapi-file-path)]
      (when (.exists ^java.io.File file)
        (with-open [f (io/reader file)]
          (json/decode+kw f))))
    (catch Throwable e
      (log/errorf "Failed to read OpenAPI specification from file: %s" (ex-message e))
      nil)))

(defn- index-handler
  "OpenAPI 3.1.0 JSON and UI

  https://spec.openapis.org/oas/latest.html"
  ([{:keys [uri], :as _request}]
   ;; /api/docs (no trailing slash) needs to redirect to /api/docs/ (with trailing slash) for the JS to work
   ;; correctly... returning `nil` here will cause the request to fall thru to [[redirect-handler]]
   (when (str/ends-with? uri "/")
     (-> (response/resource-response "openapi/index.html")
         (content-type/content-type-response {:uri "index.html"})
         ;; Better would be to append this to our CSP, but there is no good way right now and it's just a single page.
         ;; Necessary for Scalar to work, script injects styles in runtime.
         (assoc-in [:headers "Content-Security-Policy"] "script-src 'self' 'unsafe-inline' 'unsafe-eval' https://cdn.jsdelivr.net"))))

  ([request respond raise]
   (try
     (respond (index-handler request))
     (catch Throwable e
       (raise e)))))

(defn- cache-spec?
  "Whether to build the spec once and keep it, which is when running from a jar."
  []
  ;; From source the endpoints change as namespaces are re-evaluated, so each request builds a fresh spec. A jar in
  ;; any run mode, `e2e` included, has fixed endpoints.
  (config/jar?))

(defn- spec-json
  "The JSON text of the spec for `root-handler`, in English."
  [root-handler]
  ;; The spec holds translated validation text, and the cached copy serves every caller, so it is never built in the
  ;; locale of whoever asked first.
  (u/prog1 (binding [i18n/*user-locale* "en"]
             (json/encode (docs.regenerate/openapi-spec root-handler)))
    (log/info "Built the OpenAPI specification")))

(def ^:private failed-build-retry-ms
  "How long, in milliseconds, requests rethrow a failed spec build before a request builds again."
  60000)

(defn- retry-failed-build?
  "Whether a request may build again, given `failed-timer`, the [[u/start-timer]] started when the last build failed."
  [failed-timer]
  (>= (u/since-ms failed-timer) failed-build-retry-ms))

(defn- build-once
  "Return a no-argument fn that calls `build` once and returns its result on every later call.
  A call made while another call is building waits for that build.
  When `build` throws, later calls throw an `ex-info` caused by that exception without building, until
  [[retry-failed-build?]], and then build again."
  [build]
  ;; The endpoint is public, so a build that always throws must not run once per request: each build holds the lock,
  ;; and requests queued behind a run of failing builds would tie up the server's request threads.
  (let [state (volatile! nil)
        lock  (Object.)]
    (fn []
      (let [snapshot @state]
        (if (contains? snapshot :value)
          (:value snapshot)
          (locking lock
            (let [{:keys [error failed-timer], :as current} @state]
              (cond
                (contains? current :value)
                (:value current)

                (and error (not (retry-failed-build? failed-timer)))
                (throw (ex-info (format "The OpenAPI spec build failed less than %d seconds ago"
                                        (quot failed-build-retry-ms 1000))
                                {}
                                error))

                :else
                (try
                  (let [built (build)]
                    (vreset! state {:value built})
                    built)
                  (catch Throwable e
                    (vreset! state {:error e, :failed-timer (u/start-timer)})
                    (throw e)))))))))))

(defn- json-handler
  "Given the [[metabase.api-routes.core/routes]] handler, return a Ring handler that returns `openapi.json`.
  Reads the local file when `MB_ENABLE_OPENAPI_AUTO_REGEN` is set and the file is there.
  Otherwise, when [[cache-spec?]] was true as the handler was built, it serves [[spec-json]] through [[build-once]].
  When it was false, it builds a spec per request in the caller's locale."
  [root-handler]
  (let [cache?           (cache-spec?)
        cached-spec-json (build-once #(spec-json root-handler))]
    (fn handler*
      ([_request]
       (let [auto-regen? (config/config-bool :mb-enable-openapi-auto-regen)]
         (if-let [spec (when auto-regen?
                         (read-openapi-spec-from-file))]
           (response/response spec)
           (if cache?
             (-> (response/response (cached-spec-json))
                 (response/content-type "application/json; charset=utf-8"))
             (do
               (when auto-regen?
                 (log/warn "OpenAPI spec file not found, generating on-the-fly"))
               (response/response (docs.regenerate/openapi-spec root-handler)))))))

      ([request respond raise]
       (try
         (respond (handler* request))
         (catch Throwable e
           (raise e)))))))

(defn- redirect-handler
  ([_request]
   {:status  302
    :headers {"Location" (str (system/site-path) "/api/docs/")}
    :body    ""})

  ([request respond raise]
   (try
     (respond (redirect-handler request))
     (catch Throwable e
       (raise e)))))

(defn make-routes
  "/api/docs routes. Takes the [[metabase.api-routes.core/routes]] handler and returns a Ring handler with the signature

    (handler request respond raise)"
  [root-handler]
  ;; Built once, outside the route: Compojure evaluates a route's body on every request, and the handler holds the
  ;; spec cache.
  (let [openapi-json (json-handler root-handler)]
    (open-api/handler-with-open-api-spec
     (handlers/routes
      (GET "/" [] #'index-handler)
      (GET "/openapi.json" [] openapi-json)
      #'redirect-handler)
     ;; don't generate a spec for these routes
     (fn [_prefix]
       nil))))
