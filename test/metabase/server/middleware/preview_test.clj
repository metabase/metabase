(ns metabase.server.middleware.preview-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-routes.core :as api-routes]
   [metabase.api.open-api :as open-api]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.server.middleware.preview :as mw.preview]
   [metabase.server.middleware.session :as mw.session]
   [metabase.session.test-util :as session.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(defn- normalize
  "A route with its parameter names removed, whether written `{name}` as OpenAPI does or `:name` as `clout` does, so
  renaming a parameter changes nothing."
  [route]
  (str/replace route #"\{[^}]*\}|:[^/]+" "{}"))

(defn- api-post-routes
  "Every POST route of the API, as the `paths` keys of its OpenAPI spec. The test-only `/api/testing` routes and the
  `/api/dev` routes exist only when their servers are on, and a preview refuses them as it refuses any unlisted POST."
  []
  (->> (:paths (open-api/root-open-api-object #'api-routes/routes))
       (into #{} (keep (fn [[route methods]]
                         (let [route (name route)]
                           (when (and (contains? methods :post)
                                      (not (str/starts-with? route "/api/testing/"))
                                      (not (str/starts-with? route "/api/dev/")))
                             (normalize route))))))))

;;; ------------------------------------------------- the middleware ---------------------------------------------------

(defn- handle
  "The outcome of `request` through the middleware: `:passed`, or the ex-data of the refusal."
  [request]
  (let [outcome (atom nil)]
    ((mw.preview/refuse-unless-reading (fn [_request _respond _raise] (reset! outcome :passed)))
     request identity #(reset! outcome (ex-data %)))
    @outcome))

(defn- preview-request
  [method uri]
  {:request-method method, :uri uri, :previewing-admin-id 2})

(def ^:private read-only-refusal
  {:status-code 403, :error-code "preview-read-only"})

(deftest every-post-route-that-passes-is-listed-test
  (let [reading     (into #{} (map normalize) mw.preview/reading-post-routes)
        post-routes (api-post-routes)]
    (testing "a POST route that passes the middleware is on the reading list, not let through by a wildcard of it"
      (is (= #{} (into (sorted-set)
                       (filter #(and (not (contains? reading %))
                                     (= :passed (handle (preview-request :post (str/replace % "{}" "1"))))))
                       post-routes))))
    (when config/ee-available?
      (testing "a listed route that no longer exists comes off the list"
        (is (= #{} (set/difference reading post-routes)))))))

(deftest ^:parallel request-without-a-preview-passes-test
  (testing "guard: a write that isn't a preview's passes untouched"
    (is (= :passed (handle {:request-method :post, :uri "/api/card"})))))

(deftest ^:parallel preview-reads-pass-test
  (is (= :passed (handle (preview-request :get "/api/card/1")))))

(deftest ^:parallel preview-reads-outside-the-api-are-refused-test
  (doseq [[description method uri] [["a Slack Connect start"          :get     "/auth/sso/slack-connect"]
                                    ["a Slack Connect callback"       :get     "/auth/sso/slack-connect/callback"]
                                    ["a HEAD outside the API"         :head    "/auth/sso"]]]
    (testing description
      (is (= read-only-refusal (handle (preview-request method uri)))))))

(deftest ^:parallel preview-writes-are-refused-test
  (doseq [[description method uri] [["a POST that isn't listed"                   :post   "/api/card"]
                                    ["a writing method other than POST"           :put    "/api/card/1"]
                                    ["a writing method on a listed reading route" :delete "/api/dataset"]]]
    (testing description
      (is (= read-only-refusal (handle (preview-request method uri)))))))

(deftest ^:parallel preview-reading-posts-pass-test
  (doseq [[description uri] [["a literal route"                        "/api/dataset"]
                             ["a route with parameters"                "/api/card/1/query/csv"]
                             ["a literal route with a trailing slash"  "/api/dataset/"]]]
    (testing description
      (is (= :passed (handle (preview-request :post uri)))))))

(deftest ^:parallel preview-post-longer-than-a-reading-route-is-refused-test
  (is (= read-only-refusal (handle (preview-request :post "/api/card/1/query/csv/extra")))))

;;; ---------------------------------------------------- end to end ----------------------------------------------------

(defn- request-options
  [token]
  {:request-options {:headers {@#'mw.session/preview-token-header token}}})

(deftest preview-requests-through-the-handler-test
  (when config/ee-available?
    (session.tu/do-with-preview!
     (fn [{:keys [token]}]
       (let [options (request-options token)]
         (testing "a read passes: GET runs as the previewed person"
           (is (= "rasta@metabase.com"
                  (:email (client/client :get 200 "user/current" options)))))
         (testing "a reading POST passes and runs the query"
           (let [mp    (mt/metadata-provider)
                 query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                           (lib/limit 1))]
             (is (= 1 (:row_count (client/client :post 202 "dataset" options (dissoc query :lib/metadata)))))))
         (testing "a GET outside the API is a 403 and links no Slack account to the previewed person"
           (let [identities-before (t2/count :model/AuthIdentity)]
             (binding [client/*url-prefix* ""]
               (doseq [path ["auth/sso/slack-connect" "auth/sso/slack-connect/callback"]]
                 (is (= "preview-read-only"
                        (:error-code (client/client :get 403 path options))))))
             (is (= identities-before (t2/count :model/AuthIdentity)))))
         (testing "a write is a 403, and nothing is saved"
           (let [cards-before (t2/count :model/Card)]
             (is (= "preview-read-only"
                    (:error-code (client/client :post 403 "card" options {}))))
             (is (= cards-before (t2/count :model/Card))))))))))
