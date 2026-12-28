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
           ;; The argument of a field is its path, not a clause. A map at the end counts as misplaced options, which the
           ;; query builder accepts.
           "field"        (= 1 (count (remove map? args)))
           ("asc" "desc") (and (= 1 (count (remove map? args)))
                               (every? clause? (filter sequential? args)))
           (every? clause? (filter sequential? args))))))

(defn- possible-query?
  "Whether `arguments` hold a notebook `query` whose stages list only clauses.
  Each check must be one that every query that the query builder accepts passes. A stricter check could drop the query
  that the model meant, and leave a wrong one as the only one."
  [arguments]
  (let [stages (when (map? arguments)
                 (get-in arguments [:query :stages]))]
    (and (sequential? stages)
         (every? map? stages)
         (every? #(and (sequential? %) (every? clause? %))
                 (mapcat #(vals (select-keys % [:filters :aggregation :breakout :order-by])) stages)))))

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

  A missing bracket is found only when a closing bracket of the other type follows it. So
  `{\"query\": {\"stages\": []}` gives nil, since a reply that was cut off looks the same."
  [s]
  (let [text-by-value (into {}
                            (keep (fn [[index bracket]]
                                    (let [text      (str (subs s 0 index) bracket (subs s index))
                                          arguments (decoded text)]
                                      (when (possible-query? arguments)
                                        [arguments text]))))
                            (missing-bracket-places s))]
    (when (= 1 (count text-by-value))
      (val (first text-by-value)))))
