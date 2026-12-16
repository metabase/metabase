(ns metabase.util.malli.fn
  (:refer-clojure :exclude [fn])
  (:require
   [clojure.core :as core]
   [malli.core :as mc]
   [malli.destructure :as md]
   [malli.error :as me]
   [metabase.config.core :as config]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli.closed-schemas :as mu.closed-schemas]
   [metabase.util.malli.humanize :as mu.humanize]
   [metabase.util.malli.registry :as mr]
   [net.cgrand.macrovich :as macros]))

(set! *warn-on-reflection* true)

(defn- add-default-schemas
  "Malli normally generates wacky default schemas when you use destructuring in an argslist; this never seems to work
  correctly, so just add default schemas manually to circumvent Malli's weird behavior.

    (add-default-schemas '[x {:keys [y]}])
    ;; =>
    [x {:keys [y]} :- [:maybe :map]]"
  [args]
  (if (empty? args)
    args
    (loop [acc [], [x & [y z :as more]] args]
      (let [schema (when (= y :-) z)
            more   (if schema
                     (drop 2 more)
                     more)
            schema (cond
                     schema
                     schema

                     (and (or (map? x)
                              (sequential? x))
                          (= (last acc) '&))
                     [:* :any]

                     (map? x)
                     [:maybe :map]

                     (sequential? x)
                     [:maybe [:sequential :any]])
            acc    (concat acc (if schema
                                 [x :- schema]
                                 [x]))]
        (if (seq more)
          (recur acc more)
          acc)))))

(defn- arity-schema
  "Given a `fn` arity as parsed by [[SchematizedParams]] an `return-schema`, return an appropriate `:=>` schema for
  the arity."
  [{:keys [args], :as _arity} return-schema {:keys [target], :as _options}]
  (let [parsed       (md/parse (add-default-schemas args))
        varargs-info (get-in parsed [:parsed :values :rest :values :arg :values :arg])
        varargs-type (when varargs-info
                       (if (= (:key varargs-info) :map)
                         :varargs/map
                         :varargs/sequential))
        schema       (case target
                       :target/metadata        (if (= varargs-type :varargs/map)
                                                 (vec (concat (butlast (:schema parsed)) [[:* :any]]))
                                                 (:schema parsed))
                       :target/instrumentation (:schema parsed))]
    [:=>
     (cond-> schema
       varargs-type (vary-meta assoc :varargs/type varargs-type))
     return-schema]))

(def ^:private SchematizedParams
  "This is exactly the same as [[malli.experimental/SchematizedParams]], but it preserves metadata from the arglists."
  (mc/schema
   [:schema
    {:registry {"Schema"    any?
                "Separator" [:= :-]
                "Args"      vector? ; [:vector :any] loses metadata, but vector? keeps it :shrug:
                "PrePost"   [:map
                             [:pre {:optional true} [:sequential any?]]
                             [:post {:optional true} [:sequential any?]]]
                "Arity"     [:catn
                             [:args "Args"]
                             [:prepost [:? "PrePost"]]
                             [:body [:* :any]]]
                "Params"    [:catn
                             [:name symbol?]
                             [:return [:? [:catn
                                           [:- "Separator"]
                                           [:schema "Schema"]]]]
                             [:doc [:? string?]]
                             [:meta [:? :map]]
                             [:arities [:altn
                                        [:single "Arity"]
                                        [:multiple [:catn
                                                    [:arities [:+ [:schema "Arity"]]]
                                                    [:meta [:? :map]]]]]]]}}
    "Params"]))

(def ^:private ^{:arglists '([fn-tail])} parse-SchematizedParams
  (mc/parser SchematizedParams))

(defn parse-fn-tail
  "Parse a parameterized `fn` tail with the [[SchematizedParams]] schema. Throw an exception if it cannot be parsed."
  [fn-tail]
  (let [parsed (parse-SchematizedParams (if (symbol? (first fn-tail))
                                          fn-tail
                                          (cons '&f fn-tail)))]
    (when (= parsed ::mc/invalid)
      (let [error     (mr/explain SchematizedParams fn-tail)
            humanized (mu.humanize/humanize error)]
        (throw (ex-info (format "Invalid function tail: %s" humanized)
                        {:fn-tail   fn-tail
                         :error     error
                         :humanized humanized}))))
    parsed))

(defn fn-schema
  "Implementation for [[fn]] and [[metabase.util.malli.defn/defn]]. Given an unparsed parametered fn tail, extract the
  annotations and return a `:=>` or `:function` schema.

  `options` can contain `:target` which is either

  * `:target/metadata`: generate the schema to attach to the metadata for a [[metabase.util.malli.defn/defn]]. For
    key-value varargs like `& {:as kvs}` get a schema like `[:* :any]` in this case since the args aren't parsed to a
    map yet

  * `:target/instrumentation`: generate a schema for use in generating the instrumented `fn` form. `& {:as kvs}` can
    have a real map schema here."

  ([parsed]
   (fn-schema parsed {:target :target/instrumentation}))

  ([parsed options]
   (let [{:keys [return arities]}     (:values parsed)
         return-schema                (:schema (:values return) :any)
         arities-type (:key arities)
         arities-value (:values (:value arities))]
     (case arities-type
       :single   (arity-schema arities-value return-schema options)
       :multiple (into [:function]
                       (for [arity (:arities arities-value)]
                         (arity-schema (:values arity) return-schema options)))))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *enforce*
  "Whether [[validate-input]] and [[validate-output]] should validate things or not.

  Setting this to false disables the `:test/pre` and `:test/post` assertions, but not mainstream `:pre` and `:post`.

  Use [[metabase.util.malli/disable-enforcement]] to bind this to false in a dynamic context.

  Note that this var only exists in CLJ land and not in CLJS; in CLJS Malli schemas are just stripped off."
  true)

(defn- maybe-test-prepost [lang preds]
  ;; Perhaps surprisingly, we want to generate the preconditions in CLJS in dev and prod mode - that's because the CLJ
  ;; side compiler is always in prod mode when compiling CLJS. The `:pre` and `:post` conditions are stripped out
  ;; entirely by the shadow-cljs compiler in release mode.
  (when (or (not config/is-prod?)
            (= lang :cljs))
    (case lang
      :cljs preds
      :clj  (for [pred preds]
              `(or (not *enforce*) ~pred)))))

(defn- deparameterized-arity [lang {:keys [body args prepost], :as _arity}]
  (concat
   [(:arglist (md/parse args))]
   (when prepost
     (if (empty? body)
       ;; If the arity is just args and a map literal, it gets parsed as prepost with an empty body.
       ;; That's not really a prepost, but rather the body, so return it untouched.
       [prepost]
       (let [test-pre  (maybe-test-prepost lang (:test/pre  prepost))
             test-post (maybe-test-prepost lang (:test/post prepost))
             pre       (not-empty (into (vec (:pre  prepost)) test-pre))
             post      (not-empty (into (vec (:post prepost)) test-post))]
         [(cond-> {}
            pre  (assoc :pre  pre)
            post (assoc :post post))])))
   body))

(defn deparameterized-fn-tail
  "Generate a deparameterized `fn` tail (the contents of a `fn` form after the `fn` symbol)."
  [lang parsed]
  (let [arities (:arities (:values parsed))
        arities-type (:key arities)
        arities-value (:values (:value arities))
        body (case arities-type
               :single   (deparameterized-arity lang arities-value)
               :multiple (for [arity (:arities arities-value)]
                           (deparameterized-arity lang (:values arity))))]
    body))

(defn deparameterized-fn-form
  "Impl for [[metabase.util.malli.fn/fn]] and [[metabase.util.malli.defn/defn]]. Given a parsed `fn` tail (as parsed
  by [[parsed-fn-tail]]), return a [[clojure.core.fn]] form with the parameters stripped out.

    (deparameterized-fn-form (parse-fn-tail '[:- :int [x :- :int] (inc x)]))
    ;; =>
    (fn [x] (inc x))"
  [lang parsed & [fn-name]]
  `(core/fn ~@(when fn-name [fn-name]) ~@(deparameterized-fn-tail lang parsed)))

(def ^:private throw-args-only-failures?
  "Whether a failed argument check in an `:instrument/args` namespace throws, outside dev and test, instead of logging a
  warning. Set once at startup with `MB_ARG_CHECK_FAILURES=throw`. Any value but `warn` or `throw` logs an error and
  warns."
  (let [mode (config/config-kw :mb-arg-check-failures)]
    (when-not (#{:warn :throw} mode)
      (log/errorf "MB_ARG_CHECK_FAILURES must be warn or throw, got %s: failed argument checks will warn"
                  (pr-str mode)))
    (= :throw mode)))

(defn- schema-paths
  "Where `error` failed, as paths into the schema. They come from the schema, not the value, so unlike [[me/humanize]]
  output they hold nothing a caller sent: no map keys of the value, no message an `:error/fn` built from it."
  [error]
  (mapv :path (:errors error)))

(defn- validate [error-context schema value error-type]
  (when *enforce*
    (when-let [error (mr/explain schema value)]
      (let [details (merge {:type   error-type
                            :schema schema}
                           error-context)]
        (cond
          (or config/is-dev?
              config/is-test?)
          ;; In dev and test, throw an exception that shows the value.
          (let [humanized (me/humanize error {:wrap (core/fn humanize-include-value
                                                      [{:keys [value message]}]
                                                      (str message ", got: " (pr-str value)))})]
            (throw (ex-info (case error-type
                              ::invalid-input  (i18n/tru "Invalid input: {0}" (pr-str humanized))
                              ::invalid-output (i18n/tru "Invalid output: {0}" (pr-str humanized)))
                            (assoc details :error error :humanized humanized :value value))))

          (::args-only error-context)
          ;; An `:instrument/args` namespace reports where the schema failed, never the value or a message built from
          ;; it: nothing a caller sent lands in a log line. Only arguments are checked here.
          (let [message (str "Invalid input"
                             (some->> (:fn-name error-context) (str " to "))
                             " at schema paths " (pr-str (schema-paths error)))]
            (if throw-args-only-failures?
              (throw (ex-info message details))
              (log/warn message details)))

          :else
          ;; Elsewhere outside dev and test (`:instrument/always`), log a warning.
          (log/warn
           (case error-type
             ::invalid-input  (format "Invalid input - Please report this as an issue on Github: %s"
                                      (pr-str (me/humanize error)))
             ::invalid-output (format "Invalid output - Please report this as an issue on Github: %s"
                                      (pr-str (me/humanize error))))
           details))))))

(defn validate-input
  "Impl for [[metabase.util.malli.fn/fn]]; validates an input argument with `value` against `schema` using a cached
  explainer and throws an exception if the check fails."
  [error-context schema value]
  (validate error-context schema value ::invalid-input))

(defn validate-output
  "Impl for [[metabase.util.malli.fn/fn]]; validates function output `value` against `schema` using a cached explainer
  and throws an exception if the check fails. Returns validated value."
  [error-context schema value]
  (validate error-context schema value ::invalid-output)
  value)

(defn- varargs-type [input-schema]
  (-> input-schema meta :varargs/type))

(defn- input-schema-arg-names [[_cat & args :as input-schema]]
  (let [varargs-type (varargs-type input-schema)
        normal-args  (if varargs-type
                       (butlast args)
                       args)]
    (concat
     (for [n (range (count normal-args))]
       (symbol (str (char (+ (int \a) n)))))
     (case varargs-type
       :varargs/sequential ['more]
       :varargs/map        ['kvs]
       nil))))

(defn- input-schema->arglist [input-schema]
  (let [arg-names (input-schema-arg-names input-schema)]
    (vec (if-let [varargs-type (varargs-type input-schema)]
           (concat (butlast arg-names) ['& (case varargs-type
                                             :varargs/sequential (last arg-names)
                                             :varargs/map        {:as (last arg-names)})])
           arg-names))))

(defn- input-schema->validation-forms [error-context [_cat & schemas :as input-schema]]
  (let [arg-names (input-schema-arg-names input-schema)
        schemas   (if (= (varargs-type input-schema) :varargs/sequential)
                    (concat (butlast schemas) [[:maybe (last schemas)]])
                    schemas)]
    (->> (map (core/fn [arg-name schema]
                ;; 1. Skip checks against `:any` schema, there is no situation where it would fail.
                ;;
                ;; 2. Skip checks against the default varargs schemas, there is no situation where [:maybe [:* :any]] is
                ;; going to fail.
                (when-not (= schema (condp = arg-name
                                      'more [:maybe [:* :any]]
                                      'kvs  [:* :any]
                                      :any))
                  `(validate-input ~error-context ~schema ~arg-name)))
              arg-names
              schemas)
         (filter some?))))

(defn- input-schema->application-form [input-schema]
  (let [arg-names (input-schema-arg-names input-schema)]
    (if (= (varargs-type input-schema) :varargs/sequential)
      (list* `apply '&f arg-names)
      (list* '&f arg-names))))

(defn fixup-stacktrace
  "If exception is thrown from the [[validate]] machinery, remove those stack trace elements so the top of the stack is
  the calling function."
  [^Exception e]
  (if (#{::invalid-input ::invalid-output} (-> e ex-data :type))
    (let [trace (.getStackTrace e)
          cleaned (when trace
                    (into-array StackTraceElement
                                (drop-while (comp #{(.getName (class validate))
                                                    (.getName (class validate-input))
                                                    (.getName (class validate-output))}
                                                  #(.getClassName ^StackTraceElement %))
                                            trace)))]
      (doto e
        (.setStackTrace cleaned)))
    e))

(defn- instrumented-arity [error-context check-output? [_=> input-schema output-schema]]
  (let [input-schema           (if (= input-schema :cat)
                                 [:cat]
                                 input-schema)
        arglist                (input-schema->arglist input-schema)
        input-validation-forms (input-schema->validation-forms error-context input-schema)
        result-form            (input-schema->application-form input-schema)
        result-form            (if (and check-output?
                                        output-schema
                                        (not= output-schema :any))
                                 `(->> ~result-form
                                       (validate-output ~error-context ~output-schema))
                                 result-form)]
    `(~arglist
      (try
        ~@input-validation-forms
        ~result-form
        (catch Exception ~'error
          (throw (fixup-stacktrace ~'error)))))))

(defn- instrumented-fn-tail [error-context check-output? [schema-type :as schema]]
  (case schema-type
    :=>
    [(instrumented-arity error-context check-output? schema)]

    :function
    (let [[_function & schemas] schema]
      (for [schema schemas]
        (instrumented-arity error-context check-output? schema)))))

(defn- should-capture-schema? [schema]
  (cond
    (keyword? schema)    false
    ;; default varargs schema (no validation)
    (= schema [:* :any]) false
    :else                true))

(defn- capture-input-schema [arity-number input-schema]
  (if (= input-schema :cat)
    [input-schema {}]
    (let [[input-schema-tag & arg-schemas] input-schema]
      (assert (= input-schema-tag :cat))
      (reduce
       (core/fn [[schema captured] arg-schema]
         (if-not (should-capture-schema? arg-schema)
           [(conj schema arg-schema)
            captured]
           (let [symb (symbol (format "&input-schema-%d-%s"
                                      arity-number
                                      (str (char (+ (int \a) (count captured))))))]
             [(conj schema symb)
              (assoc captured symb arg-schema)])))
       [(-> [:cat]
            (with-meta (meta input-schema)))
        {}]
       arg-schemas))))

(defn- capture-arity [arity-number [_=> input-schema return-schema]]
  (let [[input-schema captured] (capture-input-schema arity-number input-schema)]
    (if-not (should-capture-schema? return-schema)
      [[:=> input-schema return-schema]
       captured]
      ;; return schema has to be the same for each arity so use the same symbol across the fn
      [[:=> input-schema '&return-schema]
       (assoc captured '&return-schema return-schema)])))

(defn- capture-function [[_function & arity-schemas]]
  (reduce
   (core/fn [[schema captured] [arity-number arity-schema]]
     (let [[arity-schema arity-captured] (capture-arity arity-number arity-schema)]
       [(conj schema arity-schema)
        (merge captured arity-captured)]))
   [[:function] {}]
   (map-indexed vector arity-schemas)))

(defn- capture-schemas [fn-schema]
  (case (first fn-schema)
    :=>       (capture-arity 0 fn-schema)
    :function (capture-function fn-schema)))

(defn instrumented-fn-form
  "Nota Bene: not safe for expansion into Clojurescript!
  Given a `fn-tail` like

    ([x :- :int y] (+ 1 2))

  and parsed by [[parsed-fn-tail]],

  return an unevaluated instrumented [[fn]] form like

    (mc/-instrument {:schema [:=> [:cat :int :any] :any]}
                    (fn [x y] (+ 1 2)))

  `opts`:

  * `:fn-name`: the name of the plain inner `fn`.
  * `:checked-name`: also check with [[mu.closed-schemas/check-args]] that no argument schema accepts a value of any
    shape.
  * `:args-only?`: check the arguments and not the return value."
  [error-context lang parsed {:keys [fn-name checked-name args-only?]}]
  (let [[fn-schema captured] (capture-schemas (fn-schema parsed))]
    `(let [~'&f ~(deparameterized-fn-form lang parsed fn-name)
           ~@(into [] cat captured)]
       ~@(when checked-name
           [`(mu.closed-schemas/check-args '~checked-name
                                           ~(case (first fn-schema)
                                              :=>       [(second fn-schema)]
                                              :function (mapv second (rest fn-schema))))])
       (core/fn ~'mufn ~@(instrumented-fn-tail error-context (not args-only?) fn-schema)))))

;; ------------------------------ Skipping Namespace Enforcement in prod ------------------------------

(defn instrument-ns?
  "Whether `mu.fn/fn` and `mu/defn` in `namespace` check both their arguments and their return value: in dev and test,
  and in a namespace with `:instrument/always` metadata. [[instrumentation]] also covers `:instrument/args`."
  [namespace]
  (or (true? (:instrument/always (meta namespace)))
      config/is-dev?
      config/is-test?))

(defn instrumentation
  "How `mu/defn`, `mu.fn/fn` and `mu/defmethod` in `namespace` check their schemas:

  * `:full`: arguments and return value. In dev and test, and in a namespace with `:instrument/always` metadata.
  * `:args-only`: arguments only, outside dev and test (prod, e2e), in a namespace with `:instrument/args` metadata. A
    failed check logs a warning, or throws with `MB_ARG_CHECK_FAILURES=throw`.
  * nil: not at all."
  [namespace]
  (cond
    (instrument-ns? namespace)                  :full
    (true? (:instrument/args (meta namespace))) :args-only))

(defn instrumented-error-context
  "`error-context` for a fn instrumented at `level`, an [[instrumentation]] value. An `:args-only` fn's context is
  marked so that [[validate]] reports a failure without the value, and throws with `MB_ARG_CHECK_FAILURES=throw`."
  [error-context level]
  (cond-> error-context
    (= level :args-only) (assoc ::args-only true)))

(defmacro fn
  "Malli version of [[schema.core/fn]].

  Unless it's in a skipped namespace during prod, a form like:

    (fn :- :int [x :- :int] (inc x))

  compiles to something like

    (let [&f (fn [x] (inc x))]
      (fn [a]
        (validate-input {} :int a)
        (validate-output {} :int (&f a))))

  The map arg here is additional error context; for something like [[metabase.util.malli/defn]], it will be something
  like

    {:fn-name 'metabase.lib.field/resolve-field-id}

  for [[metabase.util.malli/defmethod]] it will be something like

    {:fn-name 'whatever/my-multimethod, :dispatch-value :field}

  If compiled in a namespace in [[namespaces-toskip]], during `config/is-prod?`, it will be emitted as a vanilla
  clojure.core/fn form.

  Known issue: this version of `fn` does not capture the optional function name and make it available, e.g. you can't
  do

    (mu/fn my-fn
     ([x] (my-fn x 1))
     ([x y :- :int] (+ x y)))

  If we were to include `my-fn` in the uninstrumented `fn` form, then it would bypass schema checks when you call
  another arity:

    (let [&f (fn my-fn
               ([x] (my-fn x 1))
               ([x y] (+ x y)))]
      (fn
        ([a]
         (&f a))
        ([a b]
         (validate-input {} :int b)
         (&f a b))))

    ;; skips the `:- :int` check on `y` in the 2-arity
    (my-fn 1.0) ;; => 2.0

  Since this is a big gotcha, we are currently not including the optional function name `my-fn` in the generated
  output. We can probably fix this with [[letfn]], since it allows mutually recursive function calls, but that's a
  problem for another day. The passed function name comes back from [[mc/parse]] as `:name` if we want to attempt to
  fix this later."
  [& fn-tail]
  (let [parsed (parse-fn-tail fn-tail)
        ;; Match mu/defn behavior:
        level (macros/case
                :cljs nil
                :clj (instrumentation *ns*))
        lang  (macros/case :cljs :cljs, :clj :clj)]
    (if-not level
      (deparameterized-fn-form lang parsed)
      (let [error-context (instrumented-error-context (if (symbol? (first fn-tail))
                                                        ;; We want the quoted symbol of first fn-tail:
                                                        {:fn-name (list 'quote (first fn-tail))} {})
                                                      level)]
        (instrumented-fn-form error-context lang parsed {:args-only? (= level :args-only)})))))
