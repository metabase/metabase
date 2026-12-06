(ns metabase-enterprise.http-request.send-test
  (:require
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase-enterprise.http-request.send :as send]
   [metabase-enterprise.http-request.test-util :refer [do-with-server]]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [ring.core.protocols :as ring.protocols])
  (:import
   (java.io IOException OutputStream)
   (java.net InetAddress InetSocketAddress Proxy Proxy$Type ProxySelector)
   (java.nio.charset StandardCharsets)
   (org.apache.http.conn DnsResolver)))

(set! *warn-on-reflection* true)

(defn- request
  "A rendered GET request to `url`, as [[metabase-enterprise.http-request.render/render-request]] returns one, with `overrides`."
  ([url]
   (request url nil))
  ([url overrides]
   (merge {:method       :get
           :url          url
           :headers      {}
           :body-bytes   nil
           :content-type nil
           :secret-names #{}
           :env-names    #{}}
          overrides)))

(defn- body-string [{:keys [^bytes body-bytes]}]
  (String. body-bytes StandardCharsets/UTF_8))

(defn- elapsed-ms
  "The milliseconds `thunk` takes, and what it returns, as `[ms result]`."
  [thunk]
  (let [start  (System/nanoTime)
        result (thunk)]
    [(/ (- (System/nanoTime) start) 1e6) result]))

(defn- streamed-body
  "A response body that writes `chunk` and flushes it every `interval-ms` until the client goes away, or 30 s pass."
  [^bytes chunk interval-ms]
  (reify ring.protocols/StreamableResponseBody
    (write-body-to-stream [_ _ out]
      (let [deadline (u/deadline-in 30000)]
        (try
          (while (not (u/deadline-passed? deadline))
            (.write ^OutputStream out chunk)
            (.flush ^OutputStream out)
            (when (pos? interval-ms)
              (Thread/sleep (long interval-ms))))
          (catch IOException _)
          (finally
            (try (.close ^OutputStream out) (catch IOException _))))))))

(defn- do-with-reachable-server!
  "[[do-with-server]], under a network policy that lets the request reach the local server."
  [handler f]
  (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
    (do-with-server handler f)))

(deftest policy-refuses-localhost-test
  (do-with-server
   (constantly {:status 200 :body "ok"})
   (fn [url requests]
     (let [url (str url "/x")]
       (testing "external-only refuses a loopback host"
         (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "external-only"]
           (is (=? {:status-code 400 :error-code "host-not-allowed" :message #"The host 127\.0\.0\.1 is on a network .*"}
                   (thrown (partial send/send! (request url) {:timeout-ms 5000}))))
           (is (empty? @requests))))
       (testing "allow-all sends it"
         (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
           (let [response (send/send! (request url) {:timeout-ms 5000})]
             (is (=? {:status 200 :truncated? false} response))
             (is (= "ok" (body-string response))))))
       (testing "a URL that isn't http or https with a host is refused under every policy"
         (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
           (doseq [url ["ftp://127.0.0.1/x" "http:///x" "not a url"]]
             (is (=? {:status-code 400 :error-code "host-not-allowed"}
                     (thrown (partial send/send! (request url) {:timeout-ms 5000})))
                 url))))))))

(defn- proxy-selector
  "A `ProxySelector` that answers `proxies` for every URI, the way a JVM configured with `-Dhttps.proxyHost` does."
  ^ProxySelector [proxies]
  (proxy [ProxySelector] []
    (select [_uri] proxies)
    (connectFailed [_uri _sa _ioe] nil)))

(deftest policy-behind-jvm-proxy-test
  (testing (str "behind a JVM proxy a resolver only ever sees the proxy, so the target host is checked before the "
                "request is sent")
    (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "external-only"]
      (binding [u.http/*proxy-selector* (proxy-selector [(Proxy. Proxy$Type/HTTP (InetSocketAddress. "10.0.0.9" 3128))])]
        (is (=? {:status-code 400 :error-code "host-not-allowed"}
                (thrown (partial send/send! (request "http://127.0.0.1:1/x") {:timeout-ms 5000}))))))))

(defn- origin-binding-outcome!
  "Send a request to `url` that uses the secret `token`, bound to `allowed-hosts`, under external-only with every host
  resolving to loopback, so nothing leaves this machine. Returns `:passed` when the origin binding let the request
  through to the policy resolver, else the error code."
  [url allowed-hosts]
  (let [resolved (atom [])]
    (binding [u.http/*system-dns-resolver* (reify DnsResolver
                                             (resolve [_ host]
                                               (swap! resolved conj host)
                                               (into-array InetAddress [(InetAddress/getLoopbackAddress)])))]
      (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "external-only"]
        (let [{:keys [error-code]} (thrown (partial send/send!
                                                    (request url {:headers      {"Authorization" "Bearer s3cr3t"}
                                                                  :secret-names #{"token"}})
                                                    {:timeout-ms 5000
                                                     :secrets    {"token" {:value         "s3cr3t"
                                                                           :allowed_hosts allowed-hosts}}}))]
          (if (and (= "host-not-allowed" error-code) (seq @resolved))
            :passed
            error-code))))))

(deftest ^:parallel allowed-origin-test
  (testing "an allowed entry that passes the origin pattern but doesn't parse matches nothing, an unparsable URL included"
    (is (nil? (send/origin "https://a[b")))
    (is (false? (send/allowed-origin? (send/origin "https://a[b/x") ["https://a[b"])))
    (is (false? (send/allowed-origin? (send/origin "https://crm.acme.com/x") ["https://a[b"]))))
  (testing "a trailing dot is another host"
    (is (false? (send/allowed-origin? (send/origin "https://crm.acme.com./x") ["https://crm.acme.com"])))))

(deftest secret-origin-binding-test
  (testing "a secret goes only to its origins, compared as parsed origins"
    (doseq [[url allowed-hosts expected]
            [["https://api.github.com/repos"          ["https://api.github.com"]     :passed]
             ["https://API.GitHub.com/repos"          ["https://api.github.com"]     :passed]
             ["https://api.github.com:443/repos"      ["https://api.github.com"]     :passed]
             ["https://api.github.com/repos"          ["https://api.github.com:443"] :passed]
             ["http://api.github.com:80/repos"        ["http://api.github.com"]      :passed]
             ["https://api.github.com/repos"          ["https://other.example" "https://api.github.com"] :passed]
             ["https://evil.example/repos"            ["https://api.github.com"]     "not-configured"]
             ["https://api.github.com:8443/repos"     ["https://api.github.com"]     "not-configured"]
             ["http://api.github.com/repos"           ["https://api.github.com"]     "not-configured"]
             ["https://api.github.com.evil.com/repos" ["https://api.github.com"]     "not-configured"]
             ["https://evil.com/api.github.com"       ["https://api.github.com"]     "not-configured"]
             ["https://api.github.com@evil.com/repos" ["https://api.github.com"]     "not-configured"]
             ["https://github.com/repos"              ["https://api.github.com"]     "not-configured"]
             ["https://api.github.com/repos"          ["https://api.github.com:443/x"] "not-configured"]]]
      (testing [url allowed-hosts]
        (is (= expected (origin-binding-outcome! url allowed-hosts))))))
  (testing "a host with an underscore, as a Docker service name has, is an origin like any other"
    (is (= :passed (origin-binding-outcome! "http://crm_backend:4600/deals" ["http://crm_backend:4600"])))
    (is (= "not-configured" (origin-binding-outcome! "http://crm_backend:4601/deals" ["http://crm_backend:4600"]))))
  (testing "a secret the request uses that isn't among the secrets given is not configured"
    (is (=? {:status-code 400 :error-code "not-configured" :message "{{secrets.token}} is not set."}
            (thrown (partial send/send! (request "https://api.github.com/x" {:secret-names #{"token"}})
                             {:timeout-ms 5000})))))
  (testing "the check before sending returns the origin it checked"
    (is (= ["https" "api.github.com" 443]
           (send/check-secret-origins (request "https://API.github.com/x" {:secret-names #{"token"}})
                                      {"token" {:value "s3cr3t" :allowed_hosts ["https://api.github.com"]}})))))

(deftest messages-mask-secrets-test
  (testing "no error message names a secret's value, nor does the log"
    (mt/with-log-messages-for-level [messages [metabase-enterprise.http-request.send :info]]
      (let [secrets {"host" {:value "127.0.0.1" :allowed_hosts ["https://api.github.com"]}}]
        (testing "not-configured"
          (let [{:keys [error-code message]} (thrown (partial send/send!
                                                              (request "http://127.0.0.1:1/x" {:secret-names #{"host"}})
                                                              {:timeout-ms 5000 :secrets secrets}))]
            (is (= "not-configured" error-code))
            (is (not (str/includes? message "127.0.0.1")))
            (is (str/includes? message "***"))))
        (testing "host-not-allowed"
          (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "external-only"]
            (let [{:keys [error-code message]} (thrown (partial send/send! (request "http://127.0.0.1:1/x")
                                                                {:timeout-ms 5000 :secrets secrets}))]
              (is (= "host-not-allowed" error-code))
              (is (not (str/includes? message "127.0.0.1")))))))
      (is (seq (messages)))
      (is (not-any? #(str/includes? (:message %) "127.0.0.1") (messages))))))

(deftest sends-request-test
  (do-with-reachable-server!
   (constantly {:status 201 :headers {"Content-Type" "application/json" "X-Upstream" "u"} :body "{\"id\":7}"})
   (fn [url requests]
     (let [response (send/send! (request (str url "/deals?source=metabase")
                                         {:method       :post
                                          :headers      {"Authorization" "Bearer t" "X-Deal" "42"}
                                          :body-bytes   (.getBytes "{\"deal\":42}" StandardCharsets/UTF_8)
                                          :content-type "application/json"})
                                {:timeout-ms 5000 :identity-header "signed.jwt.value"})]
       (testing "the response is returned raw"
         (is (=? {:status     201
                  :headers    {"content-type" "application/json" "x-upstream" "u"}
                  :truncated? false}
                 response))
         (is (= "{\"id\":7}" (body-string response))))
       (testing "the upstream got the method, URL, headers, content type, body and identity header"
         (is (=? {:request-method :post
                  :uri            "/deals"
                  :query-string   "source=metabase"
                  :headers        {"authorization"       "Bearer t"
                                   "x-deal"              "42"
                                   "content-type"        "application/json"
                                   "x-metabase-identity" "signed.jwt.value"}
                  :body           "{\"deal\":42}"}
                 (first @requests))))))))

(deftest sender-owns-host-and-identity-headers-test
  (testing (str "the template can't set the Host header, which would point a secret bound to the URL's origin at "
                "another site on the same server, nor the identity header, which only the signer sets")
    (do-with-reachable-server!
     (constantly {:status 200 :body "ok"})
     (fn [url requests]
       (let [authority (subs url (count "http://"))
             headers   {"host" "evil.example" "X-METABASE-IDENTITY" "forged"}]
         (send/send! (request (str url "/x") {:headers headers}) {:timeout-ms 5000})
         (send/send! (request (str url "/x") {:headers headers}) {:timeout-ms 5000 :identity-header "signed"})
         (let [[without-identity with-identity] (map :headers @requests)]
           (is (= authority (get without-identity "host")))
           (is (not (contains? without-identity "x-metabase-identity")))
           (is (= authority (get with-identity "host")))
           (is (= "signed" (get with-identity "x-metabase-identity")))))))))

(deftest sender-owns-body-length-test
  (testing "a template's Content-Length or Transfer-Encoding header doesn't fail the call: the client works them out"
    (do-with-reachable-server!
     (constantly {:status 200 :body "ok"})
     (fn [url requests]
       (is (=? {:status 200}
               (send/send! (request (str url "/x") {:method       :post
                                                    :headers      {"Content-Length" "999" "Transfer-Encoding" "chunked"}
                                                    :body-bytes   (.getBytes "{\"deal\":42}" StandardCharsets/UTF_8)
                                                    :content-type "application/json"})
                           {:timeout-ms 5000})))
       (is (=? {:headers {"content-length" "11"} :body "{\"deal\":42}"} (first @requests)))))))

(deftest jvm-error-propagates-test
  (testing "an error of the JVM while sending isn't reported as the service being unavailable"
    (with-redefs [http/request (fn [_] (throw (AssertionError. "boom")))]
      (is (thrown-with-msg? AssertionError #"boom"
                            (send/send! (request "https://api.example.com/x") {:timeout-ms 5000}))))))

(deftest no-redirect-test
  (do-with-reachable-server!
   (fn [{:keys [uri]}]
     (if (= "/redirect" uri)
       {:status 302 :headers {"Location" "/ok"} :body ""}
       {:status 200 :body "ok"}))
   (fn [url requests]
     (is (=? {:status 302 :headers {"location" "/ok"}}
             (send/send! (request (str url "/redirect")) {:timeout-ms 5000})))
     (is (= ["/redirect"] (map :uri @requests))))))

(deftest cap-test
  (let [cap 1048576]
    (do-with-reachable-server!
     (fn [{:keys [uri]}]
       (case uri
         "/2mb"     {:status 200 :body (java.io.ByteArrayInputStream. (byte-array (* 2 cap) (byte 120)))}
         "/1mb"     {:status 200 :body (java.io.ByteArrayInputStream. (byte-array cap (byte 120)))}
         ;; a declared length, as closing the stream of a length-delimited body reads the rest of it
         "/endless" {:status  200
                     :headers {"Content-Length" (str (* 100 1024 1024 1024))}
                     :body    (streamed-body (byte-array 65536 (byte 120)) 0)}
         "/empty"   {:status 204}))
     (fn [url _]
       (testing "a 2 MB body is cut at 1 MB"
         (let [{:keys [^bytes body-bytes] :as response} (send/send! (request (str url "/2mb")) {:timeout-ms 5000})]
           (is (true? (:truncated? response)))
           (is (= cap (alength body-bytes)))))
       (testing "a body of exactly 1 MB is whole"
         (let [{:keys [^bytes body-bytes] :as response} (send/send! (request (str url "/1mb")) {:timeout-ms 5000})]
           (is (false? (:truncated? response)))
           (is (= cap (alength body-bytes)))))
       (testing "the rest of an endless body is never read, so it ends well within the deadline"
         (let [[ms {:keys [^bytes body-bytes] :as response}]
               (elapsed-ms #(send/send! (request (str url "/endless")) {:timeout-ms 5000}))]
           (is (true? (:truncated? response)))
           (is (= cap (alength body-bytes)))
           (is (< ms 4000))))
       (testing "a response without a body has empty body bytes"
         (let [{:keys [^bytes body-bytes] :as response} (send/send! (request (str url "/empty")) {:timeout-ms 5000})]
           (is (=? {:status 204 :truncated? false} response))
           (is (zero? (alength body-bytes)))))))))

(deftest deadline-test
  (testing "the total deadline, from before connecting to the last byte read, gives a 504 with its seconds"
    (doseq [[description handler timeout-ms message min-ms max-ms]
            [["for an upstream that answers late"
              (fn [_] (Thread/sleep 2000) {:status 200 :body "late"})
              500 "The request timed out after 0.5 s." 0 1500]
             ["for an upstream that sends a byte every 200 ms, each read well under any socket timeout"
              (constantly {:status 200 :body (streamed-body (byte-array [(byte 120)]) 200)})
              1000 "The request timed out after 1 s." 950 1500]]]
      (testing description
        (do-with-reachable-server!
         handler
         (fn [url _]
           (let [[ms error] (elapsed-ms #(thrown (partial send/send! (request (str url "/x"))
                                                          {:timeout-ms timeout-ms})))]
             (is (=? {:status-code 504 :error-code "upstream-timeout" :message message} error))
             (is (<= min-ms ms max-ms)))))))))

(deftest upstream-unavailable-test
  (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
    (let [closed-url (do-with-server (constantly {:status 200}) (fn [url _] url))]
      (is (=? {:status-code 502 :error-code "upstream-unavailable"}
              (thrown (partial send/send! (request (str closed-url "/x")) {:timeout-ms 5000})))))))
