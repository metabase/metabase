(ns metabase.metabot.self.json-repair
  "Repair of the JSON that a model writes as the arguments of a tool call.

  This is for Qwen. Qwen3.8 Max often leaves out one closing bracket after a deeply nested argument, such as the `query`
  of `run_query`, when another argument follows it. The repair looks at the text only, so it applies to every model.")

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

(defn- missing-bracket
  "Where `s` lacks one closing bracket: `[index bracket]`, the place to insert it, or nil when `s` lacks none or needs
  more than that one bracket to be balanced."
  [^String s]
  (loop [i 0, expected (), missing nil]
    (if (>= i (.length s))
      ;; Brackets that are open at the end mean that the text was cut off, so what follows is unknown.
      (when (empty? expected) missing)
      (let [c (nth s i)]
        (case c
          \"      (when-let [end (string-end s i)]
                    (recur (inc (long end)) expected missing))
          (\[ \{) (recur (inc i) (cons (closing-bracket c) expected) missing)
          (\] \}) (cond
                    (= c (first expected))
                    (recur (inc i) (rest expected) missing)

                    (and (nil? missing) (= c (second expected)))
                    (recur (inc i) (drop 2 expected) [i (first expected)]))
          (recur (inc i) expected missing))))))

(defn add-missing-bracket
  "Return the JSON text `s` with its one missing closing bracket added, or nil when that does not balance it.

  `{\"a\": [1, 2}` becomes `{\"a\": [1, 2]}`: the `}` shows that a `]` is missing before it. Text that ends with a
  bracket still open, such as `{\"a\": [1, 2`, gives nil, since a reply that was cut off looks the same."
  [s]
  (when-let [[index bracket] (missing-bracket s)]
    (str (subs s 0 index) bracket (subs s index))))
