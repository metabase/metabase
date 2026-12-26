(ns metabase.shadow.hooks
  "shadow-cljs build hooks for the CLJS build."
  (:require
   [cljs.analyzer :as ana]
   [cljs.compiler :as comp]
   [cljs.env :as env]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [shadow.build.closure :as closure]
   [shadow.build.compiler])
  (:import
   (com.google.javascript.jscomp AbstractCompiler CompilerOptions CompilerPass CustomPassExecutionTime)
   (com.google.javascript.rhino Node)))

;;; With the `:shadow-keywords` compiler option, shadow-cljs emits keyword constants as
;;; `shadow$keyword_fqn("ns", "name")` instead of `new cljs.core.Keyword("ns", "name", "ns/name", 123456)`, dropping
;;; the duplicated full name and the precomputed hash. But it only adds the definitions of `shadow$keyword` and
;;; `shadow$keyword_fqn` to the Closure inputs for targets like `:browser`, never for `:npm-module`, so there the
;;; output fails at load time. This hook adds those same definitions (`shadow.build.closure/constants-inject`) to the
;;; end of `goog/base.js`, which loads before any CLJS code. Closure sees them, so it also shortens the helper names.

(defn- add-define-shadow-keyword-helpers-pass [^AbstractCompiler compiler ^CompilerOptions closure-opts _state]
  (.addCustomPass
   closure-opts CustomPassExecutionTime/BEFORE_CHECKS
   (reify CompilerPass
     (process [_ _externs root]
       (let [^Node base (or (some (fn [^Node script]
                                    (when (= "goog/base.js" (.getSourceFileName script)) script))
                                  (.children root))
                            (throw (ex-info "goog/base.js not found" {})))
             ^Node defs (.parseSyntheticCode compiler "shadow-keyword-helpers.js" closure/constants-inject)]
         (doseq [^Node child (vec (.children defs))]
           (.addChildToBack base (.srcrefTree (.detach child) base)))
         (.reportChangeToEnclosingScope compiler (.getLastChild base)))))))

(defn define-shadow-keyword-helpers
  "Build hook that makes the `:shadow-keywords` compiler option work for `:npm-module` release builds, by defining the
  helper functions shadow-cljs leaves out for that target."
  {:shadow.build/stage :configure}
  [build-state]
  (cond-> build-state
    (and (= :release (:shadow.build/mode build-state))
         (= :npm-module (get-in build-state [:shadow.build/config :target]))
         (get-in build-state [:compiler-options :shadow-keywords]))
    (update-in [:compiler-options :closure-configurators] (fnil conj []) add-define-shadow-keyword-helpers-pass)))

(defn- add-cache-affecting-option!
  "shadow-cljs reuses cached compiled output only when a fixed list of options is unchanged; add `option` to that list."
  [option]
  (alter-var-root #'shadow.build.compiler/cache-affecting-options
                  (fn [paths]
                    (let [path [:compiler-options option]]
                      (cond-> paths
                        (not (some #{path} paths)) (conj path))))))

;;; The compiler emits every vector literal with fewer than 32 items as
;;; `new cljs.core.PersistentVector(null, 3, 5, cljs.core.PersistentVector.EMPTY_NODE, [a, b, c], null)`, which is
;;; about 35 bytes around the items even after Closure renames everything. Longer vectors already use
;;; `cljs.core.PersistentVector.fromArray([...], true)`, which for fewer than 32 items builds exactly the same object
;;; (`true` means the fresh array is used as-is, without a copy). When the compiler option
;;; `:metabase/compact-vector-literals` is true, all non-empty vector literals, including quoted constants, use
;;; `fromArray`. The cost at runtime is one extra function call and length check per literal.

(defonce ^:private original-emit-vector comp/emit-vector)

(defn- compact-emit-vector [items comma-sep]
  (if (and (seq items)
           (some-> env/*compiler* deref (get-in [:options :metabase/compact-vector-literals])))
    (comp/emits "cljs.core.PersistentVector.fromArray([" (comma-sep items) "], true)")
    (original-emit-vector items comma-sep)))

(defn compact-vector-literals
  "Build hook that installs [[compact-emit-vector]]. It only has an effect in builds that set the
  `:metabase/compact-vector-literals` compiler option, and it makes that option invalidate the shadow-cljs cache."
  {:shadow.build/stage :configure}
  [build-state]
  (alter-var-root #'comp/emit-vector (constantly compact-emit-vector))
  (add-cache-affecting-option! :metabase/compact-vector-literals)
  build-state)

;;; For every `#'foo` / `(var foo)` the CLJS compiler emits `new
;;; cljs.core.Var(fn, sym, meta)`, where `meta` is the full var metadata,
;;; including `:ns` symbol that carries the namespace's metadata. All of it is
;;; constructed at load time, and Closure cannot remove it. When the compiler
;;; option `:metabase/var-meta-keys` is set to a set of keys, only those keys
;;; are kept. `:ns` is kept as a bare symbol. Builds without the option are
;;; unaffected.

(defonce ^:private original-var-meta ana/var-meta)

(defn- trimmed-var-meta
  ([var]
   (trimmed-var-meta var nil))
  ([var expr-env]
   (if-let [keep-keys (some-> env/*compiler* deref (get-in [:options :metabase/var-meta-keys]))]
     (let [m (-> (original-var-meta var nil)
                 (select-keys keep-keys)
                 (cond-> (contains? keep-keys :ns)
                   (assoc :ns (list 'quote (with-meta (:ns var) nil)))))]
       (if expr-env
         (ana/analyze expr-env m)
         m))
     (original-var-meta var expr-env))))

(defn trim-var-meta
  "Build hook that installs [[trimmed-var-meta]]. It only has an effect in builds that set the `:metabase/var-meta-keys`
  compiler option, and it makes that option invalidate the shadow-cljs cache, so cached output is never stale."
  {:shadow.build/stage :configure}
  [build-state]
  (alter-var-root #'ana/var-meta (constantly trimmed-var-meta))
  (add-cache-affecting-option! :metabase/var-meta-keys)
  build-state)

;;; The CLJS compiler builds every collection literal anew wherever it appears in the source. Some malli schema
;;; literals are very common, e.g. `{:optional true}`. The compiler option `:metabase/shared-literals` lists such
;;; literals, each of them gets defined once as a global var `metabase$shared_literal$<index>` at the end of
;;; `cljs/core.cljs`, and every literal in the source equal to one of them is emitted as a reference to that var.

(defn- shared-literal-var [index]
  (str "metabase$shared_literal$" index))

(defn- shared-literal-index
  "Index of `x` in the `:metabase/shared-literals` option, or nil."
  [x]
  (let [literals (some-> env/*compiler* deref (get-in [:options :metabase/shared-literals]))
        index    (.indexOf ^java.util.List (vec literals) x)]
    (when-not (neg? index)
      index)))

(defonce ^:private original-emit-map-method (get-method comp/emit* :map))
(defonce ^:private original-emit-vector-method (get-method comp/emit* :vector))

(defn- emit-shared-or
  "Emits the map or vector literal `ast` as a reference to its shared var if it is one of the shared literals,
  otherwise with `original-emit`. (Quoted literals are emitted elsewhere and are left alone, they are rare.)"
  [original-emit {:keys [env form] :as ast}]
  (if-let [index (shared-literal-index form)]
    (comp/emit-wrap env (comp/emits (shared-literal-var index)))
    (original-emit ast)))

(defn- literal->js
  "JS code that builds the CLJS value `x`. Supports keywords, strings, numbers, booleans, nil, vectors and small maps."
  [x]
  (let [items (fn [xs] (str/join ", " (map literal->js xs)))]
    (cond
      (keyword? x) (str "cljs.core.keyword(" (if-let [ns (namespace x)] (pr-str ns) "null") ", " (pr-str (name x)) ")")
      (string? x)  (pr-str x)
      (or (number? x) (boolean? x)) (str x)
      (nil? x)     "null"
      (vector? x)  (str "cljs.core.PersistentVector.fromArray([" (items x) "], true)")
      (and (map? x) (<= (count x) 8))
      (str "cljs.core.PersistentArrayMap.fromArray([" (items (mapcat identity x)) "], true, false)")
      :else        (throw (ex-info (str "Unsupported shared literal: " (pr-str x)) {:literal x})))))

(defn- add-define-shared-literals-pass [^AbstractCompiler compiler ^CompilerOptions closure-opts state]
  (let [code (str/join (map-indexed (fn [i literal]
                                      (str "var " (shared-literal-var i) " = " (literal->js literal) ";\n"))
                                    (get-in state [:compiler-options :metabase/shared-literals])))]
    (.addCustomPass
     closure-opts CustomPassExecutionTime/BEFORE_CHECKS
     (reify CompilerPass
       (process [_ _externs root]
         (let [^Node core (or (some (fn [^Node script]
                                      (when (= "cljs/core.cljs" (.getSourceFileName script)) script))
                                    (.children root))
                              (throw (ex-info "cljs/core.cljs not found" {})))
               ^Node defs (.parseSyntheticCode compiler "metabase-shared-literals.js" code)]
           (doseq [^Node child (vec (.children defs))]
             (.addChildToBack core (.srcrefTree (.detach child) core)))
           (.reportChangeToEnclosingScope compiler (.getLastChild core))))))))

(defn share-literals
  "Build hook that makes builds with the `:metabase/shared-literals` compiler option emit those literals as references
  to vars defined once, and makes the option invalidate the shadow-cljs cache. The vars are defined by a Closure pass,
  so set the option only for release builds."
  {:shadow.build/stage :configure}
  [build-state]
  (defmethod comp/emit* :map [ast] (emit-shared-or original-emit-map-method ast))
  (defmethod comp/emit* :vector [ast] (emit-shared-or original-emit-vector-method ast))
  (add-cache-affecting-option! :metabase/shared-literals)
  (cond-> build-state
    (and (= :release (:shadow.build/mode build-state))
         (seq (get-in build-state [:compiler-options :metabase/shared-literals])))
    (update-in [:compiler-options :closure-configurators] (fnil conj []) add-define-shared-literals-pass)))

;;; Closure strips JSDoc from release builds, compiles multi-arity functions to 1-arg `switch (arguments.length)`
;;; wrappers, and emits 0-byte files for dev-only entries such as `metabase.util.devtools`. Emitting `.d.ts` files
;;; alongside the `:entries` with `any`-typed exports matches the types TypeScript infers from `target/cljs_dev`,
;;; keeping both `tsc` and type-aware `oxlint` rules (including existing `no-unsafe-call` suppressions) identical.

(def ^:private ts-reserved-words
  #{"break" "case" "catch" "class" "const" "continue" "debugger" "default" "delete" "do" "else" "enum" "export"
    "extends" "false" "finally" "for" "function" "if" "import" "in" "instanceof" "new" "null" "return" "super"
    "switch" "this" "throw" "true" "try" "typeof" "var" "void" "while" "with"})

(defn- valid-ts-ident? [s]
  (and (boolean (re-matches #"^[A-Za-z_$][A-Za-z0-9_$]*$" s))
       (not (contains? ts-reserved-words s))))

(defn- entry-export->dts-line [idx export-name]
  (if (valid-ts-ident? export-name)
    (str "export declare const " export-name ": any;")
    (let [tmp (str "_cljs_export_" idx)]
      (str "declare const " tmp ": any;\n"
           "export { " tmp " as " (pr-str export-name) " };"))))

(defn- entry-dts-content
  "Render TypeScript declaration contents for all exported vars of `ns-sym` in `compiler-env`."
  [compiler-env ns-sym]
  (let [defs (->> (get-in compiler-env [::ana/namespaces ns-sym :defs])
                  vals
                  (filter #(or (get-in % [:meta :export])
                               (get-in % [:meta :export-as])))
                  (sort-by #(:line % 0)))
        lines (map-indexed
               (fn [idx {def-name :name, :as ns-def}]
                 (let [export-as   (get-in ns-def [:meta :export-as])
                       export-name (cond
                                     (string? export-as) export-as
                                     (ident? export-as)  (name export-as)
                                     :else               (str (comp/munge (name def-name))))]
                   (entry-export->dts-line idx export-name)))
               defs)]
    (if (seq lines)
      (str (str/join "\n" lines) "\n")
      "export {};\n")))

(defn emit-entry-dts
  "Build hook that writes `.d.ts` files alongside each `:npm-module` `:entries` file in release builds."
  {:shadow.build/stage :flush}
  [{:keys [compiler-env build-options sources], :shadow.build/keys [config mode], :as build-state}]
  (when (and (= :release mode)
             (= :npm-module (:target config)))
    (let [out-dir (:output-dir build-options)
          by-ns   (into {} (keep (fn [src] (when-let [ns-sym (:ns src)] [ns-sym src]))) (vals sources))]
      (doseq [ns-sym (:entries config)]
        (let [out-name (or (:output-name (get by-ns ns-sym))
                           (str (comp/munge (str ns-sym)) ".js"))
              dts-file (io/file out-dir (str/replace out-name #"\.js$" ".d.ts"))]
          (io/make-parents dts-file)
          (spit dts-file (entry-dts-content compiler-env ns-sym))))))
  build-state)
