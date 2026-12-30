(ns metabase.metabot.self.json-repair
  "Repair of the JSON that a model writes as the arguments of a tool call.

  This is for Qwen. Qwen3.8 Max often leaves out one closing bracket in the nested `query` of `run_query` or
  `construct_notebook_query`, most often the `]` of `order-by`. The repair looks at the text only, so it applies to
  every model, but only to arguments that hold a notebook `query`."
  (:require
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private closing-bracket
  {\[ \], \{ \}})

(defn- string-end
  "The index of the quote that closes the string opened at index `start` of `s`, or nil when nothing closes it."
  [^String s start]
  (loop [i (inc (long start))]
    (when (< i (.length s))
      (case (.charAt s i)
        \\ (recur (+ i 2))
        \" i
        (recur (inc i))))))

(defn- missing-bracket-places
  "The places `[index bracket]` where the one closing bracket that `s` lacks can go, or nil when no closing bracket of
  the wrong type shows that one is missing, or when `s` lacks more than one."
  [^String s]
  ;; `expected` holds the brackets that close what is open at `i`. `ends` holds each place before it where a value can
  ;; end, with the bracket that would close what is open there.
  (loop [i 0, expected (), ends [], places nil]
    (if (>= i (.length s))
      ;; Brackets that are open at the end mean that the text was cut off, so what follows is unknown.
      (when (empty? expected) places)
      (let [c      (nth s i)
            closes (first expected)
            ends   (cond-> ends
                     (and closes (#{\, \] \}} c)) (conj [i closes]))]
        (case c
          \"      (when-let [end (string-end s i)]
                    (recur (inc (long end)) expected ends places))
          (\[ \{) (recur (inc i) (cons (closing-bracket c) expected) ends places)
          (\] \}) (cond
                    (= c closes)
                    (recur (inc i) (rest expected) ends places)

                    (and (nil? places) (= c (second expected)))
                    (recur (inc i) (drop 2 expected) ends (filterv #(= closes (peek %)) ends)))
          (recur (inc i) expected ends places))))))

(defn- clause?
  "Whether `x` has the shape of an MBQL clause, `[\"op\" {options} & args]`, at every depth."
  [x]
  (let [[op options & args] (when (sequential? x) x)]
    (and (string? op)
         (map? options)
         (case op
           ;; A field names a column, holds another field, or holds a path of at least 4 names, such as
           ;; `["DB", "SCHEMA", "TABLE", "COLUMN"]`. A value can follow, since the query builder ignores it. But a list
           ;; there that is not a clause, such as `[1, 2]`, can be the value of the comparison around the field.
           "field"        (let [[target & ignored] (remove map? args)]
                            (and (if (sequential? target)
                                   (or (clause? target)
                                       (and (<= 4 (count target)) (not-any? sequential? target)))
                                   (some? target))
                                 (every? clause? (filter sequential? ignored))))
           ("asc" "desc") (and (= 1 (count (remove map? args)))
                               (every? clause? (filter sequential? args)))
           (every? clause? (filter sequential? args))))))

(defn- lone-comparison?
  "Whether `clauses` hold, at any depth, a comparison with nothing to compare to, such as `[\"=\", {}, field]`."
  [clauses]
  (some (fn [[op options & args]]
          (and (contains? #{"=" "!=" "<" "<=" ">" ">=" "in" "not-in"} op)
               (map? options)
               (empty? (rest args))))
        (filter sequential? (tree-seq sequential? seq clauses))))

(defn- possible-query?
  "Whether `arguments` hold a notebook `query` whose stages list only clauses that the query builder can accept.

  Use this only to choose between the places for a missing `]`. The query builder also accepts queries that this
  rejects, such as one with the filter `[\"=\", field, 1]`, which has no options, or `[\"=\", {}, field, [1, 2]]`, whose
  list is not a clause. Such a filter stays wrong wherever the `]` goes, so every place is rejected. But a `}` at
  another place can move all the `filters` into `expressions`, which this does not check."
  [arguments]
  (let [stages (when (map? arguments)
                 (get-in arguments [:query :stages]))]
    (and (sequential? stages)
         (every? map? stages)
         (every? #(and (sequential? %) (every? clause? %))
                 (mapcat #(vals (select-keys % [:filters :aggregation :breakout :order-by])) stages))
         ;; The query builder refuses a comparison with one argument here, but accepts `["<", {}, field]` in `order-by`.
         (not-any? lone-comparison? (mapcat (juxt :filters :aggregation) stages)))))

(defn- decoded
  "The JSON value that is all of `s`, or nil when `s` is not valid JSON."
  [s]
  (try
    (json/decode-document+kw s)
    (catch Exception _ nil)))

(defn add-missing-bracket
  "Return the JSON text `s` of tool arguments with its one missing closing bracket added, or nil when it is not certain
  where the bracket goes.

  `{\"query\": {\"stages\": [{\"aggregation\": [[\"count\", {}]}]}}` lacks the `]` of `aggregation`, and gets it before
  the `}`: at any other place, the text is not valid JSON or not a possible query. But with
  `\"filters\": [[\"or\", {}, a, b, c]}`, the `]` can go after `a`, `b` or `c`, and each is another filter, so the
  result is nil.

  A missing `}` is added only when a single place for it gives valid JSON. In
  `{\"expressions\": {\"x\": a, \"filters\": [b]]`, it can go before `, \"filters\"` or after `[b]`, so the
  result is nil.

  A missing bracket is found only when a closing bracket of the other type follows it. So
  `{\"query\": {\"stages\": []}` gives nil, since a reply that was cut off looks the same."
  [s]
  (let [places           (missing-bracket-places s)
        ;; Only one bracket is missing, so it is the same one at every place.
        ;; For a `}`, every place that gives valid JSON counts, since `possible-query?` can't rule one out.
        candidate?       (if (= \} (peek (first places))) some? possible-query?)
        ;; This stops at the second candidate, which already makes the place uncertain. A text with a long list can have
        ;; thousands of candidates, each with its own copy of the text.
        text-by-value    (reduce (fn [found [index bracket]]
                                   (let [text      (str (subs s 0 index) bracket (subs s index))
                                         arguments (decoded text)
                                         found     (cond-> found
                                                     (candidate? arguments) (assoc arguments text))]
                                     (if (< 1 (count found))
                                       (reduced found)
                                       found)))
                                 {}
                                 places)
        [arguments text] (first text-by-value)]
    (when (and (= 1 (count text-by-value)) (possible-query? arguments))
      text)))
