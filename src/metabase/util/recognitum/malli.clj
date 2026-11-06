(ns metabase.util.recognitum.malli
  "Malli and recognitum together.

  - [[defproven]]: `rec/defproven` with a Malli schema on any field.
  - [[defn]]: `defn` whose parameters may name a type, asserted on every call."
  (:refer-clojure :exclude [defn])
  (:require
   [clojure.core :as core]
   [malli.error :as me]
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

(core/defn check-instance!
  "`x` when it is an instance of `cls`, else throws a 500 that says `what` (the function) refused it."
  [^Class cls x what]
  (if (instance? cls x)
    x
    (throw (ex-info (format "%s takes a %s, not %s" what (.getName cls)
                            (cond
                              (rec/draft? x) "a draft: seal it with rec/seal"
                              (map? x)       "a plain map"
                              :else          (pr-str (type x))))
                    {:status-code 500
                     :type        (.getName cls)}))))

(core/defn- gate-arity
  "One arity, `([params] body...)`, with each `x :- Type` or `xs :- [:sequential Type]` parameter asserted before the
  body and its schema removed."
  [what [params & body]]
  (let [[pre body] (if (and (map? (first body)) (next body)) [(first body) (rest body)] [nil body])
        [params checks]
        (loop [[p & more] params, out [], checks []]
          (cond
            (nil? p)
            [out checks]

            (= :- (first more))
            (let [schema (second more)
                  many?  (and (vector? schema) (= :sequential (first schema)) (= 2 (count schema)))
                  type   (if many? (second schema) schema)]
              (when-not (and (symbol? p) (symbol? type))
                (throw (ex-info (str what ": `:-` takes a type, as in [x :- Type] or [xs :- [:sequential Type]], not "
                                     (pr-str [p :- schema]))
                                {:param p})))
              (recur (nnext more)
                     (conj out p)
                     (conj checks (if many?
                                    `(run! #(check-instance! ~type % ~what) ~p)
                                    `(check-instance! ~type ~p ~what)))))

            :else
            (recur more (conj out p) checks)))]
    `(~params ~@(when pre [pre]) ~@checks ~@body)))

(defmacro defn
  "`defn` whose parameters may name a type: `[row :- RecipientRow]` or `[rows :- [:sequential RecipientRow]]`. Each
  such argument is asserted to be an instance of the type, on every call, before the body runs; anything else is a
  500."
  {:arglists '([name doc-string? attr-map? [params*] body]
               [name doc-string? attr-map? ([params*] body) +])}
  [fname & more]
  (let [what        (str (ns-name *ns*) "/" fname)
        [head more] (split-with #(not (or (vector? %) (seq? %))) more)
        arities     (if (vector? (first more)) [more] more)]
    `(core/defn ~fname ~@head
       ~@(mapv #(gate-arity what %) arities))))
