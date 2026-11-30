(ns metabase.api.docs-test
  (:require
   [clojure.test :refer :all]
   [metabase.api.docs :as api.docs]
   [metabase.api.open-api :as open-api]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :web-server))

(defn- run-requests
  "Send one request per entry of `build-throws` to a fresh `openapi.json` handler.
  Entry `i` says whether a build during request `i` throws.
  Returns the number of builds and each request's response, or `:threw` for a request that threw."
  [cache? build-throws]
  (let [calls   (atom 0)
        fail?   (atom false)
        handler (#'api.docs/json-handler ::root-handler)]
    (mt/with-dynamic-fn-redefs [open-api/root-open-api-object (fn [_root-handler]
                                                                (swap! calls inc)
                                                                (when @fail?
                                                                  (throw (ex-info "build failed" {})))
                                                                {:openapi "3.1.0", :paths {}})
                                api.docs/cache-spec?          (constantly cache?)]
      (let [responses (mapv (fn [throws?]
                              (reset! fail? throws?)
                              (try
                                (handler {})
                                (catch clojure.lang.ExceptionInfo _ :threw)))
                            build-throws)]
        {:builds    @calls
         :responses responses}))))

(def ^:private spec-json
  (json/encode {:openapi "3.1.0"
                :paths   {}
                :servers [{:url "", :description "Metabase API"}]}))

(deftest json-handler-builds-the-spec-once-from-a-jar-test
  (let [json-response {:status  200
                       :headers {"Content-Type" "application/json; charset=utf-8"}
                       :body    spec-json}]
    (is (= {:builds    1
            :responses [json-response json-response json-response]}
           (run-requests true [false false false])))))

(deftest json-handler-retries-a-failed-build-test
  (testing "a build that throws is not kept, so the next request builds again, and that result is kept"
    (is (=? {:builds    2
             :responses [:threw {:status 200, :body spec-json} {:status 200, :body spec-json}]}
            (run-requests true [true false false])))))

(deftest json-handler-rebuilds-each-request-in-development-test
  (is (=? {:builds    2
           :responses [{:status 200, :body {:openapi "3.1.0"}} {:status 200, :body {:openapi "3.1.0"}}]}
          (run-requests false [false false]))))

(deftest json-handler-builds-once-for-concurrent-first-requests-test
  (testing "requests that arrive while the first build runs wait for it rather than building again"
    (let [calls   (atom 0)
          started (promise)
          finish  (promise)
          handler (#'api.docs/json-handler ::root-handler)]
      (mt/with-dynamic-fn-redefs [open-api/root-open-api-object (fn [_root-handler]
                                                                  (swap! calls inc)
                                                                  (deliver started true)
                                                                  @finish
                                                                  {:openapi "3.1.0", :paths {}})
                                  api.docs/cache-spec?          (constantly true)]
        (let [first-request (future (handler {}))
              _             (deref started 10000 ::timeout)
              others        (mapv (fn [_] (future (handler {}))) (range 3))]
          ;; Let the other requests reach the cache while the first build is still running.
          (Thread/sleep 200)
          (deliver finish true)
          (is (= {:builds 1
                  :bodies (repeat 4 spec-json)}
                 {:builds @calls
                  :bodies (map (comp :body deref) (cons first-request others))})))))))

(deftest json-handler-builds-the-cached-spec-in-english-test
  (testing "the first caller's locale does not decide the language of the spec every later caller gets"
    (let [locales (atom [])
          handler (#'api.docs/json-handler ::root-handler)]
      (mt/with-dynamic-fn-redefs [open-api/root-open-api-object (fn [_root-handler]
                                                                  (swap! locales conj (i18n/user-locale-string))
                                                                  {:openapi "3.1.0", :paths {}})
                                  api.docs/cache-spec?          (constantly true)]
        (binding [i18n/*user-locale* "es"]
          (handler {}))
        (is (= ["en"] @locales))))))

(deftest openapi-json-serves-the-cached-spec-through-the-middleware-test
  (testing "the cached JSON text goes through the server's middleware unchanged, and later requests reuse it"
    (let [calls (atom 0)]
      ;; The mock client handles each request on a `future`, which sees these redefinitions.
      (mt/with-dynamic-fn-redefs [open-api/root-open-api-object (fn [_root-handler]
                                                                  (swap! calls inc)
                                                                  {:openapi "3.1.0", :paths {}})
                                  api.docs/cache-spec?          (constantly true)]
        (let [responses (doall (repeatedly 2 #(mt/client-full-response :get 200 "docs/openapi.json")))]
          (is (=? {:builds    1
                   :responses [{:headers {"Content-Type" #"application/json.*"}
                                :body    {:openapi "3.1.0", :paths {}}}
                               {:body {:openapi "3.1.0", :paths {}}}]}
                  {:builds    @calls
                   :responses responses})))))))
