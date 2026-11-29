(ns metabase.api.docs-test
  (:require
   [clojure.test :refer :all]
   [metabase.api.docs :as api.docs]
   [metabase.api.open-api :as open-api]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]))

(use-fixtures :once (fixtures/initialize :web-server))

(defn- run-requests
  "Send one request per entry of `builds` to a fresh `openapi.json` handler. Entry `i` says whether a build during
  request `i` throws. Returns the number of builds and each request's response, or `:threw` for a request that threw."
  [cache? builds]
  (let [calls   (atom 0)
        fail?   (atom false)
        handler (#'api.docs/json-handler ::root-handler)]
    (mt/with-dynamic-fn-redefs [open-api/root-open-api-object (fn [_root-handler]
                                                                (swap! calls inc)
                                                                (when @fail?
                                                                  (throw (ex-info "build failed" {})))
                                                                {:openapi "3.1.0" :paths {}})
                                api.docs/cache-spec?          (constantly cache?)]
      (let [responses (mapv (fn [throws?]
                              (reset! fail? throws?)
                              (try
                                (handler {})
                                (catch clojure.lang.ExceptionInfo _ :threw)))
                            builds)]
        {:builds    @calls
         :responses responses}))))

(def ^:private spec-json
  (json/encode {:openapi "3.1.0"
                :paths   {}
                :servers [{:url "" :description "Metabase API"}]}))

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
             :responses [:threw {:status 200 :body spec-json} {:status 200 :body spec-json}]}
            (run-requests true [true false false])))))

(deftest json-handler-rebuilds-each-request-in-development-test
  (is (=? {:builds    2
           :responses [{:status 200 :body {:openapi "3.1.0"}} {:status 200 :body {:openapi "3.1.0"}}]}
          (run-requests false [false false]))))

(deftest openapi-json-serves-the-cached-spec-over-http-test
  (testing "the cached JSON text goes through the server's middleware unchanged, with a JSON content type"
    (mt/with-dynamic-fn-redefs [api.docs/cache-spec? (constantly true)]
      (is (=? {:status  200
               :headers {"Content-Type" #"application/json.*"}
               :body    {:openapi "3.1.0"
                         :paths   map?}}
              (-> (mt/client-real-response :get 200 "docs/openapi.json")
                  (update :body #(cond-> % (string? %) json/decode+kw))))))))
