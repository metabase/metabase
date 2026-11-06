(ns metabase.util.recognitum.malli
  "Malli and recognitum together.

  - [[defproven]]: `rec/defproven` with a Malli schema on any field.
  - [[defn]]: `mu/defn` whose parameters may name a recognitum type; it takes only sealed values of that type, checked
    on every call, in production too."
  (:refer-clojure :exclude [defn])
  (:require
   [clojure.core :as core]
   [malli.error :as me]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [recognitum.core :as rec]))

(set! *warn-on-reflection* true)

(core/defn schema-check
  "`true` when `value` fits `schema`, else the humanized explanation: the result of a shape check that a field's
  schema makes."
  [schema value]
  (or (mr/validate schema value)
      (let [explanation (mr/explain schema value)]
        (try
          (me/humanize explanation)
          ;; `me/humanize` calls `empty` on the value, which a recognitum value refuses
          (catch UnsupportedOperationException _
            (mapv #(select-keys % [:path :type]) (:errors explanation)))))))

(defn- parse-fields
  "`[field-symbol schema-form-or-nil]` for each field of a field vector in which a field may be followed by
  `:- schema`."
  [fields]
  (loop [[x & more] fields, out []]
    (cond
      (nil? x)
      out

      (= :- (first more))
      (if (next more)
        (recur (nnext more) (conj out [x (second more)]))
        (throw (ex-info (str "defproven: `:-` after " x " needs a schema") {:field x})))

      :else
      (recur more (conj out [x nil])))))

(defn- checks-section?
  [x]
  (and (symbol? x) (= #'rec/checks (resolve x))))

(defn- merge-shape-clause
  "The shape-check clause `clause` of a field with `schema`: the schema runs first, and the clause's body runs only
  when it passes."
  [[field waits & body] schema]
  (let [[doc body] (if (and (string? (first body)) (next body))
                     [(first body) (rest body)]
                     [nil body])
        result     (gensym "schema-result")]
    `(~field ~waits ~@(when doc [doc])
             (let [~result (schema-check ~schema ~field)]
               (if (true? ~result)
                 (do ~@body)
                 ~result)))))

(defn- rewrite-clauses
  "`clauses` with the shape-check clause of each field in `field->schema` merged with its schema, and with a shape
  check for each schema field that has none. `rec/defproven` takes one `rec/checks` section, so the added checks go
  into it, or into a new one at the front."
  [clauses field->schema]
  (let [has-clause? (set (for [[section clause] (map vector (reductions (fn [s x] (if (symbol? x) x s)) nil clauses) clauses)
                               :when (and (seq? clause) (checks-section? section))]
                           (first clause)))
        added       (for [[field schema] field->schema
                          :when (not (has-clause? field))]
                      `(~field [] ~(str "fits " (pr-str schema)) (schema-check ~schema ~field)))
        rewritten   (for [[section x] (map vector (reductions (fn [s x] (if (symbol? x) x s)) nil clauses) clauses)]
                      (if (and (seq? x) (checks-section? section) (contains? field->schema (first x)))
                        (merge-shape-clause x (field->schema (first x)))
                        x))]
    (if-let [i (first (keep-indexed (fn [i x] (when (checks-section? x) i)) rewritten))]
      (concat (take (inc i) rewritten) added (drop (inc i) rewritten))
      (concat (when (seq added) (cons `rec/checks added)) rewritten))))

(defmacro defproven
  "`rec/defproven`, where a field may be followed by `:- schema`, a Malli schema:

    (defproven Subscription [type          :- ::subscription-type
                             cron_schedule :- :string
                             ^:optional ui_display_type]
      rec/checks
      ...)

  The schema is the field's shape check. Where the checks also give the field's shape check, the schema runs first
  and the check's body runs only when it passes. A failed schema's data is its humanized explanation."
  {:arglists     '([T [fields*] sections* method-sections*])
   :style/indent [2 nil nil [:defn]]}
  [type-name fields & clauses]
  (let [parsed (parse-fields fields)]
    `(rec/defproven ~type-name ~(mapv first parsed)
       ~@(rewrite-clauses clauses (into {} (filter second) parsed)))))

;;; ----------------------------------------------- Gates -----------------------------------------------

(core/defn- recognitum-class?
  [x]
  (and (class? x)
       (try
         (rec/checks-of rec/every x)
         true
         (catch clojure.lang.ExceptionInfo _
           false))))

(core/defn- refusal
  "What `x` is, for the message of a refused argument: why it is not a sealed value of the type named `type-name`."
  [type-name x]
  (cond
    (rec/draft? x)                             "a draft: seal it with rec/seal"
    (= type-name (some-> x class .getName))    "a value of an earlier definition of its type"
    (recognitum-class? (class x))              (str "a " (.getName (class x)))
    (map? x)                                   "a plain map"
    :else                                      (pr-str (type x))))

(core/defn check-proven!
  "`x` when it is a sealed value of the current definition of the recognitum type whose class is named `type-name`;
  else throws a 500 that says `what` (the function) refused."
  [type-name x what]
  (if (and (rec/sealed? x) (= type-name (.getName (class x))))
    x
    (throw (ex-info (format "%s takes a sealed %s, not %s" what type-name (refusal type-name x))
                    {:status-code 500
                     :type        type-name}))))

(core/defn- proven-schema
  "`[:one class-name]` when the schema form `schema` names a recognitum type's class, `[:many class-name]` when it
  is `[:sequential T]` of one, else nil. Resolved in `*ns*` when the macro expands."
  [schema]
  (let [class-name (fn [s] (when (symbol? s)
                             (let [c (resolve s)]
                               (when (recognitum-class? c) (.getName ^Class c)))))]
    (cond
      (symbol? schema)
      (some->> (class-name schema) (vector :one))

      (and (vector? schema) (= :sequential (first schema)) (= 2 (count schema)))
      (some->> (class-name (second schema)) (vector :many)))))

(core/defn- gate-arity
  "One arity, `([params] body...)`, with the recognitum schema of each parameter checked before the body."
  [what [params & body]]
  (let [[pre body] (if (and (map? (first body)) (next body)) [(first body) (rest body)] [nil body])
        [params checks]
        (loop [[p & more] params, out [], checks []]
          (cond
            (nil? p)
            [out checks]

            (= :- (first more))
            (let [schema (second more)]
              (if-let [[arity class-name] (proven-schema schema)]
                (do (when-not (symbol? p)
                      (throw (ex-info (str what ": a parameter that takes a proven value must be a symbol, not "
                                           (pr-str p))
                                      {:param p})))
                    (recur (nnext more)
                           ;; the check in the body refuses, so its message names the refusal; Malli's explanation
                           ;; of a draft or a stale value cannot even be printed
                           (conj out p :- (let [described [:fn {:description (str "a sealed " class-name)} `any?]]
                                            (case arity
                                              :one  described
                                              :many [:sequential described])))
                           (conj checks (case arity
                                          :one  `(check-proven! ~class-name ~p ~what)
                                          :many `(run! #(check-proven! ~class-name % ~what) ~p)))))
                (recur (nnext more) (conj out p :- schema) checks)))

            :else
            (recur more (conj out p) checks)))]
    `(~params ~@(when pre [pre]) ~@checks ~@body)))

(defmacro defn
  "`mu/defn` whose parameters may name a recognitum type, `[row :- RecipientRow]` or `[rows :- [:sequential
  RecipientRow]]`: each such argument must be a sealed value of the current definition of the type, checked on every
  call, in production too, before the body runs; anything else is a 500. Other schemas behave as in `mu/defn`."
  {:arglists     '([name :- ret? doc-string? attr-map? [params*] body]
                   [name :- ret? doc-string? attr-map? ([params*] body) +])}
  [fname & more]
  (let [what              (str (ns-name *ns*) "/" fname)
        [ret more]        (if (= :- (first more)) [[:- (second more)] (nnext more)] [nil more])
        [head more]       (split-with #(not (or (vector? %) (seq? %))) more)
        arities           (if (vector? (first more)) [more] more)]
    `(mu/defn ~fname ~@ret ~@head
       ~@(mapv #(gate-arity what %) arities))))
