(ns metabase.server.streaming-response-test
  (:require
   [clj-http.client :as http]
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [compojure.response]
   [malli.error :as me]
   [metabase.driver :as driver]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.server.protocols :as server.protocols]
   [metabase.server.settings :as server.settings]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.server.streaming-response.thread-pool :as thread-pool]
   [metabase.server.test-util :as server.tu]
   [metabase.test :as mt]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr])
  (:import
   (jakarta.servlet AsyncContext ServletOutputStream)
   (jakarta.servlet.http HttpServletResponse)
   (java.io ByteArrayInputStream ByteArrayOutputStream Closeable EOFException InputStream)
   (java.util.concurrent CountDownLatch Executors Future TimeUnit)
   (java.util.concurrent.atomic AtomicBoolean)
   (java.util.zip GZIPInputStream)
   (org.apache.commons.compress.compressors.gzip GzipCompressorOutputStream)
   (org.apache.commons.lang3.concurrent BasicThreadFactory)))

(set! *warn-on-reflection* true)

(driver/register! ::test-driver)

(def ^:private canceled? (atom false))

(def ^:private thread-pool-size 5)

(defn- do-with-streaming-response-thread-pool! [thunk]
  (let [pool (Executors/newFixedThreadPool thread-pool-size
                                           (.build
                                            (doto (BasicThreadFactory/builder)
                                              (.namingPattern "streaming-response-test-thread-pool-%d")
                                              ;; Daemon threads do not block shutdown of the JVM
                                              (.daemon true))))]
    (mt/with-dynamic-fn-redefs [thread-pool/thread-pool (constantly pool)]
      (try
        (thunk)
        (finally
          (.shutdownNow pool))))))

(defmacro ^:private with-streaming-response-thread-pool! {:style/indent 0} [& body]
  `(do-with-streaming-response-thread-pool! (fn [] ~@body)))

(defmacro ^:private with-test-driver-db! {:style/indent 0} [& body]
  `(mt/with-temp [:model/Database db# {:engine ::test-driver}]
     (mt/with-db db#
       (with-streaming-response-thread-pool!
         ~@body))))

(def ^:private start-execution-chan
  "A core.async channel that will get a message when query execution starts."
  (atom nil))

(defmacro ^:private with-start-execution-chan
  "Runs body with `chan-binding` bound to a core.async promise channel that will get a message once a query execution
  starts running on the streaming response thread pool."
  [[chan-binding] & body]
  `(mt/with-open-channels [chan# (a/promise-chan)]
     (try
       (reset! start-execution-chan chan#)
       (let [~chan-binding chan#]
         ~@body)
       (finally
         (reset! start-execution-chan nil)))))

(defmethod driver/execute-reducible-query ::test-driver
  [_driver {{native-query :query} :native, database-id :database} _context respond]
  (let [{:keys [sleep]} (walk/keywordize-keys native-query)]
    (assert (integer? sleep))
    (assert (integer? database-id))
    (let [futur (future
                  (try
                    (when-let [chan @start-execution-chan]
                      (a/>!! chan ::started))
                    (Thread/sleep (long sleep))
                    (respond {:cols [{:name "Sleep", :base_type :type/Integer}]} [[sleep]])
                    (catch InterruptedException e
                      (reset! canceled? ::interrupted-exception)
                      (throw e))))]
      (when-let [canceled-chan qp.pipeline/*canceled-chan*]
        (a/go
          (when (a/<! canceled-chan)
            (reset! canceled? ::canceled-chan-message)
            (future-cancel futur))))
      (u/deref-with-timeout futur 5000))))

(defmethod driver/connection-properties ::test-driver
  [& _]
  [])

(deftest basic-test
  (testing "Make sure our ::test-driver is working as expected"
    (with-test-driver-db!
      (is (= [[10]]
             (mt/rows
              (mt/user-http-request :lucky
                                    :post 202 "dataset"
                                    {:database (mt/id)
                                     :type "native"
                                     :native {:query {:sleep 10}}})))))))

(deftest truly-async-test
  (testing "StreamingResponses should truly be asynchronous, and not block Jetty threads while waiting for results"
    (with-test-driver-db!
      (let [num-requests (+ thread-pool-size 20)
            remaining (atom num-requests)
            session-token (client/authenticate (mt/user->credentials :lucky))
            url (client/build-url "dataset" nil)
            request (client/build-request-map session-token
                                              {:database (mt/id)
                                               :type "native"
                                               :native {:query {:sleep 2000}}}
                                              nil)]
        (testing (format "%d simultaneous queries" num-requests)
          (dotimes [_ num-requests]
            (future (http/post url request)))
          (Thread/sleep 100)
          (let [timer (u/start-timer)]
            (is (= {:status "ok"} (client/client :get 200 "health")))
            (testing "Health endpoint should complete before the first round of queries completes"
              (is (> @remaining (inc (- num-requests thread-pool-size)))))
            (testing "Health endpoint should complete in under 500ms regardless of how many queries are running"
              (testing "(Usually this is under 100ms but might be a little over if CircleCI is being slow)"
                (let [elapsed-ms (u/since-ms timer)]
                  (is (< elapsed-ms 500)))))))))))

(deftest cancelation-test
  (testing "Make sure canceling a HTTP request ultimately causes the query to be canceled"
    (mt/test-helpers-set-global-values!
      (with-redefs [streaming-response/async-cancellation-poll-interval-ms 50]
        (with-test-driver-db!
          (reset! canceled? false)
          (with-start-execution-chan [start-chan]
            (let [url (client/build-url "dataset" nil)
                  session-token (client/authenticate (mt/user->credentials :lucky))
                  request (client/build-request-map session-token
                                                    {:database (mt/id)
                                                     :type "native"
                                                     :native {:query {:sleep 5000}}}
                                                    nil)
                  futur (http/post url (assoc request :async? true) identity (fn [e] (throw e)))]
              (is (future? futur))
              ;; wait a little while for the query to start running -- this should usually happen fairly quickly
              (mt/wait-for-result start-chan (u/seconds->ms 15))
              (future-cancel futur)
              ;; check every 10ms, up to 1000ms, whether `canceled?` is now `true`
              (is (loop [[wait & more] (repeat 10 100)]
                    (or @canceled?
                        (when wait
                          (Thread/sleep (long wait))
                          (recur more))))))))))))

(deftest canceling-chan-is-working-test
  (let [cnt      (atom 30)
        canceled (atom nil)
        handler  (fn [req respond _raise]
                   (respond
                    (compojure.response/render
                     (streaming-response/streaming-response {:content-type "text/event-stream; charset=utf-8"
                                                             :headers {"Transfer-Encoding" "chunked"}} [os canceled-chan]
                       (try
                         (loop []
                           (if (a/poll! canceled-chan)
                             (reset! canceled :nice)
                             (do
                               (.write os (.getBytes (str "msg-" @cnt)))
                               (.write os (.getBytes "\n"))
                               (.flush os)
                               (swap! cnt dec)
                               (Thread/sleep 10)
                               (when (pos? @cnt)
                                 (recur)))))
                         (catch Exception _e
                           (reset! canceled :not-nice))))
                     req)))]
    (server.tu/with-test-server [url handler]
      (with-redefs [streaming-response/async-cancellation-poll-interval-ms 5]
        (testing "Closing body stops request handler"
          (let [res (server.tu/request url :post "" {:as :stream})]
            (.read ^InputStream (:body res)) ;; start the handler
            ;; NOTE: this is the gist here, calling .close on the body will consume request *completely*
            (.close ^Closeable (:http-client res))
            (u/poll {:thunk       #(deref canceled)
                     :done?       some?
                     :interval-ms 5})
            ;; it's been 29 when I tested this, if it every becomes flaky maybe decrease the number?
            (is (< 20 @cnt) "Stopped writing when channel closed")
            (testing "cancellation is working"
              ;; we're not checking for particular way of cancelling, because cancellation poll interval can conflict
              ;; with Thread/sleep and will make this test flaky
              (is (some? @canceled)))))))))

(deftest abort-on-committed-error-test
  (testing "An error after the response is committed aborts the connection so the client cannot read a complete body"
    (let [handler (fn [req respond _raise]
                    (respond
                     (compojure.response/render
                      (streaming-response/streaming-response {:content-type "text/csv"} [os _canceled-chan]
                        ;; write + flush some bytes so the response commits, then fail mid-stream
                        (.write os (.getBytes "a,b,c\n1,2,3\n" "UTF-8"))
                        (.flush os)
                        (streaming-response/write-error! os {:error "boom"} :csv 500))
                      req)))]
      (server.tu/with-test-server [url handler]
        (let [consume (fn [] (let [res (server.tu/request url :get "" {:as :stream})]
                               [res (slurp (:body res))]))]
          (testing "the response is chunked so a missing terminator is detectable"
            ;; can't read the body cleanly, so just open a request to inspect the headers
            (let [res (server.tu/request url :get "" {:as :stream})]
              (is (= "chunked" (get-in res [:headers "transfer-encoding"])))
              (u/ignore-exceptions (.close ^InputStream (:body res)))))
          (testing "consuming the whole body throws because the stream was aborted without a clean chunk terminator"
            (is (thrown? Exception (consume))))
          (testing "no JSON error blob is appended to the body"
            (is (not (re-find #"boom" (try (second (consume)) (catch Exception _ "")))))))))))

(deftest gzip-encoded-response-is-complete-test
  (testing "A gzip-encoded streaming response is complete when the body returns without closing the stream"
    ;; The body finishes its own gzip stream without closing it, as the serialization export's tar writer does.
    (let [payload (apply str (repeat 20 "0123456789abcdefghij"))
          handler (fn [req respond _raise]
                    (respond
                     (compojure.response/render
                      (streaming-response/streaming-response {:content-type "application/octet-stream"} [os _canceled-chan]
                        (doto (GzipCompressorOutputStream. os)
                          (.write (.getBytes payload "UTF-8"))
                          .finish))
                      req)))
          gunzip  (fn [ba]
                    (when (bytes? ba)
                      (try
                        (.readAllBytes (GZIPInputStream. (ByteArrayInputStream. ^bytes ba)))
                        (catch EOFException _ ::truncated))))]
      (server.tu/with-test-server [url handler]
        (doseq [accept-encoding ["identity" "gzip"]]
          (testing (str "Accept-Encoding: " accept-encoding)
            (let [res  (server.tu/request url :get "" {:as      :byte-array
                                                       :headers {"accept-encoding" accept-encoding}})
                  body (cond-> (:body res)
                         (= "gzip" (get-in res [:headers "content-encoding"])) gunzip)]
              (is (= payload
                     (some-> ^bytes (gunzip body) (String. "UTF-8")))))))))))

(deftest gzip-content-is-not-gzip-encoded-again-test
  (testing "A client that accepts gzip gets gzip content as it was written, not gzip-encoded a second time (#75165)"
    (let [archive (let [os (ByteArrayOutputStream.)]
                    (with-open [gzip (GzipCompressorOutputStream. os)]
                      (.write gzip (.getBytes "0123456789abcdefghij" "UTF-8")))
                    (.toByteArray os))
          handler (fn [content-type]
                    (fn [req respond _raise]
                      (respond
                       (compojure.response/render
                        (streaming-response/streaming-response {:content-type content-type} [os _canceled-chan]
                          (.write os ^bytes archive))
                        req))))]
      (doseq [[content-type content-encoding] [["application/gzip" nil]
                                               ["application/octet-stream" "gzip"]]]
        (testing (str "Content-Type: " content-type)
          (server.tu/with-test-server [url (handler content-type)]
            (let [res  (server.tu/request url :get "" {:as      :byte-array
                                                       :headers {"accept-encoding" "gzip"}})
                  body (cond-> (:body res)
                         content-encoding (-> ByteArrayInputStream. GZIPInputStream. .readAllBytes))]
              (is (= content-encoding
                     (get-in res [:headers "content-encoding"])))
              (is (= (seq archive)
                     (seq body))))))))))

(def ^:private ^:dynamic *number-of-cans* nil)

(deftest ^:parallel preserve-bindings-test
  (testing "Bindings established outside the `streaming-response` should be preserved inside the body"
    (with-open [os (java.io.ByteArrayOutputStream.)]
      (let [streaming-response (binding [*number-of-cans* 2]
                                 (streaming-response/streaming-response nil [os _]
                                   (.write os (.getBytes (format "%s cans" *number-of-cans*) "UTF-8"))))
            complete-promise (promise)]
        (server.protocols/respond streaming-response
                                  {:response (reify HttpServletResponse
                                               (setStatus [_ _])
                                               (setHeader [_ _ _])
                                               (getOutputStream [_]
                                                 (proxy [ServletOutputStream] []
                                                   (write
                                                     ([byytes]
                                                      (.write os ^bytes byytes))
                                                     ([byytes offset length]
                                                      (.write os ^bytes byytes offset length))))))
                                   :async-context (reify AsyncContext
                                                    (addListener [_ _])
                                                    (complete [_]
                                                      (deliver complete-promise true)))})
        (is (true?
             (deref complete-promise 1000 ::timed-out)))
        (is (= "2 cans"
               (String. (.toByteArray os) "UTF-8")))))))

(deftest write-error-uncommitted-response-test
  (testing "write-error! should set status and content type when response is not committed"
    (let [os (ByteArrayOutputStream.)
          status-called (atom nil)
          content-type-called (atom nil)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] false)
                  (setStatus [_ status] (reset! status-called status))
                  (setContentType [_ ct] (reset! content-type-called ct)))]
        (streaming-response/write-error! os {:error "test error"} :api 400))
      (testing "Status should be set to provided status code"
        (is (= 400 @status-called)))
      (testing "Content type should be set to application/json"
        (is (= "application/json" @content-type-called))))))

(deftest write-error-committed-response-test
  (testing "write-error! aborts instead of appending an error blob when the response is already committed"
    (let [os (ByteArrayOutputStream.)
          status-called (atom nil)
          content-type-called (atom nil)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] true)
                  (setStatus [_ status] (reset! status-called status))
                  (setContentType [_ ct] (reset! content-type-called ct)))]
        (streaming-response/write-error! os {:error "test error"} :api 400))
      (testing "Status should not be set when response is committed"
        (is (nil? @status-called)))
      (testing "Content type should not be set when response is committed"
        (is (nil? @content-type-called)))
      (testing "No error blob should be appended to an already-committed stream"
        (is (zero? (.size os)))))))

(deftest write-error-no-response-test
  (testing "write-error! should not attempt to set status when no *response* is bound"
    (let [os (ByteArrayOutputStream.)]
      (binding [streaming-response/*response* nil]
        ;; Should not throw exception when no response is bound
        (is (some? (streaming-response/write-error! os {:error "test error"} :api 500)))))))

(deftest set-status-outside-streaming-context-test
  (testing "Calling set-status! outside a streaming-response context should raise"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Cannot call response control functions outside of a streaming-response context"
         (streaming-response/set-status! 500)))))

(deftest committed?-outside-streaming-context-test
  (testing "Calling committed? outside a streaming-response context should raise"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Cannot call response control functions outside of a streaming-response context"
         (streaming-response/committed?)))))

(deftest write-error-default-status-test
  (testing "write-error! should use default status 500 when no status provided"
    (let [os (ByteArrayOutputStream.)
          status-called (atom nil)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] false)
                  (setStatus [_ status] (reset! status-called status))
                  (setContentType [_ _]))]
        (streaming-response/write-error! os {:error "test error"} :api))
      (testing "Status should default to 500 when not provided"
        (is (= 500 @status-called))))))

(deftest write-error-exception-handling-test
  (testing "write-error! should handle different exception types appropriately"
    (let [os (ByteArrayOutputStream.)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] false)
                  (setStatus [_ _])
                  (setContentType [_ _]))]
        (testing "InterruptedException should not write to output stream"
          (streaming-response/write-error! os (InterruptedException. "interrupted") :api)
          (is (zero? (.size os))))
        (testing "EofException should not write to output stream"
          (.reset os)
          (streaming-response/write-error! os (org.eclipse.jetty.io.EofException. "eof") :api)
          (is (zero? (.size os))))
        (testing "Other exceptions should be formatted and written"
          (.reset os)
          (streaming-response/write-error! os (RuntimeException. "runtime error") :api)
          (is (pos? (.size os)))
          (let [output (String. (.toByteArray os) "UTF-8")]
            (is (re-find #"runtime error" output))))))))

(deftest write-error-json-output-test
  (testing "write-error! should write valid JSON to output stream"
    (let [os (ByteArrayOutputStream.)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] false)
                  (setStatus [_ _])
                  (setContentType [_ _]))]
        (streaming-response/write-error! os {:error "test error" :code 123} :api))
      (let [output (String. (.toByteArray os) "UTF-8")]
        (is (re-find #"\"error\":\s*\"test error\"" output))
        (is (re-find #"\"code\":\s*123" output))))))

(deftest write-error-non-api-format-test
  (testing "write-error! should strip sensitive fields for non-API export formats"
    (let [os (ByteArrayOutputStream.)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] false)
                  (setStatus [_ _])
                  (setContentType [_ _]))]
        (streaming-response/write-error! os {:error "test error"
                                             :json_query "SELECT * FROM table"
                                             :preprocessed "some data"} :csv))
      (let [output (String. (.toByteArray os) "UTF-8")]
        (is (re-find #"\"error\":\s*\"test error\"" output))
        (is (not (re-find #"json_query" output)))
        (is (not (re-find #"preprocessed" output)))))))
(deftest write-error-includes-stacktrace-when-hide-stacktraces-disabled-test
  (testing "write-error! includes stacktrace and exception chain when hide-stacktraces is false"
    (mt/with-temporary-setting-values [hide-stacktraces false]
      (with-open [os (java.io.ByteArrayOutputStream.)]
        (let [exception (ex-info "Test error message" {:custom-data "test-value", :query "SELECT secret", :response/keys #{:custom-data}})]
          (#'streaming-response/write-error! os exception :api)
          (let [error-response (json/decode (String. (.toByteArray os) "UTF-8") true)]
            (is (= "Test error message" (:cause error-response))
                "Response includes the error message")
            (is (contains? error-response :trace)
                "Response should contain :trace key")
            (is (vector? (:trace error-response))
                "Stacktrace should be a vector")
            (is (contains? error-response :via)
                "Response should contain :via key")
            (is (= "test-value" (get-in error-response [:data :custom-data]))
                "Response should include the listed ex-data")
            (is (not (str/includes? (pr-str error-response) "SELECT secret"))
                "Response should not include unlisted ex-data")))))))

(deftest write-error-omits-stacktrace-when-hide-stacktraces-enabled-test
  (testing "write-error! omits stacktrace and exception chain when hide-stacktraces is true"
    (mt/with-temporary-setting-values [hide-stacktraces true]
      (with-open [os (java.io.ByteArrayOutputStream.)]
        (let [exception (ex-info "Test error message with sensitive info" {:custom-data "test-value", :query "SELECT secret", :response/keys #{:custom-data}})]
          (#'streaming-response/write-error! os exception :api)
          (let [error-response (json/decode (String. (.toByteArray os) "UTF-8") true)]
            (is (= "Test error message with sensitive info" (:cause error-response))
                "Response includes the error message")
            (is (not (contains? error-response :trace))
                "Response should not contain :trace key")
            (is (not (contains? error-response :via))
                "Response should not contain :via key")
            (is (not (contains? error-response :data))
                "Response should not contain the ex-data either, like the regular exception middleware")
            (is (not (str/includes? (pr-str error-response) "SELECT secret"))
                "Response should not include unlisted ex-data")))))))

(deftest write-error-nested-exception-with-stacktraces-disabled-test
  (testing "write-error! includes nested exception details when hide-stacktraces is false"
    (mt/with-temporary-setting-values [hide-stacktraces false]
      (with-open [os (java.io.ByteArrayOutputStream.)]
        (let [inner-exception (ex-info "Inner error" {:inner-data "secret"})
              outer-exception (ex-info "Outer error" {:outer-data "visible"} inner-exception)]
          (#'streaming-response/write-error! os outer-exception :api)
          (let [error-response (json/decode (String. (.toByteArray os) "UTF-8") true)]
            (is (contains? error-response :via)
                "Response should contain :via key")
            (is (> (count (:via error-response)) 1)
                "Exception chain should include multiple exceptions")))))))

(deftest write-error-nested-exception-with-stacktraces-enabled-test
  (testing "write-error! omits nested exception details when hide-stacktraces is true"
    (mt/with-temporary-setting-values [hide-stacktraces true]
      (with-open [os (java.io.ByteArrayOutputStream.)]
        (let [inner-exception (ex-info "Inner error" {:inner-data "secret"})
              outer-exception (ex-info "Outer error" {:outer-data "visible"} inner-exception)]
          (#'streaming-response/write-error! os outer-exception :api)
          (let [error-response (json/decode (String. (.toByteArray os) "UTF-8") true)]
            (is (not (contains? error-response :via))
                "Response should not contain :via key with nested exception information")))))))

(deftest write-error-map-preserves-sensitive-keys-when-hide-stacktraces-disabled-test
  (testing "write-error! preserves sensitive keys when a map is supplied and hide-stacktraces is false"
    (mt/with-temporary-setting-values [hide-stacktraces false]
      (with-open [os (java.io.ByteArrayOutputStream.)]
        (let [error-map {:message "Error occurred"
                         :stacktrace ["line1" "line2" "line3"]
                         :trace ["frame1" "frame2"]
                         :via [{:type "Exception1"} {:type "Exception2"}]
                         :custom-data "preserve-me"}]
          (#'streaming-response/write-error! os error-map :api)
          (let [error-response (json/decode (String. (.toByteArray os) "UTF-8") true)]
            (is (= "Error occurred" (:message error-response))
                "Response should include the message")
            (is (contains? error-response :stacktrace)
                "Response should contain :stacktrace key")
            (is (contains? error-response :trace)
                "Response should contain :trace key")
            (is (contains? error-response :via)
                "Response should contain :via key")
            (is (= "preserve-me" (:custom-data error-response))
                "Response should include custom data")))))))

(deftest write-error-map-omits-sensitive-keys-when-hide-stacktraces-enabled-test
  (testing "write-error! omits sensitive keys when a map is supplied and hide-stacktraces is true"
    (mt/with-temporary-setting-values [hide-stacktraces true]
      (with-open [os (java.io.ByteArrayOutputStream.)]
        (let [error-map {:message "Error occurred"
                         :stacktrace ["line1" "line2" "line3"]
                         :trace ["frame1" "frame2"]
                         :via [{:type "Exception1"} {:type "Exception2"}]
                         :custom-data "preserve-me"}]
          (#'streaming-response/write-error! os error-map :api)
          (let [error-response (json/decode (String. (.toByteArray os) "UTF-8") true)]
            (is (= "Error occurred" (:message error-response))
                "Response should include the message")
            (is (not (contains? error-response :stacktrace))
                "Response should not contain :stacktrace key")
            (is (not (contains? error-response :trace))
                "Response should not contain :trace key")
            (is (not (contains? error-response :via))
                "Response should not contain :via key")
            (is (= "preserve-me" (:custom-data error-response))
                "Response should still include custom data")))))))

(defn- error-response-fn-for-test [error]
  {:status :failed, :error "generic message", :original-keys (sort (keys error))})

(defn- error-carrying-output-stream
  "An output stream like the one a streaming response body is handed, carrying `error-response-fn`, that writes to
  `os`."
  ^java.io.OutputStream [os error-response-fn]
  (#'streaming-response/delay-output-stream (delay os) error-response-fn))

(deftest write-error-applies-error-response-fn-test
  (testing "when the output stream carries an :error-response-fn, write-error! writes what it returns instead of the error itself"
    (mt/with-temporary-setting-values [hide-stacktraces false]
      (testing "for a raw exception (formatted to a map first, so the fn always sees a map)"
        (let [baos (java.io.ByteArrayOutputStream.)]
          (#'streaming-response/write-error! (error-carrying-output-stream baos error-response-fn-for-test)
                                             (ex-info "SENSITIVE MESSAGE" {:query "SENSITIVE QUERY"})
                                             :api)
          (let [output (String. (.toByteArray baos) "UTF-8")]
            (is (= {:status        "failed"
                    :error         "generic message"
                    :original-keys ["cause" "trace" "via"]}
                   (json/decode output true)))
            (is (not (re-find #"SENSITIVE" output))))))
      (testing "for an already-formatted error map"
        (let [baos (java.io.ByteArrayOutputStream.)]
          (#'streaming-response/write-error! (error-carrying-output-stream baos error-response-fn-for-test)
                                             {:status :failed, :error "SENSITIVE", :json_query "SENSITIVE"}
                                             :api)
          (let [output (String. (.toByteArray baos) "UTF-8")]
            (is (= {:status        "failed"
                    :error         "generic message"
                    :original-keys ["error" "json_query" "status"]}
                   (json/decode output true)))
            (is (not (re-find #"SENSITIVE" output))))))
      (testing "an output stream without one writes the error unchanged"
        (let [baos (java.io.ByteArrayOutputStream.)]
          (#'streaming-response/write-error! (error-carrying-output-stream baos nil)
                                             {:status :failed, :error "visible"}
                                             :api)
          (is (= {:status "failed", :error "visible"}
                 (json/decode (String. (.toByteArray baos) "UTF-8") true))))))))

(defn- respond-and-capture
  "Respond with `streaming-response` against a fake servlet response. Returns the status code and the body written."
  [streaming-response]
  (with-open [os (java.io.ByteArrayOutputStream.)]
    (let [complete-promise (promise)
          status           (atom nil)]
      (server.protocols/respond streaming-response
                                {:response (reify HttpServletResponse
                                             (isCommitted [_] false)
                                             (setStatus [_ new-status] (reset! status new-status))
                                             (setContentType [_ _])
                                             (setHeader [_ _ _])
                                             (getOutputStream [_]
                                               (proxy [ServletOutputStream] []
                                                 (write
                                                   ([byytes]
                                                    (.write os ^bytes byytes))
                                                   ([byytes offset length]
                                                    (.write os ^bytes byytes offset length))))))
                                 :async-context (reify AsyncContext
                                                  (addListener [_ _])
                                                  (complete [_]
                                                    (deliver complete-promise true)))})
      (is (true? (deref complete-promise 1000 ::timed-out)))
      {:status @status
       :body   (String. (.toByteArray os) "UTF-8")})))

(deftest with-error-response-fn-test
  (testing "with-error-response-fn makes a streaming response pass any error its body produces through the fn"
    (mt/with-temporary-setting-values [hide-stacktraces false]
      (testing "an exception thrown by the body, on the worker thread"
        (let [{:keys [status body]} (respond-and-capture
                                     (streaming-response/with-error-response-fn
                                       (streaming-response/streaming-response {:content-type "application/json"} [_os _]
                                         (throw (ex-info "SENSITIVE MESSAGE" {:query "SENSITIVE QUERY"})))
                                       error-response-fn-for-test))]
          (is (= 500 status))
          (is (= {:status        "failed"
                  :error         "generic message"
                  :original-keys ["cause" "trace" "via"]}
                 (json/decode body true)))
          (is (not (re-find #"SENSITIVE" body)))))
      (testing "an error map the body writes itself with write-error!, as the query processor does"
        (let [{:keys [status body]} (respond-and-capture
                                     (streaming-response/with-error-response-fn
                                       (streaming-response/streaming-response {:content-type "application/json"} [os _]
                                         (streaming-response/write-error! os {:status :failed, :error "SENSITIVE", :json_query "SENSITIVE"} :api 400))
                                       error-response-fn-for-test))]
          (is (= 400 status))
          (is (= {:status        "failed"
                  :error         "generic message"
                  :original-keys ["error" "json_query" "status"]}
                 (json/decode body true)))
          (is (not (re-find #"SENSITIVE" body))))))))

(deftest with-error-response-fn-response-shapes-test
  (let [sr (streaming-response/streaming-response {:content-type "application/json"} [_os _])]
    (testing "a streaming response gets the fn added to its options, which are otherwise kept"
      (let [sr' (streaming-response/with-error-response-fn sr error-response-fn-for-test)]
        (is (instance? metabase.server.streaming_response.StreamingResponse sr'))
        (is (= {:content-type "application/json", :error-response-fn error-response-fn-for-test}
               (.options ^metabase.server.streaming_response.StreamingResponse sr')))))
    (testing "a Ring response map whose body is a streaming response gets its body updated"
      (let [response (streaming-response/with-error-response-fn {:status 202, :body sr} error-response-fn-for-test)]
        (is (= 202 (:status response)))
        (is (= error-response-fn-for-test
               (:error-response-fn (.options ^metabase.server.streaming_response.StreamingResponse (:body response)))))))
    (testing "any other response is returned unchanged"
      (is (= {:status 200, :body {:a 1}}
             (streaming-response/with-error-response-fn {:status 200, :body {:a 1}} error-response-fn-for-test)))
      (is (nil? (streaming-response/with-error-response-fn nil error-response-fn-for-test))))))

(deftest ^:parallel streaming-response-schema-error-test
  (testing "streaming-response-schema correctly validates responses"
    (let [schema (streaming-response/streaming-response-schema [:map [:data :any]])]
      (testing "StreamingResponse instances pass validation"
        (is (mr/validate schema
                         (streaming-response/-streaming-response (fn [_ _]) {}))))
      (testing "Non-StreamingResponse values fail with a clear error"
        (is (not (mr/validate schema {:data "not a streaming response"})))
        (is (= ["Non-streaming response returned from streaming endpoint"]
               (me/humanize (mr/explain schema {:data "not a streaming response"}))))))))

(deftest start-interrupt-escalation-cancels-future-test
  (testing ".cancel is called when the task is still running after the interruption timeout"
    (with-redefs [server.settings/*thread-interrupt-escalation-timeout-ms* 100]
      (let [cancel-called? (promise)
            mock-future    (reify Future
                             (cancel [_ interrupt?]
                               (deliver cancel-called? interrupt?)
                               true)
                             (isCancelled [_] false)
                             (isDone [_] false)
                             (get [_] nil))
            finished-chan   (a/promise-chan)
            canceled-chan   (a/promise-chan)]
        (#'streaming-response/start-interrupt-escalation! mock-future finished-chan canceled-chan)
        (a/>!! canceled-chan ::request-canceled)
        (let [result (deref cancel-called? 2000 ::timed-out)]
          (is (true? result)))))))

(deftest start-interrupt-escalation-no-cancel-when-task-finishes-test
  (testing ".cancel is not called when the task finishes before the escalation timeout"
    (with-redefs [server.settings/*thread-interrupt-escalation-timeout-ms* 2000]
      (let [cancel-called? (promise)
            mock-future    (reify Future
                             (cancel [_ interrupt?]
                               (deliver cancel-called? interrupt?)
                               true)
                             (isCancelled [_] false)
                             (isDone [_] false)
                             (get [_] nil))
            finished-chan   (a/promise-chan)
            canceled-chan   (a/promise-chan)]
        (#'streaming-response/start-interrupt-escalation! mock-future finished-chan canceled-chan)
        (a/>!! canceled-chan ::request-canceled)
        (Thread/sleep 50)
        (a/>!! finished-chan :completed)
        (is (= ::not-called (deref cancel-called? 200 ::not-called)))))))

(deftest start-interrupt-escalation-noop-when-disabled-test
  (testing "no-op when interrupt-escalation-timeout-ms is 0"
    (with-redefs [server.settings/*thread-interrupt-escalation-timeout-ms* 0]
      (let [cancel-called? (promise)
            mock-future    (reify Future
                             (cancel [_ interrupt?]
                               (deliver cancel-called? interrupt?)
                               true)
                             (isCancelled [_] false)
                             (isDone [_] false)
                             (get [_] nil))
            finished-chan   (a/promise-chan)
            canceled-chan   (a/promise-chan)]
        (#'streaming-response/start-interrupt-escalation! mock-future finished-chan canceled-chan)
        (a/>!! canceled-chan ::request-canceled)
        (is (= ::not-called (deref cancel-called? 200 ::not-called)))))))

(deftest interrupt-escalation-integration-test
  (testing "A stuck streaming response thread is interrupted via escalation after cancellation"
    (with-redefs [server.settings/*thread-interrupt-escalation-timeout-ms* 200]
      (with-streaming-response-thread-pool!
        (let [interrupted?     (promise)
              task-started?    (promise)
              complete-promise (promise)
              finished-chan    (a/promise-chan)
              canceled-chan    (a/promise-chan)]
          (with-open [os (java.io.ByteArrayOutputStream.)]
            (#'streaming-response/do-f-async
             (reify AsyncContext
               (complete [_]
                 (deliver complete-promise true)))
             nil
             nil
             (fn [_os _canceled-chan]
               (deliver task-started? true)
               (try
                 ;; Simulate a stuck JDBC driver that blocks indefinitely
                 (Thread/sleep 60000)
                 (catch InterruptedException _e
                   (deliver interrupted? true))))
             os
             finished-chan
             canceled-chan
             (AtomicBoolean. false)
             nil)
            (is (true? (deref task-started? 5000 ::timed-out)))
            (a/>!! canceled-chan ::request-canceled)
            (is (true? (deref interrupted? 5000 ::timed-out)))
            (is (true? (deref complete-promise 5000 ::timed-out)))
            (is (= :canceled (a/poll! finished-chan)))))))))

(deftest write-error-recycled-response-test
  (testing "write-error! is a no-op when *completed?* is true (response may be recycled)"
    (let [os (ByteArrayOutputStream.)]
      (binding [streaming-response/*response*
                (reify HttpServletResponse
                  (isCommitted [_] (throw (NullPointerException. "response recycled")))
                  (setStatus [_ _] (throw (NullPointerException. "response recycled")))
                  (setContentType [_ _] (throw (NullPointerException. "response recycled"))))
                streaming-response/*completed?*
                (AtomicBoolean. true)]
        (streaming-response/write-error! os {:error "test error"} :api 500))
      (is (zero? (.size os))
          "Nothing should be written when async context is already completed"))))

(deftest async-timeout-completes-context-once-test
  (testing "Only one of timeout callback or worker thread should call .complete"
    (let [complete-count (atom 0)
          completed?     (AtomicBoolean. false)
          mock-context   (reify AsyncContext
                           (complete [_]
                             (swap! complete-count inc)))]
      (is (true? (.compareAndSet completed? false true))
          "Timeout callback should win compareAndSet")
      (.complete mock-context)
      (is (false? (.compareAndSet completed? false true))
          "Worker thread's compareAndSet should return false")
      (is (= 1 @complete-count)
          ".complete should only have been called once"))))

(deftest async-timeout-integration-test
  (testing "Jetty async timeout does not cause NPE when worker thread finishes later"
    (with-streaming-response-thread-pool!
      (let [complete-called  (CountDownLatch. 1)
            task-started     (CountDownLatch. 1)
            task-can-finish  (CountDownLatch. 1)
            finished-chan    (a/promise-chan)
            canceled-chan    (a/promise-chan)
            completed?       (AtomicBoolean. false)]
        (with-open [os (ByteArrayOutputStream.)]
          (#'streaming-response/do-f-async
           (reify AsyncContext
             (complete [_]
               (.countDown complete-called)))
           (reify HttpServletResponse
             (isCommitted [_] false)
             (setStatus [_ _] (when (.get completed?)
                                (throw (NullPointerException. "recycled"))))
             (setContentType [_ _] (when (.get completed?)
                                     (throw (NullPointerException. "recycled")))))
           nil
           (fn [_os _canceled-chan]
             (.countDown task-started)
             (.await task-can-finish 5 TimeUnit/SECONDS)
             (throw (ex-info "Query failed" {})))
           os
           finished-chan
           canceled-chan
           completed?
           nil)
          (is (true? (.await task-started 5 TimeUnit/SECONDS))
              "Worker thread should start")
          (.set completed? true)
          (.countDown task-can-finish)
          (testing "Wait for worker thread to reach finally block"
            (is (some? (a/<!! (a/go (a/alt! finished-chan ([v] v)
                                            (a/timeout 5000) ([_] ::timed-out)))))))
          (is (false? (.await complete-called 100 TimeUnit/MILLISECONDS))
              "Worker thread should not call .complete when timeout already completed the context"))))))

(deftest async-timeout-ms-test
  (mt/with-temp-env-var-value! [mb-jetty-async-response-timeout 100]
    (let [started (promise)
          release (promise)
          handler (fn [req respond _raise]
                    (let [no-timeout? (= "/no-timeout" (:uri req))
                          options     (cond-> {:content-type "text/plain"}
                                        no-timeout? (assoc :async-timeout-ms 0))]
                      (respond
                       (compojure.response/render
                        (streaming-response/streaming-response options [os _]
                          (when no-timeout?
                            (deliver started true))
                          (deref release 5000 nil)
                          (.write os (.getBytes "done" "UTF-8")))
                        req))))]
      (server.tu/with-test-server [url handler]
        (try
          (let [no-timeout (future (:body (server.tu/request url :get "/no-timeout")))]
            (is (true? (deref started 5000 ::timed-out)))
            (testing "Jetty completes a response that runs past MB_JETTY_ASYNC_RESPONSE_TIMEOUT"
              (is (= "" (:body (server.tu/request url :get "/")))))
            (deliver release true)
            (testing "unless the response sets :async-timeout-ms 0"
              (is (= "done" (deref no-timeout 5000 ::timed-out)))))
          (finally
            (deliver release true)))))))

(deftest positive-async-timeout-ms-test
  (testing "A positive response timeout replaces the shorter server timeout"
    (mt/with-temp-env-var-value! [mb-jetty-async-response-timeout 100]
      (let [handler (fn [req respond _raise]
                      (respond
                       (compojure.response/render
                        (streaming-response/streaming-response {:content-type "text/plain" :async-timeout-ms 2000} [os _]
                          (a/<!! (a/timeout 300))
                          (.write os (.getBytes "done" "UTF-8")))
                        req)))]
        (server.tu/with-test-server [url handler]
          (is (= "done" (:body (server.tu/request url :get "/")))))))))

(deftest do-f-async-custom-executor-test
  (testing "the :executor option runs `f` on that executor instead of the shared streaming pool"
    (let [executor      (java.util.concurrent.Executors/newSingleThreadExecutor
                         (reify java.util.concurrent.ThreadFactory
                           (newThread [_ r]
                             (doto (Thread. ^Runnable r) (.setName "custom-streaming-executor")))))
          ran-on        (promise)
          finished-chan (a/promise-chan)
          canceled-chan (a/promise-chan)]
      (try
        (with-open [os (java.io.ByteArrayOutputStream.)]
          (#'streaming-response/do-f-async
           (reify AsyncContext
             (complete [_] nil))
           nil
           nil
           (fn [_os _canceled-chan]
             (deliver ran-on (.getName (Thread/currentThread))))
           os
           finished-chan
           canceled-chan
           (AtomicBoolean. false)
           {:executor executor})
          (is (= "custom-streaming-executor" (deref ran-on 5000 ::timed-out)))
          (is (= :completed (a/<!! finished-chan))))
        (finally
          (.shutdownNow executor))))))

(defn- rows-reducible
  "A reducible that yields up to `n` maps `{:id i :payload payload}`, calling `(on-row i)` before each row. When
  `throw-on-end?` is true, throws (setting `poison-hit?`) if reduction reaches `n`."
  [n payload {:keys [on-row emitted throw-on-end? poison-hit?]}]
  (reify clojure.lang.IReduceInit
    (reduce [_ f init]
      (loop [acc init, i 0]
        (if (>= i n)
          (if throw-on-end?
            (do
              (when poison-hit? (reset! poison-hit? true))
              (throw (ex-info "poison pill: reducible was consumed too far" {:i i})))
            acc)
          (do
            (when emitted (swap! emitted inc))
            (when on-row (on-row i))
            (let [res (f acc {:id i :payload payload})]
              (if (reduced? res) @res (recur res (inc i))))))))))

(defn- json-array-handler [reducible]
  (fn [req respond _raise]
    (respond (compojure.response/render (streaming-response/json-array-response reducible) req))))

(defn- decode-response-body [res]
  (let [raw-bytes (if (= "gzip" (get-in res [:headers "content-encoding"]))
                    (.readAllBytes (GZIPInputStream. (ByteArrayInputStream. ^bytes (:body res))))
                    (:body res))]
    (String. ^bytes raw-bytes "UTF-8")))

(deftest json-array-response-test
  (testing "streams empty and populated reducibles as 200 JSON over HTTP, including gzip"
    (doseq [[label rows] [["empty" []]
                          ["populated" [{:id 1 :name "canary"} {:id 2 :name "finch"}]]]
            accept-encoding ["identity" "gzip"]]
      (testing (str label " / Accept-Encoding: " accept-encoding)
        (let [reducible (reify clojure.lang.IReduceInit
                          (reduce [_ f init] (reduce f init rows)))]
          (server.tu/with-test-server [url (json-array-handler reducible)]
            (let [res (server.tu/request url :get "" {:as      :byte-array
                                                      :headers {"accept-encoding" accept-encoding}})]
              (is (= 200 (:status res)))
              (is (str/starts-with? (get-in res [:headers "content-type"]) "application/json"))
              (is (= rows (json/decode+kw (decode-response-body res))))))))))
  (testing "uncommitted error before first flush returns JSON error with exception status code or 500"
    (doseq [[expected-status ex] [[500 (ex-info "boom before first flush" {})]
                                  [429 (ex-info "too many exports" {:status-code 429})]]]
      (let [reducible (reify clojure.lang.IReduceInit
                        (reduce [_ _ _] (throw ex)))]
        (server.tu/with-test-server [url (json-array-handler reducible)]
          (let [res (server.tu/request url :get "" {:throw-exceptions false})]
            (is (= expected-status (:status res)))
            (is (= (ex-message ex) (:cause (json/decode+kw (:body res))))))))))
  (testing "committed mid-stream error aborts the connection without emitting a bogus closing bracket"
    (let [payload   (apply str (repeat 1024 "x"))
          reducible (rows-reducible 100 payload {:throw-on-end? true})]
      (server.tu/with-test-server [url (json-array-handler reducible)]
        (let [res (server.tu/request url :get "" {:as               :stream
                                                  :throw-exceptions false
                                                  :headers          {"accept-encoding" "identity"}})]
          (is (= 200 (:status res)))
          (is (= "chunked" (get-in res [:headers "transfer-encoding"])))
          (is (thrown? Exception (slurp (:body res)))))))))

(deftest write-json-array-streaming-test
  (testing "writes rows incrementally before the reducible finishes"
    (let [baos         (ByteArrayOutputStream.)
          bytes-midway (atom 0)
          payload      (apply str (repeat 200 "x"))
          reducible    (rows-reducible 200 payload {:on-row (fn [i]
                                                              (when (= i 150)
                                                                (reset! bytes-midway (.size baos))))})]
      (#'streaming-response/write-json-array! baos (a/promise-chan) reducible)
      (is (pos? @bytes-midway)
          "bytes should flush to OutputStream while still reducing rows")
      (let [decoded (json/decode+kw (.toString baos "UTF-8"))]
        (is (= 200 (count decoded)))
        (is (= 0 (:id (first decoded))))
        (is (= 199 (:id (last decoded)))))))
  (testing "stops reducing before a poison pill when canceled-chan fires without writing a closing bracket"
    (let [baos        (ByteArrayOutputStream.)
          emitted     (atom 0)
          poison-hit? (atom false)
          canceled    (a/promise-chan)
          reducible   (rows-reducible 3 "x" {:emitted       emitted
                                             :throw-on-end? true
                                             :poison-hit?   poison-hit?
                                             :on-row        (fn [i]
                                                              (when (= i 2)
                                                                (a/>!! canceled ::canceled)))})]
      (#'streaming-response/write-json-array! baos canceled reducible)
      (is (= 3 @emitted))
      (is (false? @poison-hit?))
      (is (not (str/ends-with? (.toString baos "UTF-8") "]")))))
  (testing "does not write a closing bracket when reduction throws mid-stream"
    (let [baos      (ByteArrayOutputStream.)
          payload   (apply str (repeat 1024 "x"))
          reducible (rows-reducible 30 payload {:throw-on-end? true})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"poison pill"
                            (#'streaming-response/write-json-array! baos (a/promise-chan) reducible)))
      (let [written (.toString baos "UTF-8")]
        (is (str/starts-with? written "[{\"id\":0,"))
        (is (not (str/ends-with? written "]")))))))
