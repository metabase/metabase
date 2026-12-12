(ns metabase.server.streaming-response
  (:require
   [clojure.core.async :as a]
   [compojure.response]
   [metabase.api.common.internal]
   [metabase.server.protocols :as server.protocols]
   [metabase.server.settings :as server.settings]
   [metabase.server.streaming-response.thread-pool :as thread-pool]
   [metabase.util :as u]
   [metabase.util.api-error :as api-error]
   [metabase.util.async :as async.u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.match :as match]
   [potemkin.types :as p.types]
   [pretty.core :as pretty]
   [ring.util.jakarta.servlet :as servlet]
   [ring.util.response :as response])
  (:import
   (com.fasterxml.jackson.core JsonGenerator)
   (jakarta.servlet AsyncContext AsyncEvent AsyncListener)
   (jakarta.servlet.http HttpServletResponse)
   (java.io BufferedWriter OutputStream OutputStreamWriter)
   (java.net SocketException)
   (java.nio ByteBuffer)
   (java.nio.channels ClosedChannelException SocketChannel)
   (java.nio.charset StandardCharsets)
   (java.util.concurrent ExecutorService Future)
   (java.util.concurrent.atomic AtomicBoolean)
   (java.util.zip GZIPOutputStream)
   (org.eclipse.jetty.ee9.nested HttpChannel Request)
   (org.eclipse.jetty.io EofException SocketChannelEndPoint)))

(set! *warn-on-reflection* true)

(defn- write-to-output-stream!
  ([^OutputStream os x]
   (if (int? x)
     (.write os ^int x)
     (.write os ^bytes x)))

  ([^OutputStream os ^bytes ba ^Integer offset ^Integer len]
   (.write os ba offset len)))

(defn- format-exception [e]
  (cond-> (api-error/throwable->map e)
    ;; `:data` is the client-facing part of the ex-data; drop it along with the stacktrace and cause chain, as the
    ;; (non-streaming) exception middleware does.
    (server.settings/hide-stacktraces) (dissoc :via :trace :data)))

;; Implemented by the output stream handed to a streaming response body, so that [[write-error!]] -- called from the
;; body with nothing but that stream -- can find the response's `:error-response-fn`. A function applied to any error
;; body (a formatted error map, or the `Throwable->map` of an exception) right before it is written to the client;
;; whatever it returns is what gets written. See [[with-error-response-fn]].
(definterface ErrorResponseFnProvider
  (errorResponseFn []))

(defn- error-response-fn
  "The `:error-response-fn` carried by `os`, if it is the output stream handed to a streaming response body."
  [os]
  (when (instance? ErrorResponseFnProvider os)
    (.errorResponseFn ^ErrorResponseFnProvider os)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *response*
  "The `HttpServletResponse` for the current streaming response.
   Bound automatically inside `streaming-response` bodies in the Jetty async path.
   Use the helper functions [[committed?]], [[set-status!]], [[set-header!]], and
   [[set-content-type!]] to interact with it."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *request*
  "The Jetty `Request` for the current streaming response.
   Bound automatically inside `streaming-response` bodies in the Jetty async path.
   Used by [[abort-connection!]] to tear down the underlying connection when an error
   occurs after the response has already been committed."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *completed?*
  "An `AtomicBoolean` that is set to `true` when the async context has been completed,
   either by the worker thread or by Jetty's timeout/error callbacks. When `true`, the
   response object may have been recycled and must not be touched."
  nil)

(defn- async-context-completed?
  "Returns true if the async context has already been completed (by timeout, error, or worker thread).
   When true, the response object may have been recycled by Jetty and must not be touched."
  []
  (and *completed?* (.get ^AtomicBoolean *completed?*)))

(defn- assert-response-bound! []
  (when-not *response*
    (throw (ex-info "Cannot call response control functions outside of a streaming-response context"
                    {}))))

(defn committed?
  "Returns true if the HTTP response has already been committed (headers sent to client).
   Raises if called outside a `streaming-response` context."
  []
  (assert-response-bound!)
  (.isCommitted ^HttpServletResponse *response*))

(defn set-status!
  "Set the HTTP status code on the response. No-op if the response is already committed
   or the async context has already been completed (response may be recycled).
   Raises if called outside a `streaming-response` context."
  [code]
  (assert-response-bound!)
  (when-not (or (async-context-completed?)
                (committed?))
    (.setStatus ^HttpServletResponse *response* (int code))))

(defn set-header!
  "Set a header on the HTTP response. No-op if the response is already committed
   or the async context has already been completed (response may be recycled).
   Raises if called outside a `streaming-response` context."
  [name value]
  (assert-response-bound!)
  (when-not (or (async-context-completed?)
                (committed?))
    (.setHeader ^HttpServletResponse *response* (str name) (str value))))

(defn set-content-type!
  "Set the Content-Type on the HTTP response. No-op if the response is already committed
   or the async context has already been completed (response may be recycled).
   Raises if called outside a `streaming-response` context."
  [ct]
  (assert-response-bound!)
  (when-not (or (async-context-completed?)
                (committed?))
    (.setContentType ^HttpServletResponse *response* (str ct))))

(defn- log-skipped-error! [obj]
  (if (instance? Throwable obj)
    (log/errorf "Async context already completed, cannot write error to client: %s" (ex-message obj))
    (log/errorf "Async context already completed, cannot write error to client: %s"
                (if (map? obj) (or (:message obj) (:error obj) (:status obj)) obj))))

(defn- sanitize-error-obj [obj export-format response-fn]
  (let [obj (cond-> obj
              response-fn response-fn)]
    (-> (if (not= :api export-format)
          (match/replace-all obj #'map? (dissoc &match :json_query :preprocessed))
          obj)
        (dissoc :export-format)
        (cond-> (server.settings/hide-stacktraces) (dissoc :stacktrace :trace :via)))))

(defn- abort-connection!
  "Abort the underlying Jetty connection for an *already-committed* streaming response, so it
   terminates without a clean chunked/gzip terminator. The client's `fetch`/`blob()` then
   rejects with a network error instead of silently accepting a truncated body that has a
   JSON error blob appended to it. Marks the async context completed so the worker thread's
   normal `.complete` call is skipped — the abort tears the connection down itself."
  []
  (when (and *request* *completed?*
             (.compareAndSet ^AtomicBoolean *completed?* false true))
    (try
      (let [^HttpChannel channel (.getHttpChannel ^Request *request*)]
        (.abort channel (EofException. "Aborting streaming response after a mid-stream error")))
      (catch Throwable e
        ;; The abort failed, so it won't tear the connection down. Revert the flag we
        ;; optimistically set so the worker thread's `finally` in `do-f-async` can still
        ;; `.complete` the async context, instead of leaving the request to hang until
        ;; Jetty's async timeout fires.
        (.set ^AtomicBoolean *completed?* false)
        (log/errorf "Error aborting streaming connection after mid-stream error: %s" (ex-message e))))))

(defn- write-error-to-stream!
  "Serialize `obj` as a JSON error body onto `os` and close the stream. Used when there is no
   committed HTTP response to abort — either an uncommitted error response, or a plain output
   stream with no Ring response bound (e.g. [[metabase.query-processor.streaming/do-with-streaming-rff]]
   used directly)."
  [^OutputStream os obj export-format]
  (with-open [os os]
    (log/trace "write-error!")
    (try
      (let [obj (sanitize-error-obj obj export-format (error-response-fn os))]
        (with-open [writer (BufferedWriter. (OutputStreamWriter. os StandardCharsets/UTF_8))]
          (json/encode-to obj writer {})))
      (catch EofException _)
      (catch Throwable e
        (log/errorf "Error writing error to output stream: %s" (ex-message e))))))

(defn write-error!
  "Handle an error that occurred while producing a streaming response.

   - When the HTTP response is *not yet committed*, send a normal error response: set the
     status code and `application/json` content type, then write the error as a JSON body.
   - When the response is *already committed* (the error happened mid-stream, after the status
     line and some body bytes are on the wire), abort the connection via [[abort-connection!]].
     We can no longer signal failure through the status code or a parseable trailer, so a clean
     close with an appended error blob would be silently accepted by the client as a successful
     (but corrupt) download. Aborting makes the client's `fetch`/`blob()` reject instead.
   - When no HTTP response is bound (a plain output stream), just write the JSON error body.

   No-op if the async context has already been completed (response and stream may be recycled)."
  ([os obj export-format]
   (write-error! os obj export-format nil))
  ([^OutputStream os obj export-format status-code]
   (cond
     (async-context-completed?)
     (log-skipped-error! obj)

     (some #(instance? % obj) [InterruptedException EofException])
     (log/trace "Error is an InterruptedException or EofException, not writing to output stream")

     (instance? Throwable obj)
     (recur os (format-exception obj) export-format status-code)

     (nil? *response*)
     (write-error-to-stream! os obj export-format)

     (committed?)
     (do
       (log/trace "Streaming response already committed; aborting connection to signal mid-stream error")
       (abort-connection!))

     :else
     (do
       (set-status! (or status-code 500))
       (set-content-type! "application/json")
       (write-error-to-stream! os obj export-format)))))

(defn- do-f* [f ^OutputStream os _finished-chan canceled-chan]
  (try
    (f os canceled-chan)
    (catch EofException _
      (a/>!! canceled-chan ::jetty-eof)
      nil)
    (catch InterruptedException _
      (a/>!! canceled-chan ::thread-interrupted)
      nil)))

(defn- start-interrupt-escalation!
  "If `*thread-interrupt-escalation-timeout-ms*` is set and we receive a cancellation,
  then cancel the future (ie interrupt the thread) if the finished-chan doesn't complete before the timeout.
  This is to handle JDBC drivers that deadlock on `(.cancel stmt)`."
  [^Future fut finished-chan canceled-chan]
  (when (pos? server.settings/*thread-interrupt-escalation-timeout-ms*)
    (a/go
      (when (a/<! canceled-chan)
        (let [timeout-chan (a/timeout server.settings/*thread-interrupt-escalation-timeout-ms*)
              [_ port]     (a/alts! [finished-chan timeout-chan])]
          (when (= port timeout-chan)
            (log/infof "Task still running %s after cancellation, escalating to thread interruption"
                       (u/format-milliseconds server.settings/*thread-interrupt-escalation-timeout-ms*))
            (.cancel fut true)))))))

(defn- close-output-stream!
  "Close `os` unless the async context is already completed, when the response may be recycled. Logs errors instead of
  throwing them."
  [^OutputStream os ^AtomicBoolean completed?]
  (when-not (.get completed?)
    (try
      (.close os)
      (catch EofException _
        (log/trace "Client went away before the streaming response output stream was closed"))
      (catch Throwable e
        (log/errorf "Error closing streaming response output stream: %s" (ex-message e))))))

(defn- do-f-async
  "Runs `f` asynchronously on the `:executor` in `options` (the shared streaming response `thread-pool` when nil),
  returning immediately. When `f` finishes, completes (i.e., closes) Jetty `async-context`. `completed?` is an `AtomicBoolean`
  used to coordinate with Jetty's timeout/error callbacks so that only one path calls `.complete`."
  [^AsyncContext async-context response ^Request request f ^OutputStream os finished-chan canceled-chan ^AtomicBoolean completed?
   {:keys [executor], :as _options}]
  {:pre [(some? os)]}
  (let [task (^:once fn* []
               (binding [*response*   response
                         *request*    request
                         *completed?* completed?]
                 (try
                   (do-f* f os finished-chan canceled-chan)
                   (catch Throwable e
                     (log/errorf "Caught unexpected Exception in streaming response body: %s" (ex-message e))
                     (a/>!! finished-chan :unexpected-error)
                     (write-error! os e nil))
                   (finally
                     ;; Clear the interrupted flag to prevent the thread from
                     ;; carrying stale interrupted state to the next task.
                     (Thread/interrupted)
                     ;; Closing writes the trailer of the `GZIPOutputStream` from [[output-stream-delay]];
                     ;; completing the async context only closes the servlet stream it wraps.
                     (close-output-stream! os completed?)
                     (a/>!! finished-chan (if (a/poll! canceled-chan)
                                            :canceled
                                            :completed))
                     (a/close! finished-chan)
                     (a/close! canceled-chan)
                     (when (.compareAndSet completed? false true)
                       (.complete async-context))))))
        ^ExecutorService pool (or executor (thread-pool/thread-pool))
        fut  (.submit pool ^Runnable task)]
    (start-interrupt-escalation! fut finished-chan canceled-chan)
    nil))

;; `ring.middleware.gzip` doesn't work on our StreamingResponse class.
(defn- should-gzip-response?
  "Does the client accept GZIP-encoded responses, and is `content-type` not gzip already?"
  [{{:strs [accept-encoding]} :headers} content-type]
  (and (not= "application/gzip" content-type)
       (some->> accept-encoding (re-find #"gzip|\*"))))

(defn- output-stream-delay [gzip? ^HttpServletResponse response]
  (if gzip?
    (delay
      (GZIPOutputStream. (.getOutputStream response) true))
    (delay
      (.getOutputStream response))))

(defn- delay-output-stream
  "An OutputStream proxy that fetches the actual output stream by dereffing a delay (or other dereffable) before first
  use. It also carries the response's `error-response-fn` (possibly nil) for [[write-error!]]."
  [dlay error-response-fn]
  (proxy [OutputStream ErrorResponseFnProvider] []
    (errorResponseFn []
      error-response-fn)
    (close []
      (.close ^OutputStream @dlay))
    (flush []
      (.flush ^OutputStream @dlay))
    (write
      ([x]
       (write-to-output-stream! @dlay x))
      ([ba offset length]
       (write-to-output-stream! @dlay ba offset length)))))

(def ^:private async-cancellation-poll-interval-ms
  "How often to check whether the request was canceled by the client."
  1000)

(p.types/defprotocol+ ^:private ChannelProvider
  "Protocol to get a SocketChannel from various types of transports."
  (^SocketChannel get-channel [transport] "Method to extract a SocketChannel."))

;; Extend the protocol to SocketChannel, returning itself
(extend-protocol ChannelProvider
  SocketChannel
  (get-channel [self] self)

  SocketChannelEndPoint
  (get-channel [self] (.getChannel self))

  Object
  (get-channel [_] nil))

(def ^:private *reported-types
  "A set of types returned from `.getTransport` have already been reported as errors. This is used to avoid spamming the logs with the same
  error over and over."
  (atom #{}))

(defn log-unexpected-transport!
  "Log an error when an unexpected transport is encountered."
  [transport]
  (let [transport-type (type transport)]
    (when-not (contains? @*reported-types transport-type)
      (log/errorf "Unexpected transport type encountered in `canceled?`: %s" transport-type))
    (swap! *reported-types conj transport-type)))

(defn- canceled?
  "Check whether the HTTP request has been canceled by the client.

  This function attempts to read a single byte from the underlying TCP socket; if the request is canceled, `.read`
  will return `-1`. Otherwise, since the entire request has already been read, `.read` *should* probably complete
  immediately, returning `0`."
  [^Request request]
  (try
    (let [transport (.. request getHttpChannel getEndPoint getTransport)]
      (if-let [channel (get-channel transport)]
        (let [buf        (ByteBuffer/allocate 1)
              status     (.read channel buf)]
          (log/tracef "Check cancelation status: .read returned %d" status)
          (neg? status))
        (do
          (log-unexpected-transport! transport)
          false)))
    (catch InterruptedException _ false)
    (catch ClosedChannelException _ true)
    (catch SocketException _ true)
    (catch Throwable e
      (log/errorf "Error determining whether HTTP request was canceled: %s" (ex-message e))
      false)))

(def ^:private async-cancellation-poll-timeout-ms
  "How long to wait for the cancelation check to complete (it should usually complete immediately -- see above -- but if
  it doesn't, we don't want to block forever)."
  1000)

(defn- start-async-cancel-loop!
  "Starts an async loop that checks whether the client has canceled HTTP `request` at some interval. If the client has
  canceled the request, this sends a message to `canceled-chan`."
  [request finished-chan canceled-chan]
  (a/go-loop []
    (let [poll-timeout-chan (a/timeout async-cancellation-poll-interval-ms)
          [_ port]          (a/alts! [poll-timeout-chan finished-chan])]
      (when (= port poll-timeout-chan)
        (log/tracef "Checking cancelation status after waiting %s" (u/format-milliseconds async-cancellation-poll-interval-ms))
        (let [canceled-status-chan (async.u/cancelable-thread (canceled? request))
              status-timeout-chan  (a/timeout async-cancellation-poll-timeout-ms)
              [canceled? port]     (a/alts! [finished-chan canceled-status-chan status-timeout-chan])]
          ;; if `canceled-status-chan` *wasn't* the first channel to return (i.e., we either timed out or the request
          ;; was completed) then close `canceled-status-chan` which will kill the underlying thread
          (a/close! canceled-status-chan)
          (when (= port status-timeout-chan)
            (log/debugf "Check cancelation status timed out after %s"
                        (u/format-milliseconds async-cancellation-poll-timeout-ms)))
          (when (not= port finished-chan)
            (if canceled?
              (a/>! canceled-chan ::request-canceled)
              (recur))))))))

(defn- respond
  [{:keys [^HttpServletResponse response ^AsyncContext async-context request-map response-map request]}
   f {:keys [content-type status headers async-timeout-ms], :as options} finished-chan]
  (let [canceled-chan (a/promise-chan)
        completed?   (AtomicBoolean. false)]
    (.addListener async-context
                  (reify AsyncListener
                    (onTimeout [_ _event]
                      (log/warn "Jetty async context timed out, completing request")
                      (when (.compareAndSet completed? false true)
                        (.complete async-context)))
                    (onError [_ event]
                      (log/warnf "Jetty async context error, completing request: %s" (ex-message (.getThrowable ^AsyncEvent event)))
                      (when (.compareAndSet completed? false true)
                        (.complete async-context)))
                    (onComplete [_ _event])
                    (onStartAsync [_ _event])))
    (try
      (when async-timeout-ms
        (.setTimeout async-context async-timeout-ms))
      (.setStatus response (or status 202))
      (let [gzip?   (should-gzip-response? request-map content-type)
            headers (cond-> (assoc (merge headers (:headers response-map))
                                   "Content-Type" content-type
                                   ;; Very important: connections which serve streaming responses SHOULD NOT be reused
                                   ;; by the client because of `start-async-cancel-loop!`. The latter tries to read a
                                   ;; byte from the input stream at some interval, and that may/will cause corruption
                                   ;; of the subsequent requests that come through the reused connection (see #46071).
                                   "Connection" "close"
                                   ;; Force chunked transfer encoding so the body has a positive terminator (the
                                   ;; final zero-length chunk). Without it, `Connection: close` makes Jetty delimit
                                   ;; the body by connection close, which is indistinguishable from a truncated
                                   ;; stream — so a mid-stream failure that aborts the connection (see
                                   ;; [[abort-connection!]]) would be silently accepted by the client as a complete
                                   ;; body. With chunked framing the client gets a protocol error instead.
                                   ;; (HTTP/2 has no chunked encoding, but an aborted stream becomes an RST_STREAM,
                                   ;; which the client surfaces as an error just the same.)
                                   "Transfer-Encoding" "chunked")
                      gzip? (assoc "Content-Encoding" "gzip"))]
        (#'servlet/set-headers response headers)
        (let [output-stream-delay (output-stream-delay gzip? response)
              delay-os            (delay-output-stream output-stream-delay (:error-response-fn options))]
          (start-async-cancel-loop! request finished-chan canceled-chan)
          (do-f-async async-context response request f delay-os finished-chan canceled-chan completed? options)))
      (catch Throwable e
        (log/errorf "Unexpected exception in do-f-async: %s" (ex-message e))
        (try
          (.sendError response 500 (.getMessage e))
          (catch Throwable e
            (log/errorf "Unexpected exception writing error response: %s" (ex-message e))))
        (a/>!! finished-chan :unexpected-error)
        (a/close! finished-chan)
        (a/close! canceled-chan)
        (when (.compareAndSet completed? false true)
          (.complete async-context))))))

(declare render)

(p.types/deftype+ StreamingResponse [f options donechan]
  pretty/PrettyPrintable
  (pretty [_]
    (list `->StreamingResponse f options donechan))

  server.protocols/Respond
  (respond [_this context]
    (respond context f options donechan))

  ;; sync responses only (in some cases?)
  compojure.response/Renderable
  (render [this request]
    (render this (should-gzip-response? request (:content-type options))))

  ;; async responses only
  compojure.response/Sendable
  (send* [this request respond* _raise]
    (respond* (compojure.response/render this request)))

  metabase.api.common.internal/EndpointResponse
  (wrap-response-if-needed [this]
    this))

(defn- render [^StreamingResponse streaming-response gzip?]
  (let [{:keys [headers content-type], :as options} (.options streaming-response)]
    (assoc (response/response (if gzip?
                                (StreamingResponse. (.f streaming-response)
                                                    (assoc options :gzip? true)
                                                    (.donechan streaming-response))
                                streaming-response))
           :headers      (cond-> (assoc headers "Content-Type" content-type)
                           gzip? (assoc "Content-Encoding" "gzip"))
           :status       (or (:status options) 202))))

(defn finished-chan
  "Fetch a promise channel that will get a message when a `StreamingResponse` is completely finished. Provided primarily
  for logging purposes."
  [^StreamingResponse response]
  (.donechan response))

(defn -streaming-response
  "Impl for [[streaming-response]] macro."
  [f options]
  (->StreamingResponse f options (a/promise-chan)))

(defmacro streaming-response
  "Create an API response that streams results to an `OutputStream`.

  Minimal example:

    (streaming-response {:content-type \"application/json; charset=utf-8\"} [os canceled-chan]
      (write-something-to-stream! os))

  `f` should block until it is completely finished writing to the stream, which will be closed thereafter.
  `canceled-chan` can be monitored to see if the request is canceled before results are fully written to the stream.

  Inside the body, [[*response*]] is bound to the `HttpServletResponse`. You can use the helper functions
  [[set-status!]], [[set-header!]], [[set-content-type!]], and [[committed?]] to interact with the response.

  Current options:

  *  `:content-type` -- string content type to return in the results. This is required!
  *  `:headers` -- other headers to include in the API response.
  *  `:executor` -- optional `ExecutorService` to run `f` on. Defaults to the shared streaming response thread pool,
     which is a small fixed pool: responses that block for the life of a client connection (rather than for the life
     of a query) must supply their own executor so they cannot exhaust it. The supplied executor's futures must
     support real interruption (`Future.cancel(true)`) — the hung-request escalation interrupts the worker, and a
     ForkJoinPool-backed executor silently ignores it.
  *  `:async-timeout-ms` -- how long the response may run before Jetty completes it, cutting the stream short.
     Defaults to `MB_JETTY_ASYNC_RESPONSE_TIMEOUT`; `0` means no limit.
  *  `:error-response-fn` -- optional function applied to any error body right before [[write-error!]] writes it to the
     client. Usually added after the fact with [[with-error-response-fn]]."
  {:style/indent 2, :arglists '([options [os-binding canceled-chan-binding] & body])}
  [options [os-binding canceled-chan-binding :as bindings] & body]
  {:pre [(= (count bindings) 2)]}
  `(-streaming-response (bound-fn [~(vary-meta os-binding assoc :tag 'java.io.OutputStream) ~canceled-chan-binding] ~@body)
                        ~options))

(defn- write-json-array!
  "Stream `reducible-rows` to `os` as a JSON array, stopping early if `canceled-chan` yields a value."
  [^OutputStream os canceled-chan reducible-rows]
  (let [writer            (BufferedWriter. (OutputStreamWriter. os StandardCharsets/UTF_8))
        ^JsonGenerator jg (json/create-generator writer)]
    (.writeStartArray jg)
    ;; Skip closing `jg` on error or cancel so Jackson does not write a closing `]`.
    (let [result (reduce (fn [_ row]
                           (if (and canceled-chan (a/poll! canceled-chan))
                             (reduced ::canceled)
                             (do
                               (json/generate jg row json/default-date-format nil nil)
                               nil)))
                         nil
                         reducible-rows)]
      (if (= result ::canceled)
        (when (and *response* (committed?))
          (abort-connection!))
        (doto jg
          (.writeEndArray)
          (.flush)
          (.close))))))

(defn json-array-response
  "Create a [[StreamingResponse]] that streams `reducible-rows` as a JSON array (`application/json; charset=utf-8`,
  default status 200). Optional `options` are merged into the [[streaming-response]] options (including `:status`,
  which defaults to 200). An `ex-info` thrown with an integer `:status-code` in its data is written with that status."
  ([reducible-rows]
   (json-array-response {} reducible-rows))
  ([options reducible-rows]
   (streaming-response (merge {:content-type "application/json; charset=utf-8"
                               :status       200}
                              options)
                       [os canceled-chan]
     (try
       (write-json-array! os canceled-chan reducible-rows)
       (catch clojure.lang.ExceptionInfo e
         (let [status-code (:status-code (ex-data e))]
           (if (int? status-code)
             (write-error! os e nil status-code)
             (throw e))))))))

(defn with-error-response-fn
  "Make a streaming `response` pass any error its body writes -- a formatted error map, or the `Throwable->map` of an
  exception -- through `error-response-fn` first, writing whatever that returns instead.

  For route middleware sanitizing errors for public and embedded endpoints: their `try`/`catch` around the handler
  cannot see these errors, because a streaming response body runs after the handler has returned.

  `response` may be a [[StreamingResponse]] or a Ring response map whose `:body` is one; anything else is returned
  unchanged."
  [response error-response-fn]
  (cond
    (instance? StreamingResponse response)
    (let [^StreamingResponse response response]
      (->StreamingResponse (.f response)
                           (assoc (.options response) :error-response-fn error-response-fn)
                           (.donechan response)))

    (and (map? response)
         (instance? StreamingResponse (:body response)))
    (update response :body with-error-response-fn error-response-fn)

    :else
    response))

;;;; Malli schema for StreamingResponse

(defn streaming-response-schema
  "Malli schema for a streaming HTTP response that will contain JSON matching `content-schema`.

  At runtime, validates that the response is a StreamingResponse instance.
  WARNING: DOES NOT VALIDATE the actual data being streamed at runtime. For OpenAPI documentation, uses `content-schema`
  to describe the JSON response body.

  Example:
    (api.macros/defendpoint :post \"/query\"
      :- (server/streaming-response-schema
           [:map
            [:data [:map [:cols sequential?] [:rows sequential?]]]
            [:row_count :int]])
      ...)"
  [content-schema]
  [:fn
   {:openapi/response-schema content-schema
    :description             "Streaming JSON response"
    :error/message           "Non-streaming response returned from streaming endpoint"}
   #(instance? StreamingResponse %)])
