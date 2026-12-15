(ns metabase-enterprise.metabot.doctor.stemmer
  "The Porter stemmer for English words (M.F. Porter, \"An algorithm for suffix stripping\", 1980). It removes the
  suffixes of a word, so that `connect`, `connected`, `connecting` and `connection` all give `connect`. The doctor's
  docs search stems the words of the docs and of each query with it. It follows Porter's own reference code, which
  changes two rules of the paper: `-bli` gives `-ble` (not only `-abli`), and `-logi` gives `-log`.

  This namespace copies the published algorithm, so it adds no dependency for one small function. An OSS stemmer can
  replace it when there is a reason, for example the need for Snowball's newer English stemmer (Porter2) or for
  stemmers of other languages. Snowball's Java code is in `com.github.rholder/snowball-stemmer` and in Lucene's
  `lucene-analysis-common`."
  (:require
   [clojure.string :as str]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(defn- consonant?
  "True when the letter of `w` at `i` is a consonant: a letter other than a, e, i, o and u, and other than a `y` after
  a consonant."
  [^String w i]
  (case (.charAt w i)
    (\a \e \i \o \u) false
    \y               (or (zero? i) (not (consonant? w (dec i))))
    true))

(defn- measure
  "The `m` of Porter's form `[C](VC){m}[V]` of `s`: the number of times that a consonant comes after a vowel."
  [^String s]
  (loop [i 0, after-vowel? false, m 0]
    (if (= i (count s))
      m
      (let [c? (consonant? s i)]
        (recur (inc i) (not c?) (if (and c? after-vowel?) (inc m) m))))))

(defn- vowel-in?
  [^String s]
  (some #(not (consonant? s %)) (range (count s))))

(defn- double-consonant?
  "True when `s` ends with two of the same consonant, as in `-tt` or `-ss`."
  [^String s]
  (let [n (count s)]
    (and (<= 2 n)
         (= (.charAt s (dec n)) (.charAt s (- n 2)))
         (consonant? s (dec n)))))

(defn- cvc?
  "True when `s` ends with consonant, vowel, consonant, and the last consonant is not w, x or y, as in `hop`."
  [^String s]
  (let [n (count s)]
    (and (<= 3 n)
         (consonant? s (- n 3))
         (not (consonant? s (- n 2)))
         (consonant? s (dec n))
         (not (#{\w \x \y} (.charAt s (dec n)))))))

(defn- strip
  [^String w suffix]
  (subs w 0 (- (count w) (count suffix))))

(defn- ends-with-any
  "The first of `suffixes` that `w` ends with, or nil."
  [w suffixes]
  (some #(when (str/ends-with? w %) %) suffixes))

(defn- longest-first
  "`rules`, a map of `{suffix replacement}`, as pairs with the longest suffix first."
  [rules]
  (sort-by (comp - count key) rules))

(defn- replace-suffix
  "`w` with the longest suffix of `rules` that it ends with replaced, when `(ok? stem)` is true for `w` without that
  suffix. When the longest suffix fails `ok?`, `w` stays as it is: a shorter suffix is not tried."
  [w rules ok?]
  (if-let [[suffix replacement] (some (fn [[suffix :as rule]] (when (str/ends-with? w suffix) rule)) rules)]
    (let [stem (strip w suffix)]
      (if (ok? stem) (str stem replacement) w))
    w))

(defn- step-1a
  "Plurals: `caresses` gives `caress`, `ponies` gives `poni`, `cats` gives `cat`."
  [w]
  (cond
    (ends-with-any w ["sses" "ies"]) (strip w "es")
    (str/ends-with? w "ss")          w
    (str/ends-with? w "s")           (strip w "s")
    :else                            w))

(defn- step-1b-fix
  "The stem that is left when step 1b removes `-ed` or `-ing`: `conflat` gives `conflate`, `hopp` gives `hop` and
  `fil` gives `file`."
  [stem]
  (cond
    (ends-with-any stem ["at" "bl" "iz"])
    (str stem "e")

    (and (double-consonant? stem) (not (#{\l \s \z} (last stem))))
    (subs stem 0 (dec (count stem)))

    (and (= 1 (measure stem)) (cvc? stem))
    (str stem "e")

    :else
    stem))

(defn- step-1b
  "Past tenses and `-ing`: `agreed` gives `agree`, `plastered` gives `plaster` and `motoring` gives `motor`."
  [w]
  (if (str/ends-with? w "eed")
    (if (pos? (measure (strip w "eed"))) (strip w "d") w)
    (if-let [suffix (ends-with-any w ["ed" "ing"])]
      (let [stem (strip w suffix)]
        (if (vowel-in? stem) (step-1b-fix stem) w))
      w)))

(defn- step-1c
  "`happy` gives `happi`, so that it matches `happiness` after the next steps. `sky` stays."
  [w]
  (if (and (str/ends-with? w "y") (vowel-in? (strip w "y")))
    (str (strip w "y") "i")
    w))

(def ^:private step-2-rules
  (longest-first {"ational" "ate", "tional" "tion", "enci" "ence", "anci" "ance", "izer" "ize", "bli" "ble",
                  "alli" "al", "entli" "ent", "eli" "e", "ousli" "ous", "ization" "ize", "ation" "ate",
                  "ator" "ate", "alism" "al", "iveness" "ive", "fulness" "ful", "ousness" "ous", "aliti" "al",
                  "iviti" "ive", "biliti" "ble", "logi" "log"}))

(def ^:private step-3-rules
  (longest-first {"icate" "ic", "ative" "", "alize" "al", "iciti" "ic", "ical" "ic", "ful" "", "ness" ""}))

(def ^:private step-4-rules
  (longest-first (zipmap ["al" "ance" "ence" "er" "ic" "able" "ible" "ant" "ement" "ment" "ent" "ion" "ou" "ism"
                          "ate" "iti" "ous" "ive" "ize"]
                         (repeat ""))))

(defn- step-2
  "Double suffixes to single ones: `relational` gives `relate`, `digitizer` gives `digitize`."
  [w]
  (replace-suffix w step-2-rules #(pos? (measure %))))

(defn- step-3
  "`-ic-`, `-full` and `-ness`: `triplicate` gives `triplic`, `hopeful` gives `hope`."
  [w]
  (replace-suffix w step-3-rules #(pos? (measure %))))

(defn- step-4
  "The last suffix of a long stem: `revival` gives `reviv`, `adoption` gives `adopt`. `-ion` goes only after s or t."
  [w]
  (replace-suffix w step-4-rules (fn [stem]
                                   (and (< 1 (measure stem))
                                        (or (not (str/ends-with? w "ion"))
                                            (#{\s \t} (last stem)))))))

(defn- step-5a
  "A final `e`: `probate` gives `probat`, `rate` stays and `cease` gives `ceas`."
  [w]
  (if (str/ends-with? w "e")
    (let [stem (strip w "e")
          m    (measure stem)]
      (if (or (< 1 m) (and (= 1 m) (not (cvc? stem))))
        stem
        w))
    w))

(defn- step-5b
  "A final double `l` of a long stem: `controll` gives `control`, `roll` stays."
  [w]
  (if (and (str/ends-with? w "ll") (< 1 (measure w)))
    (strip w "l")
    w))

(mu/defn stem :- :string
  "The stem of `word`, a lower-case English word of the letters a to z. A word of two letters or fewer stays as it is."
  [word :- [:re #"^[a-z]*$"]]
  (if (<= (count word) 2)
    word
    (-> word step-1a step-1b step-1c step-2 step-3 step-4 step-5a step-5b)))
