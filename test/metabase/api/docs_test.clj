(ns metabase.api.docs-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase.api.docs :as api.docs]
   [metabase.api.docs.regenerate :as docs.regenerate]
   [metabase.api.open-api :as open-api]
   [metabase.api.util.handlers :as handlers]
   [metabase.mcp.http-handler :as mcp.http-handler]
   [metabase.server.core :as server]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

;; The server's routes answer 503 until the web server's initialization marks Metabase as ready.
(use-fixtures :once (fixtures/initialize :web-server))

(def ^:private mock-spec
  {:openapi "3.1.0", :paths {}})

(defn- do-with-mock-spec
  "Call `thunk` with spec building replaced by `build`, a no-argument fn whose result is ignored, and with
  [[api.docs/cache-spec?]] returning `cache?`.
  The stubbed `root-open-api-object` returns [[mock-spec]] unless `build` throws.
  The spec file is never read, so `MB_ENABLE_OPENAPI_AUTO_REGEN` does not change the result.
  Build the handler inside `thunk`, since the handler reads [[api.docs/cache-spec?]] when it is built."
  [cache? build thunk]
  (mt/with-dynamic-fn-redefs [open-api/root-open-api-object        (fn [_root-handler]
                                                                     (build)
                                                                     mock-spec)
                              api.docs/cache-spec?                 (constantly cache?)
                              api.docs/read-openapi-spec-from-file (constantly nil)]
    (thunk)))

(defn- decode-body
  "Decode `response`'s body when it is JSON text."
  [response]
  (cond-> response
    (string? (:body response)) (update :body json/decode+kw)))

(defn- run-requests
  "Send one request per entry of `build-throws` to a fresh `openapi.json` handler.
  Entry `i` says whether a build during request `i` throws.
  Returns the number of builds and each request's response, with a JSON text body decoded, or `:threw` for a
  request that threw."
  [cache? build-throws]
  (let [calls (atom 0)
        fail? (atom false)]
    (do-with-mock-spec
     cache?
     (fn []
       (swap! calls inc)
       (when @fail?
         (throw (ex-info "build failed" {}))))
     (fn []
       (let [handler   (#'api.docs/json-handler ::root-handler)
             responses (mapv (fn [throws?]
                               (reset! fail? throws?)
                               (try
                                 (decode-body (handler {}))
                                 (catch clojure.lang.ExceptionInfo _ :threw)))
                             build-throws)]
         {:builds    @calls
          :responses responses})))))

(deftest ^:parallel json-handler-rethrows-a-recent-failed-build-test
  (testing "until the retry interval passes, requests after a failed build rethrow its failure without building"
    (mt/with-dynamic-fn-redefs [api.docs/retry-failed-build? (constantly false)]
      (is (= {:builds    1
              :responses [:threw :threw :threw]}
             (run-requests true [true false false]))))))

(deftest ^:parallel json-handler-names-the-earlier-failure-as-the-cause-test
  (testing "a request in the retry interval throws a new exception caused by the failed build"
    (mt/with-dynamic-fn-redefs [api.docs/retry-failed-build? (constantly false)]
      (let [failure (ex-info "build failed" {})
            thrown  (fn [handler]
                      (try (handler {}) nil (catch Throwable e e)))]
        (do-with-mock-spec
         true
         #(throw failure)
         (fn []
           (let [handler (#'api.docs/json-handler ::root-handler)
                 first-e (thrown handler)
                 later-e (thrown handler)]
             (is (=? {:first-is-the-failure? true
                      :cause-is-the-failure? true
                      :later-message         #"(?s).*failed less than 60 seconds ago.*"}
                     {:first-is-the-failure? (identical? failure first-e)
                      :cause-is-the-failure? (identical? failure (ex-cause later-e))
                      :later-message         (ex-message later-e)})))))))))

(deftest ^:parallel build-once-keeps-a-nil-result-test
  (testing "a build that returns nil is not run again"
    (let [calls (atom 0)
          f     (#'api.docs/build-once #(do (swap! calls inc) nil))]
      (is (= {:results [nil nil], :calls 1}
             {:results [(f) (f)], :calls @calls})))))

(deftest ^:parallel json-handler-retries-a-failed-build-after-the-interval-test
  (testing "once the retry interval has passed, the next request builds again, and that result is kept"
    (mt/with-dynamic-fn-redefs [api.docs/retry-failed-build? (constantly true)]
      (is (=? {:builds    2
               :responses [:threw {:status 200, :body mock-spec} {:status 200, :body mock-spec}]}
              (run-requests true [true false false]))))))

(deftest ^:parallel retry-failed-build?-test
  (testing "a failed build is retried once the retry interval has passed"
    (let [interval    @#'api.docs/failed-build-retry-ms
          retry-after (fn [elapsed-ms]
                        (mt/with-dynamic-fn-redefs [u/since-ms (constantly elapsed-ms)]
                          (#'api.docs/retry-failed-build? (u/start-timer))))]
      (is (= [false false true]
             (mapv retry-after [0 (dec interval) interval]))))))

(deftest ^:parallel json-handler-rebuilds-each-request-from-source-test
  (is (=? {:builds    2
           :responses [{:status 200, :body mock-spec} {:status 200, :body mock-spec}]}
          (run-requests false [false false]))))

(defn- await-blocked
  "Wait until `threads`, an atom, holds `n` threads that are all `BLOCKED`, for at most `timeout-ms`.
  Returns whether they were."
  [threads n timeout-ms]
  (boolean
   (u/poll {:thunk       (fn []
                           (let [ts @threads]
                             (and (= n (count ts))
                                  (every? #(= Thread$State/BLOCKED (.getState ^Thread %)) ts))))
            :done?       true?
            :timeout-ms  timeout-ms
            :interval-ms 5})))

(deftest ^:parallel json-handler-builds-once-for-concurrent-first-requests-test
  (testing "requests that arrive while the first build runs wait for it rather than building again"
    (let [calls   (atom 0)
          started (promise)
          finish  (promise)
          threads (atom [])]
      (do-with-mock-spec
       true
       (fn []
         (swap! calls inc)
         (deliver started true)
         (deref finish 10000 ::timeout))
       (fn []
         (let [handler       (#'api.docs/json-handler ::root-handler)
               first-request (future (handler {}))
               started?      (deref started 10000 ::timeout)
               others        (mapv (fn [_]
                                     (future
                                       (swap! threads conj (Thread/currentThread))
                                       (handler {})))
                                   (range 3))
               ;; The other requests must be waiting on the first build, not finding the cache already full.
               waited?       (await-blocked threads 3 10000)]
           (deliver finish true)
           ;; Every request finishes before the build count is read, so a waiting request that built again counts.
           (let [bodies (mapv #(:body (decode-body (deref % 10000 ::timeout))) (cons first-request others))]
             (is (=? {:started? true
                      :waited?  true
                      :builds   1
                      :bodies   (repeat 4 mock-spec)}
                     {:started? started?
                      :waited?  waited?
                      :builds   @calls
                      :bodies   bodies})))))))))

(deftest ^:parallel json-handler-builds-the-cached-spec-in-english-test
  (testing "the first caller's locale does not decide the language of the spec every later caller gets"
    (let [locales (atom [])]
      (do-with-mock-spec
       true
       #(swap! locales conj (i18n/user-locale-string))
       (fn []
         (binding [i18n/*user-locale* "es"]
           ((#'api.docs/json-handler ::root-handler) {}))
         (is (= ["en"] @locales)))))))

(defn- server-handler
  "The server's handler and middleware, around a fresh `/api/docs` route whose cache starts empty."
  []
  (let [no-routes (fn [_request respond _raise] (respond nil))]
    (server/make-handler (server/make-routes {:api        (handlers/route-map-handler
                                                           {"/docs" (api.docs/make-routes ::root-handler)})
                                              :auth       no-routes
                                              :oauth      no-routes
                                              :well-known no-routes})
                         #'mcp.http-handler/options)))

(defn- get-openapi-json
  "Send `GET /api/docs/openapi.json` to `handler` and return the response, with its body decoded."
  [handler]
  (let [response (promise)]
    (handler {:request-method :get
              :uri            "/api/docs/openapi.json"
              :headers        {}
              :remote-addr    "127.0.0.1"}
             #(deliver response %)
             #(deliver response %))
    (let [result (deref response 10000 ::timeout)]
      (cond-> result
        (map? result) (update :body #(json/decode+kw (if (string? %) % (slurp %))))))))

(deftest openapi-json-through-the-middleware-test
  (doseq [{:keys [label cache? builds content-type]}
          [{:label        "from a jar, the cached JSON text is served, and later requests reuse it"
            :cache?       true
            :builds       1
            :content-type "application/json; charset=utf-8"}
           {:label        "from source, the spec map each request builds goes out as JSON"
            :cache?       false
            :builds       2
            :content-type #"application/json.*"}]]
    (testing label
      (let [calls (atom 0)]
        (do-with-mock-spec
         cache?
         #(swap! calls inc)
         (fn []
           (let [handler   (server-handler)
                 responses (doall (repeatedly 2 #(get-openapi-json handler)))]
             (is (=? {:builds    builds
                      :responses [{:status  200
                                   :headers {"Content-Type" content-type}
                                   :body    mock-spec}
                                  {:status 200
                                   :body   mock-spec}]}
                     {:builds    @calls
                      :responses responses})))))))))

(deftest write-openapi-spec-to-file-propagates-errors-test
  (mt/with-temp-dir [directory "openapi-output"]
    (mt/with-dynamic-fn-redefs [docs.regenerate/openapi-spec (constantly {})]
      (is (thrown? java.io.IOException
                   (docs.regenerate/write-openapi-spec-to-file! identity directory))))))

(deftest failed-regeneration-preserves-last-spec-test
  (mt/with-temp-dir [directory "openapi-output"]
    (let [file (io/file directory "openapi.json")]
      (spit file "previous spec")
      (mt/with-dynamic-fn-redefs [docs.regenerate/openapi-spec (fn [_] (throw (ex-info "Invalid schema" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid schema"
                              (docs.regenerate/write-openapi-spec-to-file! identity file)))
        (is (= "previous spec" (slurp file)))))))

(deftest ^:parallel preserve-input-paths-and-components-test
  (let [spec {:paths      {"/api/dev" {} "/api/testing/restore/{name}" {} "/api/item" {}}
              :components {:schemas {"Unused" {:type "string"}}}}]
    (mt/with-dynamic-fn-redefs [open-api/root-open-api-object (constantly spec)]
      (is (= (assoc spec :servers [{:url "" :description "Metabase API"}])
             (docs.regenerate/openapi-spec identity))))))

(deftest retry-queued-generation-after-failure-test
  (let [started (promise)
        resume  (promise)
        retried (promise)
        calls   (atom 0)]
    (mt/with-dynamic-fn-redefs [docs.regenerate/write-openapi-spec-to-file!
                                (fn [_]
                                  (if (= 1 (swap! calls inc))
                                    (do
                                      (deliver started true)
                                      (deref resume 5000 nil)
                                      (throw (ex-info "Generation failed" {})))
                                    (deliver retried true)))]
      (let [worker (docs.regenerate/request-spec-regeneration! identity)]
        (try
          (is (true? (deref started 5000 false)))
          (docs.regenerate/request-spec-regeneration! identity)
          (finally
            (deliver resume true)))
        (is (true? (deref retried 5000 false)))
        (is (nil? (deref worker 5000 :timeout)))))))

(defn- get-location
  "Send `GET uri` to `handler` and return the response's `Location` header."
  [handler uri]
  (let [response (promise)]
    (handler {:request-method :get
              :uri            uri
              :headers        {}
              :remote-addr    "127.0.0.1"}
             #(deliver response %)
             #(deliver response %))
    (get-in (deref response 10000 ::timeout) [:headers "Location"])))

(deftest docs-redirect-keeps-site-path-test
  (doseq [[site-url expected] [["http://localhost:3000"          "/api/docs/"]
                               ["http://localhost:3000/metabase" "/metabase/api/docs/"]]]
    (testing site-url
      (mt/with-temporary-setting-values [site-url site-url]
        (is (= expected (get-location (server-handler) "/api/docs")))))))
