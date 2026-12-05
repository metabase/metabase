(ns metabase.search.util
  (:require
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.search.db :as search.db]
   [metabase.search.ingestion.query :as search.ingestion.query]
   [metabase.search.settings :as search.settings]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.string :as u.str]))

;; A MySQL app database can represent a boolean column as 0 or 1.
(defn- as-boolean
  "The boolean SQL would compare `x` as: a boolean itself, or a 0 or 1.
  Nil for anything else."
  [x]
  (cond
    (boolean? x)                 x
    (and (integer? x) (<= 0 x 1)) (= 1 x)))

;; Other numbers are never folded: Clojure equality tells 1M from 1, where SQL does not.
(defn- comparable-literals
  "A pair that Clojure equality compares as SQL would compare `a` and `b`.
  Nil unless both are constants of one kind."
  [a b]
  (cond
    (and (string? a) (string? b))
    [a b]

    (and (or (boolean? a) (boolean? b)) (some? (as-boolean a)) (some? (as-boolean b)))
    [(as-boolean a) (as-boolean b)]))

(defn impossible-condition?
  "An (incomplete) check where queries will definitely return nothing, to help avoid spurious index update queries."
  [where]
  (when (vector? where)
    (case (first where)
      :=   (let [[a b] (rest where)]
             (when-let [[x y] (comparable-literals a b)] (not= x y)))
      :!=  (let [[a b] (rest where)]
             (when-let [[x y] (comparable-literals a b)] (= x y)))
      :and (boolean (some impossible-condition? (rest where)))
      :or  (every? impossible-condition? (rest where))
      false)))

(defn- explode-multipart-ids
  "Split integer IDs from a `multi-part-id-string` like \"123:456\" => (\"123\" \"456\")"
  [multi-part-id-string]
  (str/split multi-part-id-string #":"))

(defn indexed-entity-id->model-index-id
  "Extract the model-index-id from a composite indexed-entity id like <model-index-id>:<model-pk>"
  [indexed-entity-id]
  (-> (explode-multipart-ids indexed-entity-id)
      first
      parse-long))

(defn indexed-entity-id->model-pk
  "Extract the model-pk from a composite indexed-entity id like <model-index-id>:<model-pk>"
  [indexed-entity-id]
  (-> (explode-multipart-ids indexed-entity-id)
      last
      parse-long))

(defn collapse-id
  "Collapse the id of search results that may contain multiple ids (like indexed-entities)."
  [{:keys [id] :as row}]
  (assoc row :id (if (number? id) id (indexed-entity-id->model-pk id))))

;;; ============================================================================
;;; Postgres-specific utilities
;;; ============================================================================

(def ^:private available-tsv-languages
  "Mapping of our available locals to the names of the postgres tsvector languages.
  Queries the pg_ts_config table to find out which languages are actually available.

  Computed on first use rather than at namespace-load time: this namespace is required during the boot require chain,
  before [[metabase.app-db.setup/verify-db-connection]] has run, so querying eagerly turns any app DB connection
  problem into an `ExceptionInInitializerError` that buries the real cause."
  (mdb/memoize-for-application-db
   (fn []
     (if (= :postgres (mdb/db-type))
       (let [default-mapping {:ar    :arabic
                              :ar_SA :arabic
                              :ca    :catalan
                              :da    :danish
                              :en    :english
                              :fi    :finnish
                              :fr    :french
                              :de    :german
                              :hu    :hungarian
                              :id    :indonesian
                              :it    :italian
                              :nb    :norwegian
                              :pt_BR :portuguese
                              :ru    :russian
                              :sr    :serbian
                              :es    :spanish
                              :sv    :swedish
                              :tr    :turkish}
             available-languages (->> (search.db/pg-text-search-configs)
                                      (map :cfgname)
                                      (map keyword)
                                      set)]
         (into {} (filter (comp available-languages val) default-mapping)))
       {}))))

(defn tsv-language
  "Get the appropriate text search configuration language for Postgres tsvector operations."
  []
  (if-let [custom-language (search.settings/search-language)]
    custom-language
    (if-let [lang ((keyword (i18n/site-locale-string)) (available-tsv-languages))]
      (name lang)
      "simple")))

(defn- quote* [s]
  (str "'" (str/replace s "'" "''") "'"))

(defn negated-term?
  "Whether a search term starts with a hyphen followed by a word character, including Unicode letters and numbers."
  [term]
  (boolean (re-find #"^-[\p{L}\p{N}_]" term)))

(defn- process-phrase [word-or-phrase]
  ;; a phrase is quoted even if the closing quotation mark has not been typed yet
  (cond
    ;; quoted phrases must be matched sequentially
    (str/starts-with? word-or-phrase "\"")
    (as-> word-or-phrase <>
      ;; remove the quote mark(s)
      (str/replace <> #"^\"|\"$" "")
      (str/trim <>)
      (str/split <> #"\s+")
      (map quote* <>)
      (str/join " <-> " <>))

    ;; negation
    (negated-term? word-or-phrase)
    (str "!" (quote* (subs word-or-phrase 1)))

    ;; just a regular word
    :else
    (quote* word-or-phrase)))

(defn- split-preserving-quotes
  "Break up the words in the search input, preserving quoted and partially quoted segments."
  [s]
  (re-seq #"\"[^\"]*(?:\"|$)|[^\s\"]+|\s+" (u/lower-case-en s)))

(defn- process-clause [words-and-phrases]
  (->> words-and-phrases
       (map process-phrase)
       (remove str/blank?)
       (str/join " & ")))

(defn- complete-last-word
  "Add wildcards at the end of the final word, so that we match ts completions."
  [expression]
  (str/replace expression #"(\S+)(?=\s*$)" "$1:*"))

(defn search-clauses
  "Split a search query into OR clauses of required words and quoted phrases, discarding unquoted AND."
  [input]
  (->> (split-preserving-quotes (or input ""))
       (remove str/blank?)
       (partition-by #{"or"})
       (remove #(= (first %) "or"))
       (map #(remove #{"and" "\""} %))
       (remove empty?)
       (mapv vec)))

(defn- token-words
  "The bare words in a token: quotes and a leading negation stripped, phrases split into their words."
  [token]
  (-> token
      (str/replace #"^-|\"" "")
      str/trim
      (str/split #"\s+")))

;; TODO (Chris 2026-09-30) -- A repeated word could also mean "at least that many occurrences": today tsquery ANDs
;; the repeats, so "revenue revenue" matches exactly what "revenue" does. Terms that another term already implies
;; (the bare `revenue` in `"monthly revenue" revenue`) could likewise be dropped from the expression.
(defn- last-word-complete?
  "Whether the final word should match as a prefix of a longer word. Not when it closes a quoted phrase, and not
  when it already appears earlier in the input: a repeated word was evidently typed in full."
  [tokens]
  ;; Bare `and`/`or` connectives are dropped when the expression is built, so the word that gets completed comes
  ;; from the last token that isn't one, not necessarily the last token.
  (let [kept  (remove #{"and" "or"} tokens)
        words (into [] (comp (mapcat token-words) (remove str/blank?)) kept)
        final (last kept)]
    (and (seq words)
         (not (and (str/starts-with? final "\"") (str/ends-with? final "\"")))
         (not-any? #{(peek words)} (pop words)))))

(defn to-tsquery-expr
  "Given the user input, construct a query in the Postgres tsvector query language."
  [input]
  (str
   (when input
     (let [trimmed        (str/trim input)
           tokens         (->> (str/replace trimmed "\\" "\\\\")
                               split-preserving-quotes
                               (remove str/blank?))
           ;; The prefix serves search as you type. metabase#88181 measured other prefix rules for Metabot; see it
           ;; before changing this.
           ;; TODO: decide per context whether to complete at all.
           maybe-complete (if (last-word-complete? tokens) complete-last-word identity)]
       (->> (str/replace trimmed "\\" "\\\\")
            search-clauses
            (map process-clause)
            (remove str/blank?)
            (str/join " | ")
            maybe-complete)))))

(defn weighted-tsvector
  "Create a weighted tsvector for Postgres full-text search with the given weight and text."
  ([weight text]
   (weighted-tsvector weight text (tsv-language)))
  ([weight text lang]
   ;; tsvector has a max value size of 1048575 bytes, limit to less than that because the multiple values get
   ;; concatenated together
   ;; `lang` is a `regconfig` and `weight` is a `"char"`; both have to be real SQL literals, since Postgres cannot
   ;; resolve either overload from an `?` parameter bound as `varchar`
   [:setweight
    [:to_tsvector [:literal lang]
     [:cast (u.str/limit-bytes text search.ingestion.query/max-searchable-value-length) :text]]
    [:literal weight]]))
