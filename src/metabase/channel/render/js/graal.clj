(ns metabase.channel.render.js.graal
  "The GraalVM metabase.channel.render.js.protocol/StaticVizRenderer runs all static-viz JS inside a
  GraalVM native-image isolate (separate VM, separate heap) under `SandboxPolicy/UNTRUSTED`, so CPU/heap
  limits and speculative-execution mitigations are enforced by the VM. Requires the `js-isolate-community`
  artifact on the classpath.

  One ref-counted isolate `Engine` (see [[shared-untrusted-engine]]) is shared by two kinds of context
  that never mix taints:

  - the *builtin* context (pooled, full static-viz bundle) renders built-in charts and only ever evaluates
    our own bundle;
  - a *plugin* context (slim custom-viz bundle) is the only place untrusted third-party custom-viz plugin
    JS runs. Each plugin render gets a fresh one, closed when the render ends, so nothing a plugin leaves
    behind reaches another render — see [[chart-with-custom-viz*]].

  Contexts on a shared engine have isolated global scopes (a plugin can't see another context's globals)
  while sharing the engine's parsed-source code cache. A context is held exclusively per render, and all
  rendering is globally serialized (see [[render-lock]]) — one render at a time, builtin or plugin."
  (:require
   [clojure.java.io :as io]
   [metabase.analytics-interface.core :as analytics]
   [metabase.channel.render.js.common :as common]
   [metabase.channel.render.js.protocol :as js.protocol]
   [metabase.config.core :as config]
   [metabase.util :as u]
   [metabase.util.i18n :refer [trs]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.pool :as u.pool])
  (:import
   (io.aleph.dirigiste Pool)
   (java.io OutputStream)
   (org.graalvm.polyglot Context Engine HostAccess PolyglotException SandboxPolicy Source Value)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------ evaluation helpers -----------------------------------------

(defn- load-js-string
  "Load a string literal source into the js context. The script's completion value (and a thrown value) cross to
  the host unchecked, so untrusted plugin bundles go through [[eval-untrusted!]] instead; this is for trusted js."
  [^Context context ^String string-src ^String src-name]
  (.eval context (.buildLiteral (Source/newBuilder "js" string-src src-name))))

(defn load-resource
  "Load a JS classpath resource into `context` as a *literal* `Source` (content, not URL-backed).
  It's needed for the `SandboxPolicy/UNTRUSTED` context"
  [^Context context ^String source-path]
  (if-let [resource (io/resource source-path)]
    (load-js-string context (slurp resource) source-path)
    (throw (ex-info (trs "Javascript resource not found: {0}" source-path)
                    {:source source-path}))))

(defn- execute-fn-name
  "Execute the global js function named `js-fn-name` in `context` with `args`. Not thread-safe on its own
  — a context is held exclusively per render by the pool (see [[call-js]]). Both the lookup and the result cross to
  the host unchecked, so renders go through [[call-string]] / [[call-void]] instead; this is for trusted js."
  ^Value [^Context context js-fn-name & args]
  (let [fn-ref (.eval context "js" js-fn-name)]
    (assert (.canExecute fn-ref) (str "cannot execute " js-fn-name))
    (.execute fn-ref (into-array Object args))))

(def ^:private max-result-chars
  "Ceiling on the length of a string a render returns from the isolate. The isolate's heap cap bounds what the guest
  can build, but a string `Value` is copied to the host heap the moment the guest returns it, then JSON-decoded and
  (for svg) parsed into a Batik DOM — copies the isolate's caps don't cover. Chart svg is well under 1 MB; the
  headroom is for plugins that inline `data:` images."
  (* 16 1024 1024))

(def ^:private ^String guard-global
  "Name of the global the guard is published under (see [[guard-install-js]])."
  "__metabaseStaticVizGuard")

(def ^:private guard-codes
  "What a non-zero number returned by the guard (see [[guard-install-js]]) means."
  {1 :not-a-function, 2 :not-a-string, 3 :result-too-large, 4 :guest-threw})

(def ^:private ^String guard-install-js
  "Source of a script that installs the *guard*: the only code through which the host calls into, or evaluates
  untrusted code in, a context. Installed by [[install-guard!]] right after our bundle loads and before any plugin
  runs, on a non-writable, non-configurable global a plugin can neither replace nor redefine.

  The host only ever gets back a string primitive of at most `max` characters, or a small number — see
  [[guard-codes]]. Plugin failures become codes rather than exceptions because a thrown value's message would cross
  to the host unbounded; `typeof` and a string primitive's own `length` are the only checks and neither consults
  anything guest code can patch. `eval` and `Reflect.apply` are captured so a plugin can't redirect bundle
  evaluation or break every call by patching the array iterator that a spread would use.

  Why the guest and not the engine: a string `Value` is copied to the host heap the moment the guest returns it,
  before any host code runs; GraalJS's `js.string-length-limit` is experimental and rejected under
  `SandboxPolicy/UNTRUSTED`; and `sandbox.MaxHeapMemory` doesn't bound the transfer — `a + b` is a lazy tree that
  is only flattened on the way out (a 256M-char one under a 32 MB cap took the JVM down). `length` is exact for a
  lazy tree without flattening it.

  `FinalizationRegistry` is deleted because its callbacks run after the guard's call returns, outside its
  `try`/`catch`, so their throw would reach the host unbounded. Promise jobs, the only other work that runs then,
  swallow their throws."
  (str "(() => {"
       "  delete globalThis.FinalizationRegistry;"
       "  const evalFn = eval, apply = Reflect.apply;"
       "  const OK = 0, NOT_A_FUNCTION = 1, NOT_A_STRING = 2, TOO_LARGE = 3, THREW = 4;"
       "  const call = (name, max, ...args) => {"
       "    try {"
       "      const fn = globalThis.MetabaseStaticViz?.[name];"
       "      if (typeof fn !== 'function') return NOT_A_FUNCTION;"
       "      const s = apply(fn, undefined, args);"
       "      if (max < 0) return OK;"
       "      if (typeof s !== 'string') return NOT_A_STRING;"
       "      if (s.length > max) return TOO_LARGE;"
       "      return s;"
       "    } catch (_) {"
       "      return THREW;"
       "    }"
       "  };"
       "  const evalScript = (source) => {"
       "    try { evalFn(source); return OK; } catch (_) { return THREW; }"
       "  };"
       "  Object.defineProperty(globalThis, '" guard-global "', {"
       "    value: Object.freeze({ call, evalScript }), writable: false, configurable: false, enumerable: false"
       "  });"
       "})()"))

(defn- install-guard!
  "Install the guard (see [[guard-install-js]]) into `context`. Must run before any untrusted code does."
  [^Context context]
  (.eval context "js" guard-install-js)
  nil)

(defn- guard-fn
  "The guard's `fn-name` function in `context`, read off the non-writable global it was published on."
  ^Value [^Context context ^String fn-name]
  (let [guard (.getMember (.getBindings context "js") guard-global)]
    (assert (and guard (.hasMember guard fn-name)) (str "guard not installed in this context"))
    (.getMember guard fn-name)))

(defn- guard-result
  "The string a guard call returned, or nil for a void call; throws when the guard reported a failure code (see
  [[guard-codes]]). `what` names the call for the error."
  [^Value result ^String what]
  (cond
    (.isString result) (.asString result)
    (and (.isNumber result) (zero? (.asLong result))) nil
    :else (let [code   (when (.isNumber result) (.asLong result))
                reason (get guard-codes code :unexpected-result)]
            (throw (ex-info (trs "Static-viz call to {0} failed: {1}" what (name reason))
                            {:type ::guest-call-failed, :what what, :code code, :reason reason})))))

(defn- call-string
  "Call `MetabaseStaticViz.<fn-name>` in `context` with `args` through the guard and return its string result;
  throws if it isn't a string, exceeds [[max-result-chars]] (checked before it is copied to the host), or threw."
  ^String [^Context context ^String fn-name & args]
  (guard-result (.execute (guard-fn context "call") (into-array Object (list* fn-name max-result-chars args)))
                (str "MetabaseStaticViz." fn-name)))

(defn- call-void
  "Call `MetabaseStaticViz.<fn-name>` in `context` with `args` through the guard for its side effects; the result
  never crosses to the host. Throws if the function is missing or threw."
  [^Context context ^String fn-name & args]
  (guard-result (.execute (guard-fn context "call") (into-array Object (list* fn-name -1 args)))
                (str "MetabaseStaticViz." fn-name))
  nil)

(defn- eval-untrusted!
  "Evaluate untrusted `source` in `context` through the guard for its side effects; neither its completion value
  nor a thrown value crosses to the host. `src-name` names the code in guest stack traces via a `sourceURL`
  comment. Throws if the script threw."
  [^Context context ^String source ^String src-name]
  (guard-result (.execute (guard-fn context "evalScript") (object-array [(str source "\n//# sourceURL=" src-name)]))
                src-name)
  nil)

(defn- execute-fn
  "fn-ref should be an executable org.graalvm.polyglot.Value returned from a js engine. Invoke it with args."
  ^Value [^Value fn-ref & args]
  (assert (.canExecute fn-ref) "cannot execute function reference")
  (.execute fn-ref (object-array args)))

;;; ------------------------------------- untrusted isolate engine ----------------------------------------

(def ^:private ^OutputStream discarding-output-stream
  "Sink for untrusted-guest stdout/stderr — guest console output (ours or a plugin's) is not useful in
  server logs, plugin output is additionally untrusted, and `SandboxPolicy/UNTRUSTED` bounds it via
  `sandbox.Max*StreamSize` regardless."
  (OutputStream/nullOutputStream))

;;; ---- Isolate memory caps (fail closed, catchable) ----
;;;
;;; The isolate is a separate heap but runs in the *same OS process* as the JVM, so its native memory counts
;;; against the same pod/container.
(def ^:private max-isolate-memory
  "`engine.MaxIsolateMemory`: hard cap on the untrusted isolate's *whole* heap across every live context —
  a ceiling, not a reservation, and deliberately an overcommit: the (at most two) live contexts' per-
  context caps ([[max-heap-memory]]) sum above it, which is tolerable because rendering is globally
  serialized — see [[render-lock]]. If a pooled builtin + live plugin pair still pushes past this, the isolate
  fails closed (a resource-exhausted render → error card), never OOM-kills the pod. Must stay strictly
  above the per-context [[max-heap-memory]] (GraalVM requires it). These caps end once a render's result
  string crosses to the host: see [[max-result-chars]], [[metabase.channel.render.js.svg.checks]], and the
  raster-height limit in [[metabase.channel.render.js.svg]] for the host-side bounds."
  "512MB")

(def ^:private max-heap-memory
  "`sandbox.MaxHeapMemory`: per-context guest-heap cap. GraalVM requires it strictly below the engine-wide
  [[max-isolate-memory]]"
  "416MB")

(defn- new-untrusted-engine
  "Build the isolate `Engine` shared by every untrusted context. `engine.MaxIsolateMemory` caps the
  whole isolate heap and must exceed the per-context `sandbox.MaxHeapMemory` set in
  [[untrusted-context]], so the isolate fails closed below the cgroup ceiling instead of OOM-killing
  the pod."
  ^Engine []
  (.. (Engine/newBuilder (into-array String ["js"]))
      ;; A shared engine and its contexts must declare the same sandbox policy, so the engine sets UNTRUSTED
      ;; too — otherwise creating an UNTRUSTED context on it would fail the engine/context policy-match check.
      (sandbox SandboxPolicy/UNTRUSTED)
      (option "engine.MaxIsolateMemory" max-isolate-memory)
      (out discarding-output-stream)
      (err discarding-output-stream)
      (build)))

(def ^:private engine-lock (Object.))

(def ^:private shared-untrusted-engine
  "Atom holding `{:engine <Engine>, :refs <live context count>}`, or nil when no context is live. Guarded
  by [[engine-lock]]. The single UNTRUSTED isolate `Engine` is shared by every context, builtin or plugin:
  created with the first context ([[acquire-untrusted-engine!]]) and closed with the last
  ([[release-untrusted-engine!]]), so once the builtin pool and [[engine-keepalive-pool]] idle-shrink, the
  isolate's native heap (up to [[max-isolate-memory]]) is freed instead of pinned for the process lifetime. GraalVM reclaims neither
  engine nor contexts on GC, so the last release must close the engine explicitly to get the memory back."
  (atom nil))

(defn- acquire-untrusted-engine!
  "Return the shared UNTRUSTED isolate `Engine`, creating it with the first context. Bumps the ref count."
  ^Engine []
  (locking engine-lock
    (let [state (or @shared-untrusted-engine {:engine (new-untrusted-engine), :refs 0})]
      (reset! shared-untrusted-engine (update state :refs inc))
      (analytics/inc! :metabase-static-viz/isolate-contexts)
      (:engine state))))

(defn- release-untrusted-engine!
  "Drop a ref on the shared engine, closing it once the last context is gone."
  []
  (locking engine-lock
    (let [{:keys [^Engine engine refs]} @shared-untrusted-engine]
      (if (<= refs 1)
        (do (try (.close engine) (catch Exception _))
            (reset! shared-untrusted-engine nil))
        (swap! shared-untrusted-engine update :refs dec))
      (analytics/dec-gauge! :metabase-static-viz/isolate-contexts))))

(def ^:private max-cpu-time
  "`sandbox.MaxCPUTime` per render (reset before each one, so the render's own budget excludes a cold bundle parse).
  Bounds how long a runaway plugin holds the [[render-lock]]; the guest can't block without spinning, so CPU time
  tracks wall time. Also bounds a context's cold bundle parse."
  "30s")

(defn- untrusted-context
  "Create a `SandboxPolicy/UNTRUSTED` GraalVM isolate `Context` on `engine` (which must itself declare
  `SandboxPolicy/UNTRUSTED` — see [[new-untrusted-engine]]). The guest runs in a separate isolate heap
  with VM-enforced CPU/heap/AST limits, no host access, and no IO, so data must cross the boundary as
  JSON strings. Guest stdout/stderr go to the engine's discarding streams."
  ^Context [^Engine engine]
  (.. (Context/newBuilder (into-array String ["js"]))
      (engine engine)
      (sandbox SandboxPolicy/UNTRUSTED)
      ;; HostAccess/UNTRUSTED, not /NONE: the UNTRUSTED policy rejects /NONE (it still permits mutable
      ;; target-type mappings). /UNTRUSTED is the policy's purpose-built strictest host-access mode.
      (allowHostAccess HostAccess/UNTRUSTED)
      ;; allowAllAccess (the master switch that would enable all of the below at once) is false by default; UNTRUSTED forbids true.
      ;; allowHostClassLookup is false by default under SandboxPolicy/UNTRUSTED.
      ;; allowIO is disabled by default under SandboxPolicy/UNTRUSTED.
      ;; allowNativeAccess is false by default under SandboxPolicy/UNTRUSTED.
      ;; allowEnvironmentAccess is NONE (no host env vars) by default under SandboxPolicy/UNTRUSTED.
      ;; allowExperimentalOptions left at default false
      ;; MaxCPUTimeCheckInterval left at its ~10ms default
      (option "sandbox.MaxCPUTime" max-cpu-time)
      (option "sandbox.MaxHeapMemory" max-heap-memory)
      (option "sandbox.MaxASTDepth" "5000")
      (option "sandbox.MaxThreads" "1")         ; single-threaded isolate; allowCreateThread also defaults to false
      (option "sandbox.MaxOutputStreamSize" "16MB")
      (option "sandbox.MaxErrorStreamSize" "4MB")
      ;; sandbox.MaxStatements skipped (and thus its MaxStatementsIncludeInternal modifier): fragile to tune and the compute axis is already covered by MaxCPUTime et al.
      ;; sandbox.MaxStackFrames skipped too: runtime-recursion blowup surfaces as a contained guest error in the isolate.
      (build)))

;;; ------------------------------------ untrusted context generation -------------------------------------

(defn- destroy-untrusted-context!
  "Close an untrusted isolate context reaped or disposed by a pool and drop its ref on the shared
  untrusted engine (closing the engine — and freeing its isolate heap — with the last context)."
  [^Context context]
  (log/debug "static-viz: disposing untrusted isolate context")
  (try (.close context true) (catch Exception _))
  (release-untrusted-engine!))

(defn- generate-untrusted-context!
  "Cold-parse the bundle at `bundle-path` into a fresh isolate context on the shared untrusted engine
  (creating the engine with the first context); logged with timing because this is the dominant
  per-context cost and explains slow first/regenerated renders."
  ^Context [^String bundle-path]
  (common/assert-tests-not-initializing!)
  (let [timer          (u/start-timer)
        ^Engine engine (acquire-untrusted-engine!)]
    (try
      (let [context (untrusted-context engine)]
        (try
          (load-resource context bundle-path)
          (install-guard! context)
          (log/infof "static-viz: generated untrusted isolate context (cold-parsed %s) in %.0fms"
                     bundle-path (u/since-ms timer))
          context
          (catch Throwable t
            ;; a bundle-load failure would otherwise leak the freshly-built isolate; close it and rethrow
            ;; (the engine ref is dropped by the outer catch)
            (try (.close context true) (catch Exception _))
            (throw t))))
      (catch Throwable t
        (release-untrusted-engine!)
        (throw t)))))

;;; ---------------------------------------- untrusted context pools --------------------------------------

(def ^:private pool-key
  "Dirigiste pools are keyed; the key itself is arbitrary, it just has to be the same for every operation."
  :static-viz)

(def ^:private ^Pool untrusted-builtin-context-pool
  "Pool of one isolate context (full static-viz bundle) for rendering built-in static viz. After 10 idle
  minutes the pool shrinks to 0, closing the context (and, if no plugin render is running, the shared engine)."
  (u.pool/create-pool #(generate-untrusted-context! common/bundle-resource-path)
                      destroy-untrusted-context!
                      {:max-size 1, :idle-minutes 10}))

(def ^:private ^Pool engine-keepalive-pool
  "Pool of one ref on the shared engine, held by each fresh-context render ([[do-with-fresh-context]]) so the engine
  and its code cache outlive the render's own context. Without it, when the builtin pool is empty, every plugin
  render would create and close the engine and cold-parse the slim bundle (~770ms vs ~280ms warm). Freed 1–2 idle
  minutes after the last such render."
  (u.pool/create-pool acquire-untrusted-engine!
                      (fn [_engine] (release-untrusted-engine!))
                      {:max-size 1, :idle-minutes 1}))

(def ^:private render-lock
  "Serializes *all* static-viz rendering — builtin or plugin, at most one render at a time — so only one
  context allocates its peak heap at a time, which is what lets [[max-isolate-memory]] sit as low as it
  does. Bounds concurrency, not residency: the pools still keep their contexts warm between renders."
  (Object.))

(defn- sandbox-limit-label
  "Which sandbox limit killed a render, for the prometheus counter. Only the exception message
  distinguishes the heap cap from the CPU-time budget — the polyglot API exposes no more than the
  cancelled/resource-exhausted flags."
  [^PolyglotException e]
  (let [message (str (.getMessage e))]
    (cond
      (re-find #"(?i)heap" message)     "memory"
      (re-find #"(?i)cpu time" message) "cpu"
      :else                             "other")))

(defn- sandbox-limit-hit?
  "Whether `e` is a sandbox-limit hit (cancelled or resource-exhausted), which leaves the context permanently
  unusable."
  [^PolyglotException e]
  (or (.isCancelled e) (.isResourceExhausted e)))

(defn- record-sandbox-limit-hit!
  "Count and log a sandbox-limit hit under `label`."
  [label ^PolyglotException e]
  (analytics/inc! :metabase-static-viz/sandbox-limit-hits
                  {:tier label, :limit (sandbox-limit-label e)})
  (log/warnf "static-viz: untrusted %s context hit a sandbox limit (cancelled=%s resource-exhausted=%s). %s"
             label (.isCancelled e) (.isResourceExhausted e) (.getMessage e)))

(defn- do-with-pooled-context
  "Borrow a context from `pool` and run `f` with it under a fresh [[max-cpu-time]] budget. The context is
  disposed instead of released when a sandbox-limit hit leaves it permanently unusable. `label` only tags
  log messages and metrics."
  [^Pool pool label f]
  (let [^Context context (.acquire pool pool-key)
        disposed?        (volatile! false)]
    (try
      ;; restart the CPU-time count so `sandbox.MaxCPUTime` is a per-render deadline
      (.resetLimits context)
      (f context)
      (catch PolyglotException e
        ;; dispose a dead context so the pool regenerates a fresh one rather than handing it to the next render;
        ;; before recording, so a throwing metric or log can't send the dead context back to the pool
        (when (sandbox-limit-hit? e)
          (vreset! disposed? true)
          (.dispose pool pool-key context)
          (record-sandbox-limit-hit! label e))
        (throw e))
      (finally
        (when-not @disposed?
          (.release pool pool-key context))))))

(defn- do-with-fresh-context
  "Generate a context pre-loaded with the bundle at `bundle-path`, run `f` with it under a fresh
  [[max-cpu-time]] budget, and close it. Holds the [[engine-keepalive-pool]] ref throughout, so the engine survives
  the context. `label` only tags log messages and metrics."
  [bundle-path label f]
  (let [engine-ref (.acquire engine-keepalive-pool pool-key)]
    (try
      (let [^Context context (generate-untrusted-context! bundle-path)]
        (try
          ;; generating the context spent CPU time parsing the bundle; give the render its whole budget
          (.resetLimits context)
          (f context)
          (catch PolyglotException e
            (when (sandbox-limit-hit? e)
              (record-sandbox-limit-hit! label e))
            (throw e))
          (finally
            (destroy-untrusted-context! context))))
      (finally
        (.release engine-keepalive-pool pool-key engine-ref)))))

(defn- do-with-render-lock
  "Call `thunk` under the global [[render-lock]], recording queueing metrics under `label`."
  [label thunk]
  (analytics/inc! :metabase-static-viz/untrusted-render {:tier label})
  (let [wait-timer (u/start-timer)]
    ;; monitor acquisition can't throw, so the matching dec-gauge! inside the lock body cannot be skipped
    (analytics/inc! :metabase-static-viz/render-queue)
    (locking render-lock
      (analytics/dec-gauge! :metabase-static-viz/render-queue)
      (let [waited-ms (long (u/since-ms wait-timer))]
        (if (>= waited-ms 1000)
          (log/infof "static-viz: %s render waited %dms for the render lock" label waited-ms)
          (log/debugf "static-viz: %s render waited %dms for the render lock" label waited-ms)))
      (thunk))))

(defn do-with-untrusted-plugin-context
  "Generate a fresh plugin isolate context (slim custom-viz bundle) — the only kind of context that ever
  evaluates untrusted third-party plugin JS — call `f` with it, and close it, so nothing one plugin render
  leaves in the context reaches another render. Never let the context — or a context-bound `Value` — escape."
  [f]
  (do-with-render-lock "plugin" #(do-with-fresh-context common/custom-viz-bundle-resource-path "plugin" f)))

(defn do-with-untrusted-builtin-context
  "Acquire a builtin isolate context (full static-viz bundle) and call `f` with it (never let the context —
  or a context-bound `Value` — escape)."
  [f]
  (do-with-render-lock
   "builtin"
   #(if config/is-dev?
      ;; a throwaway context per call picks up a fresh `bun run build-static-viz` without a REPL restart
      (do-with-fresh-context common/bundle-resource-path "builtin" f)
      (do-with-pooled-context untrusted-builtin-context-pool "builtin" f))))

;;; ------------------------------------------------ backend ----------------------------------------------

(mu/defn- call-js :- :string
  "Execute static-viz bundle function `fn-name` (a `MetabaseStaticViz.*` global) with the already-JSON-encoded
  string `args` on a pooled builtin isolate context."
  [fn-name :- :string
   args    :- [:sequential :string]]
  (do-with-untrusted-builtin-context
   (fn [^Context context]
     (apply call-string context fn-name args))))

(defn- chart-with-custom-viz*
  "Render `input` on a fresh plugin isolate context (slim custom-viz bundle) after evaluating and registering
  the custom-viz plugin `bundles` (untrusted third-party JS) into it. The context is closed after the
  render, so nothing a plugin leaves on `globalThis` or patches on a builtin reaches another card's render."
  [input bundles]
  (let [timer        (u/start-timer)
        options-json (json/encode (:options input))
        input-json   (json/encode input)
        result       (do-with-untrusted-plugin-context
                      (^:once fn* [^Context context]
                        (call-void context "initializeContextJSON" options-json)
                        (doseq [{:keys [identifier plugin-id source]} bundles]
                          (eval-untrusted! context source (str "custom-viz-" identifier ".js"))
                          (call-void context "registerCustomVizPlugin" identifier plugin-id))
                        (call-string context "renderChartJSON" input-json)))]
    (log/infof "custom-viz: static-rendered %s in %.0fms (incl. context acquire/generation)"
               (mapv :identifier bundles) (u/since-ms timer))
    result))

(defn renderer
  "The GraalVM [[metabase.channel.render.js.protocol/StaticVizRenderer]] — every method renders on a
  `SandboxPolicy/UNTRUSTED` isolate context: built-in rendering on the pooled builtin (full-bundle) context,
  `chart-with-custom-viz` (untrusted plugin JS) on a fresh plugin (slim-bundle) context. Each method JSON-encodes
  its `input` map for the bundle and decodes the bundle's JSON result back into Clojure data."
  []
  (reify js.protocol/StaticVizRenderer
    (chart [_ input]
      (json/decode+kw (call-js "renderChartJSON" [(json/encode input)])))
    (chart-with-custom-viz [_ input custom-viz-bundles]
      (json/decode+kw (chart-with-custom-viz* input custom-viz-bundles)))
    (cell-background-colors [_ input]
      (json/decode (call-js "getCellBackgroundColorsJSON" [(json/encode input)])))))
