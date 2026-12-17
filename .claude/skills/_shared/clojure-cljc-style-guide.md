# Metabase Clojure Style Guide: `.cljc` and `.cljs` Files

Rules for code that ClojureScript compiles: every `.cljc` and `.cljs` file. They add to the
[Clojure style guide](clojure-style-guide.md), which applies to these files too.

## One Form for Both Platforms

Write a reader conditional only where the platforms differ. A branch of a reader conditional runs on one platform and
is tested on one platform, so every conditional is a place where the two can drift apart.

Before you write `#?(:clj … :cljs …)`, look for one form that both platforms compile, in this order:

1. **A core function.** See "Prefer Clojure core functions to Java interop" and "Throw `ex-info`" in the Clojure style
   guide: `count`, `clojure.math`, `parse-long`, `uuid?`, `type`, `ex-message` and `ex-info` work on both platforms.

2. **A Metabase helper that both platforms have**, such as `u/upper-case-en`, `u/lower-case-en` and
   `u/full-exception-chain`.

3. **Port the helper.** When one branch calls a helper that only its platform has, make the helper work on both
   platforms and call it in one form. Do not write out what the helper does in the other branch.

   ```clojure
   ;; bad — the ClojureScript branch repeats what a JVM-only helper does
   #?(:clj  (u/full-exception-chain e)
      :cljs (take-while some? (iterate ex-cause e)))

   ;; bad — the JVM branch repeats what a ClojureScript-only helper does
   #?(:clj  (number? n)
      :cljs (h2x/inline-number? n))

   ;; good — each helper is defined for both platforms
   (u/full-exception-chain e)
   (h2x/inline-number? n)
   ```

4. **One home for a difference that stays.** When the platforms do differ, put the reader conditional inside one
   function or one `mr/def` schema, and use that everywhere. `h2x/inline-float` holds the conditional for a
   floating-point literal, and `:metabase.util.honey-sql-2/honeysql-form` holds the one for a schema with a branch
   that only the JVM has. Their callers have none.

These differences are real, and a reader conditional is the right form for them:

- `(catch #?(:clj Throwable :cljs :default) e …)`
- a host class as a dispatch value: `(defmethod ->honeysql [:sql #?(:clj Number :cljs js/Number)] …)`
- `alter-var-root` on the JVM, which is `set!` in ClojureScript
- a require, an import or a definition that only one platform has

A list that has more elements on the JVM is still written once: see `metabase.query-processor.preprocess.middleware`,
where each run of JVM-only middleware is a vector inside `#?(:clj …)`.

## Import Vars with `shared.ns/import-fns`

```clojure
;; bad — Potemkin on the JVM, and the same vars defined by hand for ClojureScript
#?(:clj
   (p/import-vars
    [bird.feeder
     fill-feeder
     seed-kinds])

   :cljs
   (do
     (def fill-feeder
       "See [[bird.feeder/fill-feeder]]."
       bird.feeder/fill-feeder)
     (def seed-kinds
       "See [[bird.feeder/seed-kinds]]."
       bird.feeder/seed-kinds)))

;; good — one form for both platforms
(:require
 [metabase.util.namespaces :as shared.ns])

(shared.ns/import-fns
 [bird.feeder
  fill-feeder
  seed-kinds])
```

Potemkin is JVM-only. `import-fns` expands to `p/import-vars` on the JVM and to a `def` of the same value in
ClojureScript, so it imports functions, multimethods and plain values on both platforms. An imported multimethod is the
same multimethod as the original: a method added through either var is a method of both. In ClojureScript the new var
has neither the docstring nor the arglists of the original.

The exception is a namespace that exports many things by hand, such as `metabase.lib.core` and `metabase.lib.js`.
`metabase.lib.core` wraps some functions in a `mu/defn` with its own schemas and docstring, and `metabase.lib.js` wraps
functions in a `defn ^:export` with a JavaScript name. Leave those hand-written exports as they are.

## Macros: `macros/case`, Not `(:ns &env)`

```clojure
;; bad
(defmacro now-ms []
  (if (:ns &env)
    `(js/Date.now)
    `(System/currentTimeMillis)))

;; good
(:require
 [net.cgrand.macrovich :as macros])

(defmacro now-ms []
  (macros/case
    :cljs `(js/Date.now)
    :clj  `(System/currentTimeMillis)))
```

A macro in a `.cljc` file expands on the JVM for both platforms, so a reader conditional in its body always takes the
`:clj` branch. `macros/case` takes the branch of the platform that the macro is expanding for, which is what
`(:ns &env)` tests by hand.

When the only uses of `macros/case` are in macros that are themselves inside `#?(:clj …)`, require Macrovich as
`#?(:clj [net.cgrand.macrovich :as macros])`. Otherwise clj-kondo reports an unused namespace for ClojureScript.

## Types, Records and Protocols

Potemkin's `deftype+`, `defrecord+` and `defprotocol+` are JVM-only, so ClojureScript keeps the core macros:

```clojure
(:require
 #?@(:clj ([potemkin :as p])))

(#?(:clj p/deftype+ :cljs deftype) BirdFeeder [seeds]
  ...)

(#?(:clj p/defrecord+ :cljs defrecord) Bird [species]
  ...)

(#?(:clj p/defprotocol+ :cljs defprotocol) Feedable
  (feed [this seeds]))
```

## Schemas

`metabase.util.malli.schema` (`ms/`) is JVM-only. Use the Lib schema, such as `::lib.schema.common/non-blank-string`,
or the raw schema where Lib has none. Do not define a second copy of a schema for ClojureScript.

`lib.schema.common/instance-of-class` is JVM-only too, as the classes it takes are. Splice it into a schema inside a
`:clj` branch:

```clojure
[:or :keyword :string inst? #?@(:clj [(lib.schema.common/instance-of-class java.time.temporal.Temporal)])]
```

## Check Both Platforms

A change to a `.cljc` file needs the JVM tests and the ClojureScript tests. `bun run test-cljs` compiles every `.cljc`
and `.cljs` test namespace and runs it in Node. A test of `.cljc` code goes in a `.cljc` test file, so that both
platforms run it.
