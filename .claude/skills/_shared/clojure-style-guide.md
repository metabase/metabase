# Metabase Clojure Style Guide

This guide covers Clojure and ClojureScript coding conventions for Metabase. See also: `CLOJURE_STYLE_GUIDE.adoc` for the Community Clojure Style Guide.

For a `.cljc` or `.cljs` file, also read [the guide for `.cljc` and `.cljs` files](clojure-cljc-style-guide.md): reader
conditionals, importing vars, macros and the checks for both platforms.

## Naming Conventions

**General Naming:**

- Acceptable abbreviations: `acc`, `i`, `pred`, `coll`, `n`, `s`, `k`, `f`
- Use `kebab-case` for all variables, functions, and constants

**Function Naming:**

- Pure functions should be nouns describing the value they return (e.g., `age` not `calculate-age` or `get-age`)
- End a function's name with `!` when, and only when, it mutates shared global state, which makes it unsafe to call
  from several threads at once: it writes to the app DB, an atom or another global, a setting or a cache, or changes
  something outside the process, such as a file or an external service. The `!` warns callers, and the
  `:metabase/validate-deftest` linter treats every function whose name ends in `!` as unsafe in a `^:parallel` test.
- Throwing an exception is not a reason for `!`. A throw mutates no shared state and is thread-safe, so a function
  that only checks something and throws, or only builds an exception and throws it, has no `!`: name it for what it
  checks or throws (`check-declared-type`, `throw-invalid-date`). When the parallel-test linter flags such a function,
  fix its name; don't add it to the linter's `:parallel/safe` list.
- Don't repeat namespace alias in function names
- Name MBQL things in MBQL 5 terms. "Inner query" and "outer query" are legacy MBQL terms; in MBQL 5 they are a
  stage and a query, so a local holding an MBQL 5 stage is `stage`, not `inner-query`, and one holding the whole query
  is `query`, not `outer-query`. "pMBQL" is an outdated name for MBQL 5: write "MBQL 5" in prose and `mbql5` in names
  (`->mbql5`, `mbql5-query`), never `pmbql` or `pMBQL`. Rename such names in code you touch that works with MBQL 5.

**Destructuring:**

- Map destructuring should use kebab-case local bindings even if the map uses `snake_case` keys

## Documentation Standards

**Docstrings:**

- Every public var in `src` or `enterprise/backend/src` must have docstring
- Format using Markdown conventions
- Refer to a namespace or var as a link, `[[metabase.util.json/decode]]` or `[[metabase.sql-parsing.core]]`, never in
  backticks: the brackets tell tooling it is a real namespace or var, so it can be resolved and linked. An
  alias-qualified `[[sql/unsupported]]` or an unqualified `[[decode-manifest]]` works too. Backticks are for everything
  else: keys, literals, SQL, file names, shell commands.

A docstring states the *contract*: what it returns (including when it returns nil), what its
params mean, what it throws versus swallows, and any precondition or invariant the caller must
respect. A params block for non-obvious or optional args is good documentation — length is not
the problem.

These seven things are, and each is a reason to cut or relocate:

| Anti-pattern | Why | Where it goes instead |
| --- | --- | --- |
| **Facts you don't own** — how a *callee*, another namespace, or another repo works internally | Drifts silently; nothing fails when it goes stale | Cut. Name the callee and let its own docstring say it |
| **Said twice** — ns docstring restating its vars', a caller restating its callee's, sibling fns repeating boilerplate | Two copies means one is already wrong | Cut the copy. One fact, one owner |
| **Design rationale** — why this approach, why it lives in this module, what the alternative was | The caller can't act on it | Commit message, or an inline comment on the specific line it constrains |
| **Development history** — "matching master", "the X branch", "currently", "for now", "used to" | Stale by construction | Cut |
| **Instructions to the reader** — "callers should trust this", "don't bother checking", "you should use X" | State the contract; the caller decides | Cut, keeping any actual guarantee as a plain statement |
| **Invented precision** — score bands, thresholds, or tables no code enforces | Reads as spec, isn't | Cut, or make the code enforce it |
| **A note on the wrong var** — describing how overrides behave, on the base/default impl | Nobody reading the override sees it | Move to the overrides it describes |

**Comments:**

- `TODO` format: `;; TODO (Name YYYY-MM-DD) -- description`
- Prefer an inline comment over docstring prose for anything that explains *the body*. Put it on
  the line it explains, not at the top of the function.

## Code Organization

**Visibility:**

- Make everything `^:private` unless it is used elsewhere
- Try to organize namespaces to avoid `declare` (put public functions near the end)

**Size and Structure:**

- Break up functions > 20 lines
- Lines ≤ 120 characters
- No blank non-comment lines within definition forms (except pairwise `let`/`cond`)

**Java interop: type-hint parameters in the arglist; prefer `ex-*` helpers:**

```clojure
;; bad — reflection warning, calls Throwable methods directly
(defn root-cause [e]
  (if-let [cause (.getCause e)] (recur cause) e))

;; good
(defn- root-cause [^Throwable e]
  (if-let [cause (ex-cause e)]
    (recur cause)
    e))
```

Use `ex-cause`/`ex-message`/`ex-data`/`ex-info` rather than `.getCause`/`.getMessage`/`(.getData ^ExceptionInfo …)` where possible.

**`(set! *warn-on-reflection* true)` goes in a file only when that file does Java interop:**

Add it after the `ns` form when the file has `.method` calls, `Class/staticMethod` calls, constructors or used
`:import`s, so the compiler reports any call it has to resolve by reflection. A file with no interop does not get the
line, whatever its neighbours do: nine sibling files that use interop say nothing about a tenth that does not. Add it
when interop is added later.

In a `.cljc` file the same rule applies to the JVM-only code: when a `#?(:clj …)` or `#?@(:clj …)` branch does Java
interop, the file gets the line, itself inside a reader conditional:

```clojure
#?(:clj (set! *warn-on-reflection* true))
```

## Style Conventions

**Keywords and Metadata:**

- Prefer namespaced keywords for internal use: `:query-type/normal` not `:normal`
- Tag variables with `:arglists` metadata if they're functions but wouldn't otherwise have it

**Time/date: `java-time.api :as t` and `u.date`, not `java.time.*` direct interop:**

```clojure
;; bad — Claude default, requires java.time interop
(:import (java.time LocalDate))
... (LocalDate/now) ...

;; good
(:require
 [java-time.api :as t]
 [metabase.util.date-2 :as u.date])
... (t/local-date) ...
... (u.date/parse "2024-01-01") ...
```

Only `(:import (java.time X))` when interop with a Java method genuinely needs the class.

**A branch that yields `nil` is a `when` or `when-not`, not an `if` with a `nil` arm:**

```clojure
;; good
(when-not (= agg :count)
  (unsupported "%s over * has no Metabase equivalent" (name agg)))

;; bad
(if (= agg :count)
  nil
  (unsupported "%s over * has no Metabase equivalent" (name agg)))
```

The same goes for `(if c x nil)`: write `(when c x)`.

**A local binding never shadows a `clojure.core` var or a var in the current namespace:**

```clojure
;; good
(defn field-metadata [field-name field-base-type] ...)
(let [{entity-type :type} entity] ...)

;; bad
(defn field-metadata [name base-type] ...)      ; `name` is clojure.core/name; `base-type` is a fn in this ns
(let [{:keys [type]} entity] ...)               ; `type` is clojure.core/type
```

Qualify the name instead: `field-name`, `entity-type`, `table-alias`, `unsupported-metrics`. Watch `:keys`
destructuring in particular, since it names the local after the key. kondo's `:shadowed-var` linter finds these.

**An ID takes its entity's ID schema, never a general one like `pos-int?`:**

```clojure
;; good
(mu/defn table-ref [table-id :- ::lib.schema.id/table] ...)

;; bad
(mu/defn table-ref [table-id :- pos-int?] ...)
```

`metabase.lib.schema.id` has a schema for every entity with an ID (`::lib.schema.id/database`, `::table`, `::field`,
`::card`, ...). Some modules define their own equivalents for their entities; those are fine to use instead.

**A no-argument function passed around is a `thunk`, not an `f`:**

```clojure
;; good
(defn with-context [context thunk]
  (thunk))

;; bad
(defn with-context [context f]
  (f))
```

**Find one element with `m/find-first`, not `(first (filter ...))`:**

```clojure
;; good
(m/find-first #(= metric-name (:name %)) metrics)

;; bad
(first (filter #(= metric-name (:name %)) metrics))
```

`medley.core` is aliased as `m`. It says what is meant.

**Check non-emptiness with `seq`, not `count`:**

```clojure
;; bad — `count` realizes the whole seq into memory just to test emptiness
(let [prompts (map build-prompt items)]
  (when (pos? (count prompts))
    (t2/insert! :model/Prompt prompts)))

;; good — `seq` realizes one cell; `insert!` streams the rest
(let [prompts (map build-prompt items)]
  (when (seq prompts)
    (t2/insert! :model/Prompt prompts)))
```

**Feed `into` a transducer, not a lazy seq:**

```clojure
;; good
(into {} (map f) coll)
(into [] (comp (filter pred) (map f)) coll)

;; bad
(into {} (map f coll))
(into [] (map f (filter pred coll)))
```

When a function has an arity that returns a transducer and one that returns a lazy seq (`map`, `map-indexed`,
`filter`, `remove`, `keep`, `distinct`, `take`, `partition-all`, ...), use the transducer arity and pass the
collection to `into`. The lazy seq is an intermediate allocation `into` has to walk; the transducer form skips it, and
several steps compose with `comp`.

**Define types, records and protocols with Potemkin's `deftype+`, `defrecord+` and `defprotocol+`:**

```clojure
;; bad — every reload of the namespace makes a new class or a new protocol
(deftype BirdFeeder [seeds]
  ...)

(defrecord Bird [species]
  ...)

(defprotocol Feedable
  (feed [this seeds]))

;; good
(:require
 [potemkin :as p])

(p/deftype+ BirdFeeder [seeds]
  ...)

(p/defrecord+ Bird [species]
  ...)

(p/defprotocol+ Feedable
  (feed [this seeds]))

```

When a namespace is reloaded in the REPL, the Potemkin macros keep the existing class or protocol unless its
definition has changed. The core macros replace it on every reload, which breaks the instances and the
implementations of it that already exist in the REPL session. Potemkin is JVM-only: the guide for `.cljc` and `.cljs`
files has the form for a `.cljc` file.

**Prefer Clojure core functions to Java interop:**

| Interop                                                               | Use                                                    |
| --------------------------------------------------------------------- | ------------------------------------------------------ |
| `(.length s)`                                                         | `(count s)`                                            |
| `(Math/round x)`, `(Math/floor x)`, `(Math/pow x y)`                  | `(math/round x)` … from `[clojure.math :as math]`      |
| `(Long/parseLong s)`, `(Double/parseDouble s)`, `(UUID/fromString s)` | `(parse-long s)`, `(parse-double s)`, `(parse-uuid s)` |
| `(instance? java.util.UUID x)`                                        | `(uuid? x)`                                            |
| `(class x)`                                                           | `(type x)`                                             |
| `(.getMessage e)`, `(.getCause e)`                                    | `(ex-message e)`, `(ex-cause e)`                       |
| `(Character/isWhitespace c)`                                          | `(str/blank? (str c))`                                 |
| `(.toUpperCase s Locale/ENGLISH)`, `(.toLowerCase s Locale/ENGLISH)`  | `(u/upper-case-en s)`, `(u/lower-case-en s)`           |

The core function compiles as ClojureScript too, so the code needs no reader conditional when its file becomes `.cljc`,
and it needs no type hint.

The `parse-` functions return nil for a string that they cannot parse, where the Java methods throw: handle the nil.
`parse-boolean` is not `Boolean/parseBoolean`: it returns nil for anything but `"true"` and `"false"` in lower case.
`(type x)` is `(class x)` unless `x` has `:type` metadata.

**Throw `ex-info`, not a Java exception class:**

```clojure
;; bad
(throw (Exception. (tru "No magnitude known for {0}" coercion-type)))

;; good
(throw (ex-info (tru "No magnitude known for {0}" coercion-type)
                {:coercion-type coercion-type}))
```

`ex-info` works in ClojureScript, and its data map tells whoever catches or logs the exception what it was about: put
the values that explain the failure in the map. Use a Java exception class only where a caller or a Java API needs
that class.

## Tests

**Organization:**

- Break large tests into separate `deftest` forms for logically separate test cases
- Test names should end in `-test` or `-test-<number>`

**Performance:**

- Mark pure function tests `^:parallel`

**Build queries with Lib:**

Every query in a test, fixture data included (`mt/with-temp` sources, `:dataset_query`, request bodies), is built with
`metabase.lib`: `lib/query`, `lib/native-query`, `lib/with-template-tags`, and columns from the metadata provider. Never
a hand-written map, neither legacy (`{:database … :type :native …}`, `:source-table`) nor MBQL 5
(`{:lib/type :mbql/query :stages […]}`). The one exception is a query that must not be valid MBQL 5, in a test that
checks it is refused or converted: write that one by hand, with a comment saying so.

```clojure
;; bad
{:lib/type :mbql/query :database (mt/id) :stages [{:lib/type :mbql.stage/native :native "SELECT 1"}]}
{:database (mt/id) :type :native :native {:query "SELECT 1"}}

;; good
(lib/native-query (mt/metadata-provider) "SELECT 1")
(lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1")
(let [mp (mt/metadata-provider)]
  (lib/query mp (lib.metadata/table mp (mt/id :orders))))
```

**No `mt/mbql-query` in new tests:**

Do not use `mt/mbql-query`, `mt/query`, `mt/native-query` or `mt/run-mbql-query` in a new test. They are deprecated:
the first three return legacy MBQL and the last runs a legacy MBQL query. Build the same query with `lib/query` (or
`lib/native-query`) and a metadata provider. Which provider depends on what the test needs:

- `(mt/metadata-provider)` when the test needs objects that really exist in the app DB: it runs the query, calls an
  API endpoint, or reads rows back.
- `meta/metadata-provider` (`metabase.lib.test-metadata`) when the code can be tested with objects that do not exist
  in the app DB. Such a test needs no database, so it is fast and can be `^:parallel`.

With `meta/metadata-provider`, add the Cards, Segments and other objects the test needs with
`lib.tu/mock-metadata-provider` (`metabase.lib.test-util`) instead of `mt/with-temp`.

```clojure
;; bad
(mt/mbql-query orders {:aggregation [[:count]], :breakout [$product_id]})
(mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query orders)}]
  ...)

;; good: the test needs real objects in the app DB
(let [mp (mt/metadata-provider)]
  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
      (lib/aggregate (lib/count))
      (lib/breakout (lib.metadata/field mp (mt/id :orders :product_id)))))

;; good: metadata is enough, so nothing has to exist in the app DB
(-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
    (lib/aggregate (lib/count))
    (lib/breakout (meta/field-metadata :orders :product-id)))

;; good: a Card from a mock metadata provider instead of `mt/with-temp`
(let [mp (lib.tu/mock-metadata-provider
          meta/metadata-provider
          {:cards [{:id            1
                    :name          "Orders"
                    :database-id   (meta/id)
                    :dataset-query (lib/query meta/metadata-provider (meta/table-metadata :orders))}]})]
  (lib/query mp (lib.metadata/card mp 1)))
```

Existing tests may keep their `mt/mbql-query` calls. When code under test stops accepting legacy MBQL, give those
tests a small wrapper that converts the query with `lib/query` and then calls the real function, rather than rewriting
every query.

**Asserting a key is absent with `=?`:**

`=?` reads an expected map as a pattern: every key in it must match, and keys it leaves out are ignored. An expected
vector must be as long as the actual one. To assert that a key is NOT present, give it the expected value
`(symbol "nil #_\"key is not present.\"")`, inline in the expected map. It prints as `nil #_"key is not present."` in a
failure. Do not write `nil` for this: `nil` matches only a key that is present with a `nil` value, and fails when the
key is absent. Do not add a separate `contains?` assertion either.

```clojure
;; bad: fails when :join-alias is absent, which is the case the test wants to pass
(is (=? [:field {:join-alias nil} 1]
        (lib/ref col)))

;; bad: a second assertion for something the pattern can say
(is (=? [:field {} 1]
        (lib/ref col)))
(is (not (contains? (second (lib/ref col)) :join-alias)))

;; good
(is (=? [:field {:join-alias (symbol "nil #_\"key is not present.\"")} 1]
        (lib/ref col)))
```

When an exact `=` becomes `=?`, for example because the value now carries `:lib/uuid`s, check what the `=` asserted by
omission (an option that was not added, a clause that was removed) and keep it with this idiom.

**Redefining `defn`-vars under test:**

Use `mt/with-dynamic-fn-redefs` instead of `with-redefs` when stubbing `defn`/`defn-` vars — plain `with-redefs` is not parallel-test-safe and a clj-kondo hook (`:metabase/prefer-with-dynamic-fn-redefs`, see `.clj-kondo/config.edn`) will warn. `with-redefs` is still fine for `def` / dynamic var rebinding.

```clojure
;; bad — flagged by the linter, not safe under :parallel tests
(with-redefs [my.ns/some-fn (fn [_] :stub)] (do-test))

;; good
(mt/with-dynamic-fn-redefs [my.ns/some-fn (fn [_] :stub)] (do-test))
```

**Async tests: no bare `Thread/sleep` — use `deref` with a timeout sentinel:**

A fixed sleep is the #1 source of CI flake. Tests should fail fast and loud when a contract is violated, not hang or sleep through the bug.

```clojure
;; bad — flaky on slow CI, silent on actual failure
(Thread/sleep 300)
(is (= :expected @seen))

;; good — fails fast with a clear message
(let [v (deref some-promise 1000 ::timeout)]
  (is (not= ::timeout v) "promise never delivered")
  (is (= :expected v)))
```

## Modules

**OSS Modules:**

- Follow `metabase.<module>.*` pattern
- Source in `src/metabase/<module>/`

**Enterprise Modules:**

- Follow `metabase-enterprise.<module>.*` pattern
- Source in `enterprise/backend/src/metabase_enterprise/<module>/`

**Module Structure:**

- REST API endpoints go in `<module>.api` or `<module>.api.*` namespaces
- Put module public API in `<module>.core` using Potemkin imports, or `shared.ns/import-fns` when the file is `.cljc` or `.cljs`
- Put Toucan models in `<module>.models.*`
- Put settings in `<module>.settings`
- Put schemas in `<module>.schema`

**Module Linters:**

- Do not cheat module linters with `:clj-kondo/ignore [:metabase/modules]`

**Enterprise/OSS split: use `defenterprise`, not protocols or runtime feature checks:**

The OSS namespace defines the fallback body and names the EE namespace; the EE namespace overrides with the same fn name and a `:feature` clause naming the premium-features flag that gates the override. Both files use the same docstring shape — describe behavior on both sides.

```clojure
;; src/metabase/remote_sync/core.clj  (OSS)
(defenterprise collection-editable?
  "Returns whether remote-synced collections are editable.
   Always true on OSS; EE consults the remote-sync settings."
  metabase-enterprise.remote-sync.core
  [_collection]
  true)

;; enterprise/backend/src/metabase_enterprise/remote_sync/core.clj  (EE)
(defenterprise collection-editable?
  "EE override — respects the synced-collections-editable? setting."
  :feature :remote-sync
  [collection]
  (or (synced-collections-editable?) (not (synced? collection))))
```

`defenterprise-schema` is the malli-schema variant. Required from `[metabase.premium-features.core :refer [defenterprise defenterprise-schema]]`. The OSS body is what runs when the feature flag is off — never write `(when (premium/has-feature? ...) ...)` in user code; let `defenterprise` route.

**Security gates fail *open* under `:feature` — use `:feature :none` and check manually.** The router (`dynamic-ee-oss-fn`) calls the EE body only when both the EE namespace is loaded *and* the token currently grants the feature; otherwise it falls back to the OSS body. For a permissive default (`collection-editable?` → `true`) that's fine. But for a *restriction* — sandboxing, impersonation, row-level filtering — the OSS fallback is the unrestricted answer, so a temporarily lost/expired token silently downgrades a sandboxed user to full access. **Fail open.** When the EE override is what *decides whether to restrict*, gate it with `:feature :none` (which always routes to the EE body once EE code is loaded) and check the feature explicitly inside, so token loss fails *closed*:

```clojure
;; enterprise/.../sandbox/api/util.clj — the gate that detects whether a user is sandboxed
(defenterprise enforced-sandboxes-for-user
  "..."
  ;; :none so we can decide whether sandboxing is *configured* even when the feature
  ;; isn't currently available — letting us BLOCK requests that would otherwise be
  ;; sandboxed, instead of returning the permissive OSS fallback. Fail closed.
  :feature :none
  [user-id]
  ...)
```

Reach for this only for the detection/enforcement decision point. Downstream functions that merely *act* on an already-made decision can keep their normal `:feature :sandboxes` gate.

## REST API Endpoints

**Required Elements:**

- All new endpoints must have response schemas (`:- <schema>` after route string)
- All endpoints need Malli schemas for parameters (detailed and complete)
- All new REST API endpoints MUST HAVE TESTS

**Endpoint shape: `api.macros/defendpoint`, four positional arglist:**

```clojure
(api.macros/defendpoint :get "/:key/callback"
  "OIDC callback for a specific provider."
  [{provider-key :key} :- [:map [:key ProviderKey]]
   _query-params
   _body
   request]
  (oidc-integration/sso-callback provider-key request))
```

The arglist is **always 4 positional bindings** in this order: `route-params`, `query-params`, `body`, `request`. Use `_`-prefixed names for unused ones. Each one gets a Malli schema via `:- <schema>` (omit when `_`). The HTTP verb is a keyword (`:get`/`:post`/`:put`/`:delete`), not a symbol. Required as `[metabase.api.macros :as api.macros]`.

**Naming Conventions:**

- Query parameters use kebab-case
- Request bodies use `snake_case`
- Routes use singular nouns (e.g., `/api/dashboard/:id`)

**Behavior:**

- `GET` endpoints should not have side effects (except analytics)
- `defendpoint` forms should be small wrappers around Toucan model code

**Closed response maps:**

Tag response Malli `:map` schemas with `{:closed true}` so the generated OpenAPI / TypeScript types reject extra keys. Open maps emit `additionalProperties: true`, which produces weak frontend types and makes discriminated unions ineffective. Tighten domain types in the same pass (`pos-int?` rather than `:int` when zero branches elsewhere).

```clojure
;; weak
{:status 200 :body [:map [:status [:= :generated]] [:prompt_count :int]]}

;; tight
{:status 200 :body [:map {:closed true}
                    [:status [:= :generated]]
                    [:prompt_count pos-int?]]}
```

## MBQL (Metabase Query Language)

**Restrictions:**

- No raw MBQL introspection outside of `lib`, `lib-be`, or `query-processor` modules
- Use Lib and MBQL 5 in new source code; avoid legacy MBQL
- A query cannot be converted to legacy MBQL: `lib/->legacy-MBQL` (`metabase.lib.convert/->legacy-MBQL`) has been
  removed, and the rest of legacy MBQL support will follow. Do not write code that needs a query in legacy shape. Code
  that is handed a legacy query converts it to MBQL 5 once, where it comes in (`lib-be/normalize-query`, or `lib/query`
  with a metadata provider), and works with MBQL 5 from there
- Don't add to or change the legacy MBQL schema (`metabase.legacy-mbql.schema` and `legacy_mbql/schema/`). Add new
  clauses, options and keys to the MBQL 5 schema in `lib.schema` only. A new clause, option or key needs no legacy MBQL
  equivalent. Don't add `->mbql5` methods in `metabase.lib.convert` for it, or tests that convert it

## Database and Models

**Naming:**

- Model names and table names should be singular nouns
- Application database uses `snake_case` identifiers

**Best Practices:**

- Use `t2/select-one-fn` instead of fetching entire rows for one column
- Put correct behavior in Toucan methods, not separate helper functions

## Drivers

**Documentation:**

- New driver multimethods must be mentioned in `docs/developers-guide/driver-changelog.md`

**Implementation:**

- Driver implementations should pass `driver` argument to other driver multimethods
- Don't hardcode driver names in implementations
- Minimize logic inside `read-column-thunk` in JDBC-based drivers

## Miscellaneous

**Examples:**

- Example data should be bird-themed if possible

**Linter Suppressions:**

The right shape is a **reader-discard map** placed directly above the form being silenced, listing the rule keywords explicitly:

```clojure
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/api_key" ...)
```

For a single require entry, hang it as metadata on that entry:

```clojure
(:require
 ^{:clj-kondo/ignore [:deprecated-namespace :discouraged-namespace]}
 [metabase.query-processor.store :as qp.store])
```

Common Metabase-specific rules you'll see: `:metabase/modules`, `:metabase/validate-defendpoint-route-uses-kebab-case`, `:metabase/validate-defendpoint-has-response-schema`, `:metabase/prefer-with-dynamic-fn-redefs`, `:deprecated-namespace`, `:discouraged-namespace`. Don't use the keyword form (`#_:clj-kondo/ignore`); always the map form so it's grep-able by which rule(s) are suppressed.

**Configurable Options:**

- Don't define configurable options that can only be set with environment variables
- Use `:internal` `defsetting` instead

**Setting visibility:**

- Pick the narrowest `:visibility` from the table in the `defsetting` docstring. Only `:public`, `:authenticated`
  and `:settings-manager` let Settings Managers change a setting.
- If only admins may change a setting but everyone must read it, even before login (like `enable-password-login`),
  use `:admin-write-public-read`. If only logged-in users must read it, use `:admin-write-authed-read`.
- Don't hardcode sets of visibilities or compare `:visibility` with `:admin`. Use the helpers in
  `metabase.settings.core`: `anonymous-readable-visibilities`, `authenticated-readable-visibilities`,
  `current-user-readable-visibilities` with `can-read-setting?`, and `admin-write-only?`.


## Metabase Helpers — Quick Reference

Metabase and its libraries have **many** helper functions to make code more readable. Don't hand-roll things that already exist! Reach for the right helper *the first time*.

Organized by **problem you're solving**, not by namespace.

## "I wrote this — use that instead" cheat sheet

*Authors: prefer the right column. Reviewers: flag the left column in PRs.*

| You wrote                                                            | Reach for                            | When NOT to                                                       |
| -------------------------------------------------------------------- | ------------------------------------ | ----------------------------------------------------------------- |
| `(vec (keep f xs))`                                                  | `(u/keepv f xs)`                     | —                                                                 |
| `(let [x (...)] (side-effect!) x)`                                   | `(u/prog1 (...) (side-effect!))`     | — (`<>` anaphor binds the result)                                 |
| `(into {} (map (juxt k identity)) xs)`                               | `(u/index-by k xs)`                  | —                                                                 |
| `(into {} (map (juxt k vf)) xs)`                                     | `(u/index-by k vf xs)`               | —                                                                 |
| `#(compare %2 %1)`                                                   | `u/reverse-compare`                  | —                                                                 |
| `(:col (t2/select-one [Model :col] …))`                              | `(t2/select-one-fn :col Model …)`    | —                                                                 |
| `(or (:k m) default)`                                                | `(:k m default)`                     | **The value can be present-but-nil** (hydrated DB null, etc.)     |
| `(let [x (...)] (if x then else))`                                   | `(if-let [x (...)] then else)`       | —                                                                 |
| `(filter #(= :a (:type %)) coll)` + same for `:b` …                  | `(group-by :type coll)` then dispatch | —                                                                 |
| `(->> xs (map f) (remove g) (mapv h))`                               | `(into [] (comp (map f) (remove g) (map h)) xs)` | when readability of the threading wins                  |
| `(into {} (map f xs))`, `(into [] (filter p xs))`                    | `(into {} (map f) xs)`, `(into [] (filter p) xs)` | —                                                      |
| nested `let` / `if` / `if-let`                                       | `b/cond` with `:let`                 | a 2-level nest may be clearer as-is                               |
| `(let [{:keys [k]} arg] …)` as first form of body                    | destructure in the arg list           | when the destructure also references something computed in `let` |
| `(or (:k m) (get m (name k)))` per field                             | normalize once: `(update-keys m keyword)` then plain `:k` | when you genuinely need both shapes per-field             |

## `metabase.util` (commonly aliased `[metabase.util :as u]`)

Sequences / collections:
- `(u/keepv f coll)` — like `keep` but returns a vector (eager).
- `(u/index-by kf coll)` / `(u/index-by kf vf coll)` — `{(kf x) (vf x)}` map.

Strings (locale-safe):
- `(u/lower-case-en s)`, `(u/upper-case-en s)` — DO use these instead of `clojure.string/lower-case`/`upper-case` whenever the result feeds into matching/comparison; the locale-default versions break on Turkish `i`.
- `(u/qualified-name x)` — keyword → `"ns/name"` or `"name"`; symbol → `(name x)`; string → identity.

Control flow:
- `(u/prog1 first-form & body)` — anaphoric. Result of `first-form` is bound to `<>`. Returns first-form's value. Use for "do a thing, side-effect using its result, return the thing."
- `(u/the-id x)` — get an entity id from an int or an instance.

Comparators:
- `(u/reverse-compare x y)` — `(compare y x)`. Pass as a sort comparator: `(sort-by f u/reverse-compare coll)`.

Other:
- `(u/conflicting-keys m1 m2)` — keys present in both with different values.

The full `metabase.util.cljc` is ~1300 lines — when in doubt, grep it.

## `metabase.util.namespaces` (aliased `shared.ns`)

- `(shared.ns/import-fns [other-ns f1 f2] [another-ns f3])` — re-export defns from another ns through the current ns. The `:require [other-ns :as other-ns]` alias **must stay** — clj-kondo may flag it as unused but it's needed at macro expansion. Add a `;; needed for import-fns` comment so it doesn't get auto-stripped.
- `[other-ns [f1 new-name]]` in that list imports `f1` as `new-name`. `(shared.ns/import-fn other-ns/f1 new-name)` imports one var.

In a `.cljc` or `.cljs` file, import vars with `import-fns` and never with a reader conditional around
`p/import-vars`: see the guide for `.cljc` and `.cljs` files.

## Toucan 2 (aliased `[toucan2.core :as t2]`)

Single-field reads (avoids fetching whole rows):
- `(t2/select-one-fn :col Model :id 123)` — projection-friendly: when `f` is a keyword, only that column is fetched. Use instead of `(:col (t2/select-one [Model :col] …))`.
- `(t2/select-fn-set f Model & conditions)` — set of `(f row)` values.
- `(t2/select-fn-vec f Model & conditions)` — vector of `(f row)` values.
- `(t2/select-pks-set Model & conditions)` — set of PKs.

Existence / counts:
- `(t2/exists? Model & conditions)` → boolean.
- `(t2/count Model & conditions)` → long.

Writes:
- `(t2/insert-returning-instances! Model row-or-rows)` — returns the rows with PKs set.
- `(t2/insert-returning-pks! Model row-or-rows)` — just the PKs.
- `(t2/update! Model id-or-conditions changes)`.
- `(t2/delete! Model id-or-conditions)`.

Transactions:
- `(t2/with-transaction [t-conn] body…)` — opens a txn on the app DB conn.

Hydration:
- `(t2/hydrate instances :key1 :key2)` — invokes `:batched-hydrate` methods.
- Define via `(methodical/defmethod t2/batched-hydrate [:model/Foo :the-key] [_ k rows] …)`.

Define a model:
- `(methodical/defmethod t2/table-name :model/Foo [_] :foo_table)`
- `(t2/deftransforms :model/Foo {:col mi/transform-json})` — common: `transform-json`, `transform-secret-value` (encrypts), `transform-keyword`.

## Metabase.util.cond (`[metabase.util.cond :as util.cond]`)

`(util.cond/cond …)` like `cond` but supports interleaved `:let [bindings]` clauses. Lets you flatten cascading `let`/`if`/`if-let`/`let` into a linear spine.

```clojure
(util.cond/cond
  :let [thread (load-thread id)]
  (nil? thread) :not-found

  :let [exploration (load-exploration (:exploration-id thread))
        reason      (gate-check exploration)]
  reason
  (skip! reason)

  :let [pool (build-pool thread)]
  (empty? pool) :skip-no-data

  :else
  (run! thread pool))
```

Use it when a function would otherwise be a staircase of nested forms. Don't reach for it for a single `if`/`let`.

## Schemas — `mr/def` for shared, inline for single-use

When a schema is used in 2+ places or has a name worth documenting, extract it into the registry via `mr/def`:

```clojure
(:require [metabase.util.malli.registry :as mr])

(mr/def ::options
  "Options for Pulse channel rendering."
  [:map
   [:channel.render/include-buttons? {:description "default: false" :optional true} :boolean]])
```

`mr/def` keys are always `::namespaced` keywords; downstream callers reference via the fully-qualified keyword. Single-use schemas stay inline in the `mu/defn`'s `:-` annotation — no need to extract.

**Never bind a schema to a var with plain `def`** (`(def Foo [:map …])`). A named schema always goes through
`mr/def` with a `::qualified` keyword, and other schemas reference it by that keyword, not by var. This holds in
`dev/` and research code too: registered schemas resolve through the default registry, get cached validators and
explainers, and `mr/def` takes a docstring.

The rule holds in a file whose older schemas are bare `def`s: a schema that you add or port there is still an
`mr/def` or an inline schema. A `def` that only gives another schema a second name, or picks a schema per platform
(`(def KeywordOrString #?(:clj ms/KeywordOrString :cljs [:or :keyword :string]))`), is a bare-`def` schema too.

**Use the schema that Lib already has.** Before you define a schema, look in `metabase.lib.schema.*`, and reference
what is there by its keyword: `::lib.schema.common/non-blank-string`, `::lib.schema.id/table`. Do not define the same
schema again under another name.

In Lib, query processor, driver and Honey SQL code, and in every `.cljc` file, use the Lib schema and not the
`metabase.util.malli.schema` (`ms/`) one: `::lib.schema.common/non-blank-string`, not `ms/NonBlankString`. Where Lib
has no schema, write the raw schema: `[:or :keyword :string]`, not `ms/KeywordOrString`.

**A schema for an instance of a class is `(lib.schema.common/instance-of-class SomeClass)`**, not
`[:fn #(instance? SomeClass %)]`:

```clojure
;; bad
[:fn #(instance? java.time.temporal.Temporal %)]

;; good
(lib.schema.common/instance-of-class java.time.temporal.Temporal)
```

`instance-of-class` gives the error message "instance of java.time.temporal.Temporal", gives a JSON schema for the
classes that JSON encodes as strings, and returns the same schema every time it is called with the same class. It
takes more than one class: `(lib.schema.common/instance-of-class LocalDate LocalDateTime)`. It is JVM-only.

### Decoders — `mr/cached` + `mr/explain`, not a `def`'d `mc/coercer`

Building an `mc/decoder` is expensive. Don't bind one with `def` (it is built at load time and goes stale when a
schema it references is re-`mr/def`'d), don't rebuild it on every call, and don't reach for `mc/coercer`, which
builds its own uncached validator. Wrap the decoder in `mr/cached` under a `::namespaced` key inside the function
that uses it, then validate with the cached `mr/explain` / `mr/validate`. The cache is flushed whenever the registry
changes:

```clojure
(defn decode-manifest [m]
  (let [decoder (mr/cached ::decoder ::manifest (fn [] (mc/decoder ::manifest transformer)))
        decoded (decoder m)]
    (if-let [error (mr/explain ::manifest decoded)]
      (throw (ex-info "Invalid manifest" {:errors (me/humanize error)}))
      decoded)))
```

See `metabase.lib.normalize` for the same `mr/cached` pattern with several transformers.

## Malli — `metabase.util.malli`

- `(mu/defn my-fn :- :string [x :- :int, y :- [:maybe :string]] …)` — inline schemas; runtime validation in dev, no-op in prod by default.
- `(mu/disable-enforcement & body)` — wrap test/perf-sensitive blocks.
- Common malli schemas: `:int`, `:string`, `:boolean`, `:keyword`, `:map`, `[:maybe T]`, `[:sequential T]`, `[:enum :a :b]`, `[:map [:k T]]`, `pos-int?`, `nat-int?`.

## i18n — `[metabase.util.i18n :refer [tru deferred-tru]]`

- `(tru "Hello {0}" name)` — translate at call time. Use in request-handling code.
- `(deferred-tru "…")` — translate at read time. Use in static contexts: `defsetting :description`, `defn` metadata `:description`, top-level `def`s of user-visible labels.
- ICU MessageFormat: doubled apostrophe for a literal: `(tru "it''s ready")`. Numbered placeholders: `{0}`, `{1}`.
- **Don't translate** developer-only debug strings (REPL helper text, internal logs).

## Logging — `[metabase.util.log :as log]`

- Levels: `trace`, `debug`, `info`, `warn`, `error`.
- Two flavors per level:
    - `(log/warn "msg")` or `(log/warn e "msg")` — exception first if present.
    - `(log/warnf "fmt %s" arg)` or `(log/warnf e "fmt %s" arg)` — printf-style.
- Don't `(log/warn (format "fmt %s" arg))` — use `warnf`.

## Map / key normalization

When parsing loosely-typed external data (LLM JSON, request bodies) that may have **either** string or keyword keys:

- `(update-keys m keyword)` — top-level keys → keywords (Clojure 1.11+, in `clojure.core`).
- `(clojure.walk/keywordize-keys m)` — recursive (use sparingly; can over-keywordize value strings if they happen to be in nested maps).
- After normalizing once, downstream code uses plain `(:k m)` — don't write `(or (:k m) (get m (name k)))` at every use site.

Other useful map ops:
- `(update-vals m f)` — Clojure 1.11+, in `clojure.core`.
- `(medley.core/map-vals f m)`, `(m/map-keys f m)` — older alternatives. Medley pinned at **1.4** in this repo — `m/index-of` and some other newer fns are NOT available.

## Comparators & sorting

- `(sort-by f u/reverse-compare coll)` — descending.
- Vector comparator: `(sort-by (juxt :primary :secondary) coll)`.
- Use `(- x)` on a primary numeric key to invert: `(sort-by (juxt #(- (:score %)) :id) coll)` (handles ties on ascending `:id`).

## Anti-patterns to avoid

- **`(let [x (do-thing!)] (other-thing! x) x)`** — use `u/prog1`.
- **`(vec (keep …))`, `(vec (map …))`** — use `u/keepv` or a transducer `(into [] (comp …) coll)`.
- **Multiple `filter` passes over the same coll for different `:type`s** — one `(group-by :type coll)`.
- **Per-field string/keyword dual-lookup** — normalize once with `update-keys keyword`.
- **Reaching into another module's tables via raw `:left-join` SQL** — expose a function on the owning model namespace and call that.
- **Snake-case keys on a massaged in-memory map** — appdb-row only. Convert at the parse boundary (e.g., when a json response becomes an internal record).
- **`(double (:k m 0.0))` on a hydrated DB column** — present-but-nil NPEs. Use `(double (or (:k m) 0.0))`.
- **`defmulti` with every impl on one page** — extension story is a fiction. Use a private lookup map + a private fn.
- **`(pos? (count xs))` to test a lazy `xs` for non-emptiness** — `count` forces the whole seq into memory. Use `(seq xs)`. (Rebuilding the seq — `(map f xs)` twice — is the only thing that recomputes; a bound seq caches.)
- **Plain `with-redefs` on a `defn` var in a test** — not parallel-safe; the kondo hook will warn. Use `mt/with-dynamic-fn-redefs`.
- **`(Thread/sleep N)` in an async test** — flake source #1. `(deref p timeout-ms ::timeout)` and assert `not= ::timeout`.
- **`{:k nil}` or a separate `(not (contains? m :k))` to assert a key is absent under `=?`** — `nil` fails on an absent key. Use `(symbol "nil #_\"key is not present.\"")` as the key's expected value. See "Tests".
- **Hand-rolled `(str/split host #":")` for origin/host comparison** — mis-handles IPv6. Use `mw.security/parse-url` (or `try-parse-url` for client-controlled input).
- **`(subs (pr-str huge) 0 N)` on a log path** — the multi-MB string is already allocated. Bind `*print-length*`/`*print-level*` around `pr-str` instead.
- **New retry loop / new "find this column" helper / new transform-source-type predicate** — search first. `metabase.util.retry/with-retry`, `metabase.lib.equality/find-matching-column`, and `metabase.transforms.feature-gating/any-transforms-enabled?` already exist (along with many others). Reviewers ask "isn't there already an X for this?" more than any single idiom.
- **Plain `defn` or `defn-` in a source namespace** — use `mu/defn` in place of `defn`, and `mu/defn-` in place of `defn-`, with a `:- schema` on the return value and on each argument. This holds in every source namespace, `dev/` included, and also in a namespace that uses no `mu/defn` yet. Fall back to plain `defn` only when there is genuinely no contract to state. Helper functions in test namespaces may use plain `defn` and `defn-`.
- **`(:import (java.time …))` + `(LocalDate/now)`** in new code — use `[java-time.api :as t]` + `[metabase.util.date-2 :as u.date]`. Direct `java.time` interop only when a Java API genuinely needs the class.
- **Vanilla `defmethod`** — use `mu/defmethod`, with schemas as for `mu/defn`. A method of a multimethod defined with `methodical/defmulti` is the exception: write it with `methodical/defmethod`, which such a multimethod needs. Do not use `methodical/defmethod` for a multimethod defined with plain `defmulti`.
- **Plain `deftype`, `defrecord` or `defprotocol`** — use Potemkin's `p/deftype+`, `p/defrecord+` and `p/defprotocol+`. A reload in the REPL then keeps the class or protocol, and what already uses it, unless the definition changed. See "Style Conventions".
- **`(.length s)`, `(Math/round x)`, `(Long/parseLong s)`, `(instance? UUID x)`, `(class x)` where a core function does the job** — use `(count s)`, `(math/round x)`, `(parse-long s)`, `(uuid? x)`, `(type x)`. See the table under "Prefer Clojure core functions to Java interop".
- **`(throw (Exception. msg))` or another Java exception class** — `(throw (ex-info msg {…}))`, with the values that explain the failure in the map. See "Throw `ex-info`".
- **`(when (premium/has-feature? :flag) …)` in code** — gate via `defenterprise` so OSS/EE bodies live in their respective namespaces; never sprinkle runtime feature checks.
- **`(set! *warn-on-reflection* true)` missing from a file that does Java interop, or present in one that does not** — the line is there to surface reflective calls, so it follows the interop, not the convention of neighbouring files. In `.cljc`, it is `#?(:clj (set! *warn-on-reflection* true))` when a `:clj` branch does interop. See the `*warn-on-reflection*` paragraph under "Code Organization".
- **`(ns … (:require [a :as a] [b :as b]))` on one line; `(:import java.io.File java.net.URI)` bare** — both wrong shapes. Requires one per line under `:require`, imports as `(Package Class)` lists.
- **Inventing a fresh `:as` alias for `metabase.util`, `metabase.util.malli`, `metabase.util.log`, `java-time.api`, etc.** — use the canonical alias (see the table in Style Conventions). Mixing aliases makes `grep`-based discovery worse.
- **`(def Foo [:map …])` for a Malli schema** — `(mr/def ::foo "doc" [:map …])` and reference it as `::foo`, even in `dev/`, and even in a file whose older schemas are bare `def`s. See "Schemas".
- **`ms/NonBlankString` and other `ms/` schemas in Lib, query processor, driver or Honey SQL code, or in a `.cljc` file; a schema that copies one in Lib** — reference the Lib schema, e.g. `::lib.schema.common/non-blank-string`, or write the raw schema where Lib has none. See "Schemas".
- **`[:fn #(instance? SomeClass %)]`** — `(lib.schema.common/instance-of-class SomeClass)`. See "Schemas".
- **`(def decode (mc/decoder ::foo xf))` or `mc/coercer`** — build the decoder inside the fn with `(mr/cached ::key ::foo #(mc/decoder ::foo xf))` and validate with `mr/explain`. See "Decoders".

## When in doubt

- Run `grep -n "defn " src/metabase/util.cljc | head -80` to scan helpers.
- Run `grep -rn "defmacro\|defn-? [a-z-]*\?\b" src/metabase/util.cljc | head` for predicates.
- Check `medley.core/` if it looks "collection-y" — but **Medley is pinned at 1.4** here; new fns aren't available.
- Search the codebase for an existing use of the pattern you're about to write — if no one else does it, there's usually a helper.
