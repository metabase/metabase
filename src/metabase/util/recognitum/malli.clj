(ns metabase.util.recognitum.malli
  "Malli and recognitum together: [[defproven]] is `rek/defproven` with a Malli schema on any field."
  (:require
   [malli.error :as me]
   [metabase.util.malli.registry :as mr]
   [recognitum.core :as rek]))

(set! *warn-on-reflection* true)

(defn schema-check
  "`true` when `value` fits `schema`, else the humanized explanation."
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
  (and (symbol? x) (= #'rek/checks (resolve x))))

(defn- merge-shape-clause
  "The shape-check clause `clause` of a field with `schema`: the schema runs first, and the clause's body runs only
  when it passes. It keeps the metadata of `clause`, which can name its concerns."
  [[field waits & body :as clause] schema]
  (let [[doc body] (if (and (string? (first body)) (next body))
                     [(first body) (rest body)]
                     [nil body])
        result     (gensym "schema-result")]
    (with-meta
     `(~field ~waits ~@(when doc [doc])
              (let [~result (schema-check ~schema ~field)]
                (if (true? ~result)
                  (do ~@body)
                  ~result)))
     (meta clause))))

(defn- clause-sections
  "`[section x]` for each element `x` of `clauses`, where `section` is the last symbol before `x`, or nil."
  [clauses]
  (map vector (reductions (fn [s x] (if (symbol? x) x s)) nil clauses) clauses))

(defn- rewrite-clauses
  "`clauses` with the shape-check clause of each field in `field->schema` merged with its schema, and with a shape
  check for each schema field that has none. `rek/defproven` takes one `rek/checks` section, so the added checks go
  into it, or into a new one at the front."
  [clauses field->schema]
  (let [has-clause? (set (for [[section clause] (clause-sections clauses)
                               :when (and (seq? clause) (checks-section? section))]
                           (first clause)))
        added       (for [[field schema] field->schema
                          :when (not (has-clause? field))]
                      `(~field [] ~(str "fits " (pr-str schema)) (schema-check ~schema ~field)))
        rewritten   (for [[section x] (clause-sections clauses)]
                      (if (and (seq? x) (checks-section? section) (contains? field->schema (first x)))
                        (merge-shape-clause x (field->schema (first x)))
                        x))]
    (if-let [i (first (keep-indexed (fn [i x] (when (checks-section? x) i)) rewritten))]
      (concat (take (inc i) rewritten) added (drop (inc i) rewritten))
      (concat (when (seq added) (cons `rek/checks added)) rewritten))))

(defmacro defproven
  "`rek/defproven`, where a field may be followed by `:- schema`, a Malli schema:

    (defproven Subscription [type          :- ::subscription-type
                             cron_schedule :- :string
                             ^:optional ui_display_type]
      rek/checks
      ...)

  The schema is the field's shape check. Where the checks also give the field's shape check, the schema runs first
  and the check's body runs only when it passes. A failed schema's data is its humanized explanation."
  {:arglists     '([T [fields*] sections* method-sections*])
   :style/indent [2 nil nil [:defn]]}
  [type-name fields & clauses]
  (let [parsed (parse-fields fields)]
    `(rek/defproven ~type-name ~(mapv first parsed)
       ~@(rewrite-clauses clauses (into {} (filter second) parsed)))))
