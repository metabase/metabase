(ns metabase.util.malli.registry
  (:require
   #?(:clj [metabase.config.core :as config])
   #?@(:clj ([malli.experimental.time :as malli.time]
             [metabase.util.malli.registry.validator-cache :as mr.validator-cache]
             [net.cgrand.macrovich :as macros]))
   [malli.core :as mc]
   [malli.registry]
   [malli.util :as mut]
   [metabase.util.match :as match])
  #?(:cljs (:require-macros [metabase.util.malli.registry])))

(defonce ^:private cache (atom {}))

(defn- schema-cache-key
  "Make schemas that aren't `=` to identical ones e.g.

    [:re #\"\\d{4}\"]
    [:or :int [:re #\"\\d{4}\"]]

  work correctly as cache keys instead of creating new entries every time the code is evaluated."
  [x]
  (match/replace-all x
    (re :guard (instance? #?(:clj java.util.regex.Pattern :cljs js/RegExp) re)) (str re)))

(def ^:private regex-schema-cache-keys
  "The [[schema-cache-key]] of each schema that contains a regex, so a constant such as `ms/PositiveInt` is walked once
  instead of on every lookup. Keys are weak and compared by identity: an entry goes when its schema does. On the JVM,
  reads take no lock, since every checked call on every request thread can come through here."
  #?(:clj  (.build (.weakKeys (com.google.common.cache.CacheBuilder/newBuilder)))
     :cljs (js/WeakMap.)))

(defn- memoized-schema-cache-key [schema]
  (or (when (coll? schema)
        #?(:clj  (.getIfPresent ^com.google.common.cache.Cache regex-schema-cache-keys schema)
           :cljs (.get regex-schema-cache-keys schema)))
      (let [k (schema-cache-key schema)]
        ;; Only a schema with a regex gets an entry. For any other, the key equals the schema, so the value would hold
        ;; its own weak key and the entry would never go. The schema itself is then the key, not the equal copy that the
        ;; walk makes, so looking it up again needs no deep comparison.
        (if (= k schema)
          schema
          (do
            (when (coll? schema)
              #?(:clj  (.put ^com.google.common.cache.Cache regex-schema-cache-keys schema k)
                 :cljs (.set regex-schema-cache-keys schema k)))
            k)))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *cache-miss-hook*
  "A hook that is called whenever there is a cache miss, for side effects.
  This is used in tests or to monitor cache misses."
  ;; (fn [_k _schema _value] nil)
  nil)

(defn- deref-entry [ref-box value-thunk]
  #?(:clj  (or (.get ^java.lang.ref.SoftReference @ref-box)
               (let [v        (value-thunk)
                     soft-ref (java.lang.ref.SoftReference. v)]
                 (vreset! ref-box soft-ref)
                 v))
     :cljs (or (.deref @ref-box)
               (let [v        (value-thunk)
                     weak-ref (js/WeakRef. v)]
                 (vreset! ref-box weak-ref)
                 v))))

(defn- cache-entry [value]
  #?(:clj  (volatile! (java.lang.ref.SoftReference. value))
     :cljs (volatile! (js/WeakRef. value))))

(defn cached
  "Get a cached value for `k` + `schema`, a schema or a key that stands for one. Cache is cleared whenever a schema is
  (re)defined with [[metabase.util.malli.registry/def]]. If value doesn't exist, `value-thunk` is used to calculate
  (and cache) it.

  You generally shouldn't use this outside of this namespace unless you have a really good reason to do so! Make sure
  you used namespaced keys if you are using it elsewhere."
  [k schema value-thunk]
  (let [cache-map (get @cache k)]
    ;; First, try looking up schema in the cache as is.
    (or (some-> (get cache-map schema) (deref-entry value-thunk))
        ;; If that fails, ensure that schema doesn't contain non-= elements and try again.
        (let [schema-key (memoized-schema-cache-key schema)]
          (or (some-> (get cache-map schema-key) (deref-entry value-thunk))
              (let [v (value-thunk)]
                (when *cache-miss-hook*
                  (*cache-miss-hook* k schema v))
                (swap! cache assoc-in [k schema-key] (cache-entry v))
                v))))))

(defn- cached-schema [schema]
  (if (mc/-reference? schema)
    (cached :ref schema #(mc/-into-schema (mc/-ref-schema) {} [schema] {}))
    (cached :schema schema #(mc/schema schema))))

(defn- identity-cache
  "A cache for [[identity-cached]]. Keys are weak and compared by identity."
  []
  ;; values are soft, since one that holds its own key would keep it alive; a `js/WeakMap` doesn't have that problem
  #?(:clj  (.build (.softValues (.weakKeys (com.google.common.cache.CacheBuilder/newBuilder))))
     :cljs (js/WeakMap.)))

(defn- identity-cached
  "Get a cached value for `k` + `x`, compared by identity. It lasts while `x` is alive and no schema is (re)defined."
  [k x value-thunk]
  (let [identity-cache (cached k k identity-cache)]
    (or #?(:clj  (.getIfPresent ^com.google.common.cache.Cache identity-cache x)
           :cljs (.get identity-cache x))
        (let [v (value-thunk)]
          #?(:clj  (.put ^com.google.common.cache.Cache identity-cache x v)
             :cljs (.set identity-cache x v))
          v))))

(defn- local-definitions
  "The definitions of `local-registry` that aren't `identical?` to the default registry's definition of the same name."
  [local-registry]
  (identity-cached
   ::local-definitions local-registry
   (fn []
     (let [default-definitions (malli.registry/schemas mc/default-registry)]
       (into {}
             (remove (fn [[k definition]]
                       (identical? definition (get default-definitions k))))
             (malli.registry/schemas (malli.registry/registry local-registry)))))))

(defn- schema-registry
  "The registry `compiled-schema` was compiled with, as it was given: [[mc/-registry]] makes a new object from a map."
  [compiled-schema]
  (or (:registry (mc/options compiled-schema)) mc/default-registry))

(defn- described-by-form?
  "Whether compiling the form of `x`, a compiled schema or something inside one, with `registry` gives the same schema.
  It might not if a part was compiled with another registry, or has a type that its registry doesn't have,
  such as the `::mc/val` of [[mc/entries]]."
  [registry x]
  (cond
    ;; an entry of a `:map`, `:multi` and the like
    (vector? x)                       (every? #(described-by-form? registry %) x)
    (not (mc/schema? x))              true
    (#{:ref ::mc/schema} (mc/type x)) (identical? registry (schema-registry x))
    :else                             (let [definitions (:registry (mc/properties x))
                                            registry    (if definitions (schema-registry x) registry)]
                                        (and (some? (malli.registry/schema (malli.registry/registry registry)
                                                                           (mc/type x)))
                                             (every? #(described-by-form? registry %) (vals definitions))
                                             (every? #(described-by-form? registry %) (mc/children x))))))

(defn- compiled-schema-cache-key
  "A cache key that is equal for two compiled schemas with the same form and the same definitions, or `compiled-schema`
  itself if its form might not describe it."
  [compiled-schema]
  (identity-cached
   ::cache-key compiled-schema
   (fn []
     (let [registry (schema-registry compiled-schema)]
       (cond
         (not (described-by-form? registry compiled-schema))
         compiled-schema

         (identical? registry mc/default-registry)
         (schema-cache-key (mc/form compiled-schema))

         :else
         (schema-cache-key [::local-registry (local-definitions registry) (mc/form compiled-schema)]))))))

(defn- make-validator [schema cache-key]
  (let [validator (try
                    ;; this is the sanctioned caching wrapper; it must call raw malli once to build the cached fn
                    #_{:clj-kondo/ignore [:discouraged-var]}
                    (mc/validator (cond
                                    (not (mc/schema? schema))     (cached-schema schema)
                                    (identical? schema cache-key) schema
                                    ;; compile it again, since a definition may have changed since it was compiled
                                    :else                         (mc/schema (mc/form schema) (mc/options schema))))
                    (catch #?(:clj Throwable :cljs :default) e
                      (throw (ex-info (str "Error making validator for " (pr-str schema) ":" (ex-message e))
                                      {:schema schema}
                                      e))))]
    ;; Only memoize in tests/dev for now, in prod validation is mostly disabled and this stuff is fairly
    ;; experimental, and we don't want to blow up instances because of the increased memory usage. Once it
    ;; bakes a bit we can see whether it's useful to enable it in prod
    #?(:clj  (if config/is-prod?
               validator
               (mr.validator-cache/memoized-validator validator))
       :cljs validator)))

(defn validator
  "Fetch a cached [[mc/validator]] for `schema`, a schema form or a compiled schema, creating one if needed. The cache
  is flushed whenever the registry changes."
  [schema]
  (if (mc/schema? schema)
    (let [cache-key (compiled-schema-cache-key schema)
          thunk     #(make-validator schema cache-key)]
      (if (identical? schema cache-key)
        (identity-cached ::validator schema thunk)
        (cached :validator cache-key thunk)))
    (cached :validator schema #(make-validator schema schema))))

(defn validate
  "[[mc/validate]], but uses a cached validator from [[validator]]."
  [schema value]
  ((validator schema) value))

(defn explainer
  "Fetch a cached [[mc/explainer]] for `schema`, creating one if needed. The cache is flushed whenever the registry
  changes."
  [schema]
  (letfn [(make-explainer []
            (try
              ;; this is the sanctioned caching wrapper; it must call raw malli once to build the cached fn
              #_{:clj-kondo/ignore [:discouraged-var]}
              (let [validator* (validator schema)
                    explainer* (mc/explainer (cached-schema schema))]
                ;; for valid values, it's significantly faster to just call the validator. Let's optimize for the 99.9%
                ;; of calls whose values are valid.
                (fn schema-explainer [value]
                  (when-not (validator* value)
                    (explainer* value))))
              (catch #?(:clj Throwable :cljs :default) e
                (throw (ex-info (str "Error making explainer for " (pr-str schema) ":" (ex-message e))
                                {:schema schema}
                                e)))))]
    (cached :explainer schema make-explainer)))

(defn explain
  "[[mc/explain]], but uses a cached explainer from [[explainer]]."
  [schema value]
  ((explainer schema) value))

(defn- cached-ref-schema
  "Malli (as of 0.2.0) will re-allocate a specialised Schema object for a reference site
   as well as the referent's Schema each time it is referenced.

  The unique Schema object for the referent will then go on and re-allocate again for nested references,
  In malli 0.2.0 this can go on forever at runtime, resembling a memory leak.
  Even without significant runtime value complexity this very quickly leads to large heap memory usage
  as we retain validator roots in our cache.

  This custom :ref implementation dramatically reduces memory usage and OOM likely-hood:

  We allow references to reuse a cached Schema object if the following conditions hold:

  a. The registry is identical to the default, we refer to the same Schema object each time
  b. The reference itself has no attributes that specialise it (such as documentation).

  This means that most refs in our schemas will incur a pointer-like incremental cost,
  rather than an inlining-the-whole-subgraph type exponential cost.

  NOTE: At time of writing work is ongoing in malli to introduce knot-ties to validators/transformers.
  However, it appears we still see exponential memory scaling without this [[cached-ref-schema]] fix.
  We should revisit the need for this override with newer versions of malli."
  ([]
   (cached-ref-schema nil))
  ([{:keys [type-properties]}]
   (reify
     mc/AST
     (-from-ast [parent ast options] (mc/-from-value-ast parent ast options))
     mc/IntoSchema
     (-type [_] :ref)
     (-type-properties [_] type-properties)
     (-into-schema [_ properties [ref :as children] options]
       (mc/-check-children! :ref properties children 1 1)
       (when-not (mc/-reference? ref)
         (mc/-fail! ::mc/invalid-ref {:ref ref}))
       (let [reg (mc/-registry options)]
         ;; we only want to use our cache if this reference is equivalent to any other i,e:
         ;; - it must be placed in a context where the default registry is used.
         ;;   (otherwise it might share a name with the globally registered schema but reference a different schema)
         ;; - it cannot have any properties that specialise the reference.
         (if (and (identical? reg mc/default-registry) (empty? properties))
           (cached :ref ref #(mc/-into-schema (mc/-ref-schema) {} children options))
           (mc/-into-schema (mc/-ref-schema) properties children options))))
     #?@(:cljs [IPrintWithWriter (-pr-writer [this writer opts] (mc/pr-writer-into-schema this writer opts))]))))

(defonce ^:private registry*
  (atom (merge (mc/default-schemas)
               {:ref (cached-ref-schema)}
               (mut/schemas)
               #?(:clj (malli.time/schemas)))))

(defonce ^:private registry (malli.registry/mutable-registry registry*))

(malli.registry/set-default-registry! registry)

#?(:cljs
   (defn- remove-descriptions
     "Remove `:description`s from a schema form. They are only read by [[metabase.util.malli.describe]] for API docs,
  which never runs in CLJS."
     [schema]
     (match/replace-all schema
       {:description _} (dissoc &match :description))))

(defn definitions-state
  "An object that is replaced when a registered schema gets a different definition. The first definition of a schema
  does not replace it."
  []
  (cached ::definitions-state ::definitions-state #?(:clj #(Object.) :cljs #(js-obj))))

(defn redefine!
  "Like [[register!]], but `schema` may already have another definition. Use this only for a schema that is built up
  while namespaces load: whatever compiled the earlier definition keeps it."
  [schema definition]
  (let [definition #?(:clj definition
                      ;; Ignore descriptions for CLJS.
                      :cljs (remove-descriptions definition))
        [before]   (swap-vals! registry* assoc schema definition)
        previous   (get before schema ::none)]
    (if (or (= previous ::none) (= previous definition))
      (swap! cache select-keys [::definitions-state])
      (reset! cache {})))
  nil)

#?(:clj
   (defonce ^:private redefining-forbidden? (atom false)))

#?(:clj
   (defn forbid-redefining!
     "Make [[register!]] and [[def]] throw from now on if a schema already has another definition. This is for test
  runs: tools that evaluate a namespace again, such as the REPL and Eastwood, redefine schemas."
     []
     (reset! redefining-forbidden? true)))

(defn register!
  "Register a spec with our Malli spec registry. Throws if `schema` already has another definition and
  [[forbid-redefining!]] was called."
  [schema definition]
  #?(:clj (when @redefining-forbidden?
            (let [previous (get @registry* schema definition)]
              (when (not= previous definition)
                (throw (ex-info (str schema " is already registered with another definition")
                                {:schema schema, :previous previous, :definition definition}))))))
  (redefine! schema definition))

(defn registered-schema
  "Get the schema registered for `k`, if any."
  [k]
  (get @registry* k))

(defn schema
  "Get the Malli schema for `type` from the registry."
  [type]
  (malli.registry/schema registry type))

;;; TODO -- we should change `:doc/message` to `:description` so it's inline
;;; with [[metabase.util.malli.describe/describe]] and [[malli.experimental.describe/describe]]
(defn -with-doc
  "Add a `:description` option to a `schema`. Tries to merge it in existing vector schemas to avoid unnecessary
  indirection."
  [schema docstring]
  (cond
    (and (vector? schema)
         (map? (second schema)))
    (let [[tag opts & args] schema]
      (into [tag (merge {:description docstring} opts)] args))

    (vector? schema)
    (let [[tag & args] schema]
      (into [tag {:description docstring}] args))

    :else
    [:schema {:description docstring} schema]))

#?(:clj
   (defmacro def
     "Like [[clojure.spec.alpha/def]]; add a Malli schema to our registry."
     ([type schema]
      `(register! ~type ~schema))
     ([type docstring schema]
      `(metabase.util.malli.registry/def ~type
         ~(macros/case
            :clj `(-with-doc ~schema ~docstring)
            ;; Ignore docstring for CLJS.
            :cljs schema)))))

(defn- deref-all-preserving-properties
  "Like [[mc/deref-all]] but preserves properties attached to a `:ref` by wrapping the result in `:schema`."
  [schema]
  (letfn [(with-properties [schema properties]
            (-> schema
                (mc/-set-properties (merge (mc/properties schema) properties))))
          (deref* [schema]
            (let [dereffed   (-> schema mc/deref deref-all-preserving-properties)
                  properties (mc/properties schema)]
              (cond-> dereffed
                (seq properties) (with-properties properties))))]
    (cond-> schema
      (mc/-ref-schema? schema) deref*)))

(defn resolve-schema
  "For REPL/test/documentation generation usage: get the definition of a registered schema from the registry.
  Recursively resolves the top-level schema (e.g. a `:ref` to another `:ref`), but does not recursively resolve
  children of the schema e.g. the value schemas for a `:map`.

  I was going to use [[mc/deref-recursive]] here but it tosses out properties attached to `:ref`s or `:schemas` which
  are sorta important when they contain stuff like `:description` -- so this version uses the
  custom [[deref-all-preserving-properties]] function above which merges them in. -- Cam"
  [schema]
  (let [schema (-> schema mc/schema deref-all-preserving-properties)]
    (mc/walk schema
             (fn [schema _path children _options]
               (cond (= (mc/type schema) :ref)
                     schema

                     (mc/-ref-schema? schema)
                     (deref-all-preserving-properties (mc/-set-children schema children))

                     :else
                     (mc/-set-children schema children)))
             ;; not sure this option is really needed, but [[mc/deref-recursive]] sets it... turning it off doesn't
             ;; seem to make any of our tests fail so maybe I'm not capturing something
             {::mc/walk-schema-refs true})))
