(ns metabase.mcp.v2.common
  "The v2 MCP tools' shared response conventions: the MCP response channels, the teaching-error
   taxonomy, and message-shaping helpers. Sibling namespaces own the other shared machinery as
   their first consumers land it (`v2.resolve` for id resolution, `v2.write` for `_write`
   dispatch, `v2.queries` for the query pipeline). Tool namespaces add domain logic only and
   never re-derive these shapes.

   Scope-binding rule: scopes are never renamed. Issued OAuth tokens carry literal strings (a
   token holding `agent:question:create` satisfies no other name), so renaming one strands every
   existing token. Add new leaf scopes for net-new capability; never rename."
  (:require
   [clojure.string :as str]
   [metabase.channel.urls :as channel.urls]
   [metabase.mcp.v2.message :as message]
   [metabase.mcp.v2.projections :as projections]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (org.apache.commons.text.similarity LevenshteinDistance)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Response channels ---------------------------------------------

;; JSON-RPC error codes recorded as `mcp_tool_call_log.error_code` for failed tool calls.
(def error-code-invalid-request
  "JSON-RPC -32600: request rejected before dispatch (e.g. insufficient scope)." -32600)
(def error-code-method-not-found
  "JSON-RPC -32601: unknown or disabled tool." -32601)
(def error-code-invalid-params
  "JSON-RPC -32602: invalid arguments, including teaching errors and not-found." -32602)
(def error-code-internal
  "JSON-RPC -32603: unexpected server-side failure." -32603)

(def error-categories
  "What went wrong in a failed tool call, recorded as `mcp_tool_call_log.error_category` beside the JSON-RPC
   `error_code`. The code says only how the protocol answered, and almost every caller mistake answers -32602, so the
   category is what tells a schema miss from a query the warehouse rejected. Stored values are the names with `_` for
   `-`; keep them stable: `v_mcp_tool_calls` exposes them as stored, and the analytics frontend labels them.

   - `:invalid-arguments`   the arguments fail the tool's schema or could not be decoded
   - `:invalid-usage`       the arguments are well formed but the tool refuses them (conflicting or inapplicable
                            options, an unknown field path, an invalid change)
   - `:invalid-query`       the query could not be built, repaired or validated before it ran
   - `:query-failed`        the query ran and the database or query processor returned an error
   - `:not-found`           the entity doesn't exist or the caller can't read it
   - `:permission-denied`   the user or their groups may not do this
   - `:insufficient-scope`  the token lacks the scope the tool needs
   - `:feature-unavailable` the instance lacks the feature or setting the tool needs
   - `:unsupported-client`  the client lacks an extension the tool needs
   - `:unknown-tool`        no tool has that name
   - `:internal-error`      an unexpected server-side failure"
  #{:invalid-arguments :invalid-usage :invalid-query :query-failed :not-found :permission-denied
    :insufficient-scope :feature-unavailable :unsupported-client :unknown-tool :internal-error})

(mu/defn error-category->db :- :string
  "The `mcp_tool_call_log.error_category` value for `category`, one of [[error-categories]]."
  [category :- (into [:enum] error-categories)]
  (str/replace (name category) "-" "_"))

(defn- error-code->category
  "The category of an error answered with JSON-RPC `code` when nothing more specific is known."
  [code]
  (condp = code
    error-code-invalid-request  :permission-denied
    error-code-method-not-found :unknown-tool
    error-code-invalid-params   :invalid-usage
    :internal-error))

(defn- text-content
  ([text]
   (text-content {:content [{:type "text"}]} text))
  ([content text]
   ;; Retain the message so client formatting does not parse the rendered JSON.
   (-> content
       (assoc-in [:content 0 :text] (message/render text))
       (vary-meta assoc ::message text))))

(defn render-content
  "Render a helper-built result's text with [[message/render]] `options`, preserving all other response fields.
  Results built without [[success-content]] or [[error-content]] pass through unchanged."
  [result options]
  (if-let [text (::message (meta result))]
    (assoc-in result [:content 0 :text] (message/render text options))
    result))

(defn error-content
  "Return MCP error content with rendered `message`, and an internal `::error-code` and `::error-category` (one of
   [[error-categories]]) for usage logging. The default code is [[error-code-internal]], and the default category
   follows from the code. The registry removes both before sending the response."
  ([message] (error-content message error-code-internal))
  ([message code] (error-content message code (error-code->category code)))
  ([message code category]
   (assoc (text-content message) :isError true ::error-code code ::error-category category)))

(defn success-content
  "Return MCP content with self-contained `text` and optional `structured` data.
   Render messages and strings with [[message/render]]; encode other values inside a [[message/data]] boundary.
   Include `structured` only for a concrete programmatic consumer, such as an MCP Apps iframe.
   It must faithfully mirror the text because clients may pass only that channel to the model.
   Keep untrusted instance content in the text channel, where data boundaries and escaping protect it."
  ([text] (success-content text nil))
  ([text structured]
   (cond-> (text-content (if (or (message/message? text) (string? text))
                           text
                           (message/data text)))
     (some? structured) (assoc :structuredContent structured))))

(def mcp-apps-meta-key
  "The `_meta` key MCP Apps credentials ride on, private to the host and never shown to the model.

  Named here rather than inline because two places must agree on it: the tool that puts a credential there, and
  the redaction that strips it before the result reaches an eval trace."
  :com.metabase/mcp-apps)

(defn redact-mcp-apps-meta
  "`result` with the private MCP Apps `_meta` block removed.

  A credential in a tool result is a live authenticator for the /api/dataset surface. Recording one verbatim
  parks it in trace files and the superuser-readable ai-tracing API, where it outlives its five-minute window
  in backups and log shipping. v1 strips the same channel before tracing
  (`metabase.mcp.resources/redact-ui-credential`); the transport's HTML scrub covers `resources/read` bodies
  and does not reach tool results."
  [result]
  (cond-> result
    (map? (:_meta result)) (update :_meta dissoc mcp-apps-meta-key)))

;;; ------------------------------------------------ Message helpers ----------------------------------------------

(defn- shortened-string
  [s limit]
  (if (> (count s) limit)
    (str (message/string-prefix s limit) "…")
    s))

(defn- fits?
  [x limit]
  (<= (count (message/render x)) limit))

(defn- message-with-shortened-arg
  "Message `m` with its `i`th argument, a string, cut to the most characters (and an ellipsis) that let `m` render
   within `limit`, or to just the ellipsis when none do."
  [m i limit]
  (let [s       (get-in m [:args i])
        with-at #(assoc-in m [:args i] (str (message/string-prefix s %) "…"))]
    ;; Rendering never shrinks as characters are kept, so binary search for the most that fit.
    (loop [lo 0, hi (dec (count s))]
      (if (< lo hi)
        (let [mid (quot (+ lo hi 1) 2)]
          (if (fits? (with-at mid) limit)
            (recur mid hi)
            (recur lo (dec mid))))
        (with-at lo)))))

(defn- message-with-shortened-args
  "Message `m` with its string arguments shortened, longest first, until it renders within `limit`, or nil when even
   all of them shortened to an ellipsis don't fit."
  [m limit]
  (let [longest-first (->> (:args m)
                           (keep-indexed (fn [i arg] (when (and (string? arg) (> (count arg) 1)) i)))
                           (sort-by #(- (count (get-in m [:args %])))))
        shortest      (reduce #(assoc-in %1 [:args %2] "…") m longest-first)]
    (when (fits? shortest limit)
      (loop [m m, [i & more] longest-first]
        (if (fits? m limit)
          m
          (recur (message-with-shortened-arg m i limit) more))))))

(mu/defn ellipsize :- [:or :string ::message/message]
  "`x` shortened to fit `limit`, with `…` marking each cut. A message stays a message, rendering within `limit`
   characters, or `limit` + 2 when a quoted value is cut; anything else becomes its string, cut to `limit` characters
   plus `…`."
  [x     :- ::message/value
   limit :- nat-int?]
  (cond
    (not (message/message? x)) (shortened-string (str x) limit)
    (fits? x limit)            x
    :else                      (or (message-with-shortened-args x limit)
                                   (message/truncate x limit))))

(defn- joined-message
  "One message of `parts`, each cleaned unless it is raw or a message, joined pairwise by `join-two`."
  [join-two parts]
  (let [parts (vec parts)]
    (case (count parts)
      0 (message/msg [""])
      1 (message/msg ["%s"] (first parts))
      ;; Halving keeps the nesting, and so the rendering's recursion, logarithmic in the number of parts.
      (let [half (quot (count parts) 2)]
        (join-two (joined-message join-two (subvec parts 0 half))
                  (joined-message join-two (subvec parts half)))))))

(mu/defn list-message :- ::message/message
  "A message of `items` separated by commas, each cleaned unless it is raw or a message."
  [items :- [:sequential ::message/value]]
  (joined-message #(message/msg ["%s, %s"] %1 %2) items))

(mu/defn lines-message :- ::message/message
  "A message of `items`, one per line, each cleaned unless it is raw or a message."
  [items :- [:sequential ::message/value]]
  (joined-message #(message/msg ["%s" "%s"] %1 %2) items))

(defn append-lines
  "Append message `lines` to a result built by [[success-content]], preserving its other fields."
  [content lines]
  (if (seq lines)
    (text-content content (lines-message (cons (::message (meta content)) lines)))
    content))

(defn- semicolon-list-message
  [items]
  (joined-message #(message/msg ["%s; %s"] %1 %2) items))

(defn- humanized-message
  "Render humanized `errors` for [[humanize-detail]] and [[mu-humanize-detail]].

   Treat a vector of strings as messages for one value when `vector-of-messages?` is true, or as errors
   at separate positions when false."
  [errors vector-of-messages?]
  (cond
    (map? errors)
    (semicolon-list-message (map (fn [[k v]] (message/msg ["%s: %s"] (u/qualified-name k)
                                                          (humanized-message v vector-of-messages?)))
                                 errors))

    (and vector-of-messages? (sequential? errors) (every? string? errors))
    (list-message errors)

    (vector? errors)
    (semicolon-list-message (keep-indexed (fn [i v]
                                            (when (some? v)
                                              (message/msg ["[%d] %s"] i (humanized-message v vector-of-messages?))))
                                          errors))

    (sequential? errors)
    (list-message (map #(humanized-message % vector-of-messages?) errors))

    :else
    (message/msg ["%s"] (str errors))))

(defn humanize-detail
  "Format a [[malli.error/humanize]] explanation as one line.

   Messages use `path: expectation`, with paths and expectations cleaned. Collection positions are labelled `[i]`,
   and entries without errors are omitted. A sequence of strings holds alternative messages for one value
   and has no position labels. Use [[mu-humanize-detail]] for [[metabase.util.malli.humanize/humanize]] output."
  [errors]
  (humanized-message errors true))

(defn mu-humanize-detail
  "Format a [[metabase.util.malli.humanize/humanize]] explanation as one line.

   Vectors hold errors by position, even when their elements are strings. Lists hold several errors for one value,
   such as failed branches of an `:or`, and join without adding position labels. The query pipeline uses this format
   for structural validation errors. Use [[humanize-detail]] for Malli's own output."
  [errors]
  (humanized-message errors false))

;;; ------------------------------------------------ Teaching errors -----------------------------------------------

(mu/defn message-ex-info :- (ms/InstanceOfClass clojure.lang.ExceptionInfo)
  "An `ex-info` whose exception message is the rendering of `msg`, with `data` plus `msg` under `::message` as its
   `ex-data`, and optional `cause`."
  ([msg  :- ::message/message
    data :- [:maybe ms/ExceptionData]]
   (message-ex-info msg data nil))
  ([msg   :- ::message/message
    data  :- [:maybe ms/ExceptionData]
    cause :- [:maybe (ms/InstanceOfClass Throwable)]]
   (ex-info (message/render msg) (assoc data ::message msg) cause)))

(defn throw-teaching-error
  "Throw a caller-facing `ex-info` for `msg`, a message or a string: a complete sentence naming the fix. `data` is
   merged over `{:status-code 400}`; an `::error-category` in it (one of [[error-categories]]) overrides the category
   usage logging infers. A message is thrown as a [[message-ex-info]]; a string is the exception message.
   Surfaced to the MCP client as `isError` content by [[->mcp-error-content]]."
  ([msg] (throw-teaching-error msg nil))
  ([msg data]
   (if (message/message? msg)
     (throw (message-ex-info msg (merge {:status-code 400} data)))
     (throw (ex-info msg (merge {:status-code 400} data))))))

(def ^:private not-found-nouns
  "The server text naming each model keyword's entity type in a not-found error."
  {:model/Card               (message/raw "Card")
   :model/Collection         (message/raw "Collection")
   :model/Dashboard          (message/raw "Dashboard")
   :model/Database           (message/raw "Database")
   :model/Document           (message/raw "Document")
   :model/Field              (message/raw "Field")
   :model/Measure            (message/raw "Measure")
   :model/NativeQuerySnippet (message/raw "NativeQuerySnippet")
   :model/Pulse              (message/raw "Pulse")
   :model/Segment            (message/raw "Segment")
   :model/Table              (message/raw "Table")
   :alert                    (message/raw "alert")
   :collection               (message/raw "collection")
   :subscription             (message/raw "subscription")})

(defn throw-insufficient-scope!
  "Throw a 403 with caller-facing message `msg`, marked as a refusal for want of `required-scope` so the registry
   answers it as a scope denial rather than an `isError` result."
  [msg required-scope]
  (throw (message-ex-info msg {:status-code     403
                               ::error-code     error-code-invalid-request
                               ::required-scope required-scope})))

(defn throw-not-found
  "Throw the collapsed not-found teaching error for `model`, a server-declared model keyword, and the caller's `id`.
   Deliberately identical for \"doesn't exist\" and \"exists but not readable\", so responses never form an
   existence oracle across the permission boundary."
  [model id]
  (throw-teaching-error (message/msg ["%s %s not found — it may not exist, or you may not have access to it."]
                                     ;; A keyword missing from the map is quoted, like any value not known to be ours.
                                     (get not-found-nouns model (name model))
                                     id)
                        {:status-code 404}))

(defn- status-code->error-category
  [status-code]
  (condp contains? status-code
    #{401 403} :permission-denied
    #{402}     :feature-unavailable
    #{404}     :not-found
    :invalid-usage))

(defn- caller-facing-error-category
  "The category of caller-facing exception `e`: an explicit `::error-category` in its `ex-data`, else what its data
   says: a scope refusal, a query the agent-lib pipeline rejected, or its `:status-code`. A pipeline rejection with a
   403 is a query that the user may not run, so its status decides. A query the database failed is tagged
   `:query-failed` where the tool turns the failure into a teaching error."
  [e]
  (let [{::keys [error-category required-scope error-code] :keys [agent-error? status-code]} (ex-data e)]
    (cond
      error-category error-category
      required-scope :insufficient-scope
      (and agent-error? (not= 403 status-code)) :invalid-query
      status-code    (status-code->error-category status-code)
      :else          (error-code->category error-code))))

(defn- status-code->error-code
  [status-code]
  (cond
    (contains? #{401 402 403 409} status-code) error-code-invalid-request
    (contains? #{400 404} status-code)         error-code-invalid-params
    :else                                      error-code-internal))

(def ^:private client-error-status-codes
  "Status codes that mark an exception as deliberately caller-facing — its message is safe to
   return. Everything else is an internal failure whose message may embed SQL, schema, or
   connection detail. 402 (missing premium feature) and 409 (conflict) are included because their
   messages name the missing feature or clashing state — information the agent needs to recover."
  #{400 401 402 403 404 409})

(defn- caller-facing-error-code
  "The JSON-RPC error code for `e` when it is deliberately caller-facing (an explicit
   `::error-code` other than internal, or a client 4xx `:status-code` in `ex-data`), else nil."
  [e]
  (let [{::keys [error-code] :keys [status-code]} (ex-data e)]
    (or (when (and error-code (not= error-code error-code-internal)) error-code)
        (when (contains? client-error-status-codes status-code)
          (status-code->error-code status-code)))))

(def ^:private schema-failure-types
  "The `metabase.util.malli.fn` failure types. These are server-side bugs, not caller mistakes, but a bug
   with a name is a one-call diagnosis instead of a blind retry loop — see GHY-4502."
  #{:metabase.util.malli.fn/invalid-input :metabase.util.malli.fn/invalid-output})

(defn- schema-failure-message
  "A caller-facing message for a `mu/defn` schema failure, or nil when `e` is not one.

   Names the function either way. The humanization is included ONLY for `::invalid-input`, where it
   describes the caller's own argument echoed back at them. An `::invalid-output` humanization
   describes SERVER-produced data — `me/humanize` embeds offending values (\"disallowed key, got: 177\"),
   so echoing one could hand the caller a row they have no right to read.

   `:value` is never touched: it holds the whole argument or return value."
  [e]
  (let [{:keys [type fn-name humanized]} (ex-data e)]
    (when (contains? schema-failure-types type)
      (if (= type :metabase.util.malli.fn/invalid-input)
        (message/msg [(str "Server-side schema check failed in %s: %s. This is "
                           "a bug in Metabase, not something to retry — report it.")]
                     (str fn-name) (humanize-detail humanized))
        (message/msg [(str "Server-side schema check failed in %s (on its return value). "
                           "This is a bug in Metabase, not something to retry — report it.")]
                     (str fn-name))))))

(def ^:private internal-error
  (message/msg ["Internal error"]))

(mu/defn exception-message :- [:maybe [:or :string ::message/message]]
  "The message of exception `e`: the message [[message-ex-info]] stored in its `ex-data` while its exception message
   is still that message's rendering, else its exception message string, or nil when it has neither."
  [e :- (ms/InstanceOfClass Throwable)]
  (let [stored (::message (ex-data e))
        text   (ex-message e)]
    (if (and stored (or (nil? text) (= text (message/render stored))))
      stored
      text)))

(defn- caller-facing-message
  "The message of caller-facing exception `e` ([[exception-message]]), else the internal-error message."
  [e]
  (or (exception-message e) internal-error))

(defn caller-safe-error-message
  "The message for `e` in a JSON-RPC error response, sanitized as [[->mcp-error-content]] sanitizes tool content: a
   deliberately caller-facing `e`'s [[exception-message]], a schema failure's message naming the function, or else
   the \"Internal error\" message. Logs any `e` that isn't caller-facing."
  [e]
  (cond
    (caller-facing-error-code e) (caller-facing-message e)
    (schema-failure-message e)   (do
                                   (log/error e "Schema check failed dispatching MCP v2 request")
                                   (schema-failure-message e))
    :else                        (do
                                   (log/error e "Unhandled error dispatching MCP v2 request")
                                   internal-error)))

(defn ->mcp-error-content
  "Convert a caught exception into MCP error content, and the single point where an exception
   message is judged safe to return. Only deliberately caller-facing errors surface their
   message: an explicit `::error-code` (other than internal) or a client (4xx) `:status-code`
   in `ex-data` — teaching errors, not-found, scope denials. Every other exception — incidental
   `ex-info`s from libraries (whose messages may embed SQL or connection detail), 5xx
   invariants, and non-`ex-info` failures like JDBC or NPE — becomes a generic internal error;
   the real exception is logged server-side for debugging but never returned to the client."
  [e]
  (if-let [code (caller-facing-error-code e)]
    (error-content (caller-facing-message e) code (caller-facing-error-category e))
    (if-let [message (schema-failure-message e)]
      (do
        (log/error e "Schema check failed dispatching MCP v2 tool call")
        (error-content message error-code-internal))
      (do
        (log/error e "Unhandled error dispatching MCP v2 tool call")
        (error-content internal-error error-code-internal)))))

;;; ------------------------------------------------ Response shaping ----------------------------------------------

(def ^:private ^LevenshteinDistance levenshtein
  (LevenshteinDistance/getDefaultInstance))

(defn- nearest-paths
  [^String path catalog]
  (->> catalog
       (sort-by #(.apply levenshtein path ^String %))
       (take 3)))

(defn- add-path
  "Merge one path (a vector of segments) into the selection tree. `::all` marks a
   whole-subtree selection; it absorbs any narrower path at the same node, in either
   insertion order, so `[\"parameters\" \"parameters.name\"]` selects all of `parameters`."
  [tree segs]
  (cond
    (= ::all tree) ::all
    (empty? segs)  ::all
    :else          (update tree (first segs) #(add-path (or % {}) (rest segs)))))

(defn- paths->tree
  [paths]
  (reduce (fn [tree path] (add-path tree (str/split path #"\.")))
          {}
          paths))

(defn- select-tree
  [node tree]
  (cond
    (= ::all tree)     node
    ;; Arrays are item-relative: apply the selection to every item.
    (sequential? node) (mapv #(select-tree % tree) node)
    (map? node)        (into {}
                             (keep (fn [[seg subtree]]
                                     (let [k (keyword seg)]
                                       (cond
                                         (contains? node k) [k (select-tree (get node k) subtree)]
                                         ;; A named leaf answers even when the compact projection
                                         ;; dropped it as nil: `{"cache_ttl": null}` says "not set",
                                         ;; where `{}` reads as "not a readable field". A deeper
                                         ;; path stays dropped — answering `last_run.status` with
                                         ;; `{"last_run": {"status": null}}` would claim a run.
                                         (= ::all subtree) [k nil]))))
                             tree)
    :else              node))

(defn- valid-path?
  "A requested path is valid when it is a catalog entry or a segment-aligned prefix of one
   (selecting a whole subtree)."
  [path catalog]
  (boolean (some #(or (= % path) (str/starts-with? % (str path "."))) catalog)))

(defn select-fields
  "Narrow `response-map` (the permission-filtered built response for one item of `type`,
   never a raw model row) to the requested `fields` dot-paths. Paths are validated against
   `type`'s catalog; an unknown path is a teaching error naming the nearest valid paths. A valid
   path the row has no value for comes back as null, so the answer never reads as an unsupported
   field. `fields` is mutually exclusive with `response_format` and `include` — the caller passes
   what was present and combining them is a teaching error."
  ([type response-map fields]
   (select-fields type response-map fields nil))
  ([type response-map fields {:keys [response-format include]}]
   (when (or response-format include)
     (throw-teaching-error (message/msg ["Use \"fields\" OR \"response_format\"/\"include\", not both."])))
   (when (empty? fields)
     (throw-teaching-error (message/msg ["\"fields\" must name at least one path."])))
   (let [catalog (or (projections/catalog type)
                     (throw-teaching-error (message/msg ["\"fields\" is not supported for type %s."]
                                                        (name type))))]
     (doseq [path fields]
       (when-not (valid-path? path catalog)
         (throw-teaching-error (message/msg ["Unknown field path %s for type %s. Nearest valid paths: %s."]
                                            path
                                            (name type)
                                            (list-message (nearest-paths path catalog))))))
     (select-tree response-map (paths->tree fields)))))

(defn response-format
  "Read `:response_format` from tool arguments: `:concise` (default) or `:detailed`; anything
   else is a teaching error."
  [args]
  (case (get args :response_format)
    (nil "concise") :concise
    "detailed"      :detailed
    (throw-teaching-error (message/msg ["Invalid response_format %s — use \"concise\" or \"detailed\"."]
                                       (get args :response_format)))))

;;; ------------------------------------------------ List envelopes ------------------------------------------------

(defn- total-message
  "`total` as a message, read as a lower bound when `total-floor?`."
  [total total-floor?]
  (if total-floor?
    (message/msg ["at least %d"] total)
    (message/msg ["%d"] total)))

(defn truncation-line
  "The steering message appended to a truncated list response: names the narrowing `param` (a
   server-declared argument keyword) when one narrows this list, and always the next offset.
   Returns nil when the page isn't truncated (or `total` is unknown). `:returned` is the actual
   page size — the caller's ground truth, e.g. `(count data)` — not derived arithmetically, since
   a post-fetch drop (a stale index hit, an unreadable row) can leave a page shorter than
   `limit`/`total`/`offset` alone would predict. `:total-floor?` marks `total` as a lower bound
   rather than an exact count — e.g. a search total capped at the ranking limit — so the sentence
   reads \"at least N\"."
  ;; A list with nothing to narrow by still has to say more exists — without a line the caller
  ;; reads a truncated page as the whole set.
  [{:keys [param offset limit total total-floor? returned]}]
  (let [offset (or offset 0)]
    (when (and total limit (< (+ offset limit) total))
      (let [total-phrase (total-message total total-floor?)
            next         (+ offset limit)]
        (if param
          (message/msg ["Returned %d of %s — narrow with %s, or continue with `offset: %d`."]
                       returned total-phrase (name param) next)
          (message/msg ["Returned %d of %s — continue with `offset: %d`."]
                       returned total-phrase next))))))

(defn- empty-page-line
  "The steering message for a page that returned nothing while `total` says matches exist.
   [[truncation-line]] only fires on arithmetic truncation, so an offset at or past the end — or a
   page whose every row was dropped after the count — otherwise carries no line at all, and an
   empty `data` reads as \"nothing matches\" rather than \"nothing *here*\". Nil when `total` is
   unknown or genuinely zero: that envelope already says it."
  [{:keys [offset total total-floor?]}]
  (when (and total (pos? total))
    (let [total-phrase (total-message total total-floor?)]
      (if (pos? (or offset 0))
        (message/msg ["No results at offset %d — %s available; page back with a smaller \"offset\"."]
                     offset total-phrase)
        ;; offset 0 with a positive total: the matches were counted, then dropped downstream
        ;; (a stale index hit, a row gone unreadable). Paging cannot help, so don't suggest it.
        (message/msg ["Returned 0 of %s — the matches found are no longer readable or have been removed."]
                     total-phrase)))))

(defn list-envelope
  "The literal list-response envelope `{:data … :returned … :total?}`. `total` is included
   when known (offset pagination over the app db usually can count)."
  ([data] (list-envelope data nil))
  ([data total]
   (cond-> {:data data :returned (count data)}
     (some? total) (assoc :total total))))

(defn list-content
  "Build the MCP success content for a list response: the envelope (compact JSON) in the text
   block, with a steering line appended. `data` is already the page; `opts` carries
   `:offset`/`:limit`, an optional `:param` naming what narrows this list, and an optional
   `:empty-hint` message — the domain reason a genuinely empty result set (`total` 0) is empty, never an
   override of a computed line. Text-only — list data never rides `structuredContent` by reflex."
  [data total {:keys [empty-hint offset] :as opts}]
  (let [envelope (list-envelope data total)
        opts     (assoc opts :total total :returned (count data))
        ;; The two empty-page sentences answer different questions, so `:empty-hint` is gated on a
        ;; zero total rather than merely losing a race with [[empty-page-line]]: telling someone who
        ;; paged past the end "nothing is visible to you" would be factually false. The offset is
        ;; part of that gate, not just the total: [[empty-page-line]] declines at `total` 0 for any
        ;; offset, so without it a caller who paged past the end of an empty list still reads the
        ;; hint as the reason.
        line     (if (empty? data)
                   (or (empty-page-line opts)
                       (when (and (= 0 total) (not (pos? (or offset 0)))) empty-hint))
                   (truncation-line opts))]
    (success-content (if line
                       (message/msg ["%s" "%s"] (message/data envelope) line)
                       envelope))))

;;; ------------------------------------------------- Frontend URLs ------------------------------------------------

(defn frontend-url
  "Prefix a `channel.urls` relative `path` with the configured site URL, returning it relative
   when site-url is unset so a tool never emits an absolute URL with an empty host. Always build
   a tool's `:url` this way — `channel.urls`' own `*-url` fns interpolate site-url directly and
   render `nil` as the literal string \"null\", which site-url is whenever it is unconfigured or
   fails validation."
  [path]
  (let [base (channel.urls/site-url)]
    (if (str/blank? base)
      path
      (str base path))))

;;; ------------------------------------------------ Shared schemas ------------------------------------------------

(def card-display-values
  "Visualization types a card (or an MCP Apps visualization) can render as. `list` is the model list
   view — one of the two displays the model editor offers, so a tool that omits it can neither build
   a list-view model nor leave one alone when updating it."
  ["table" "list" "bar" "line" "pie" "scatter" "area" "row" "combo" "pivot"
   "scalar" "smartscalar" "gauge" "progress" "funnel" "map" "waterfall" "sankey"])

(def card-display-enum
  "[[card-display-values]] as an undescribed Malli enum."
  (into [:enum] card-display-values))
