(ns metabase.filters.ask-ai.clauses
  "Check the model's answer and build the MBQL filter clauses of its filters, as the filter bar builds them, so that the
  bar shows each clause as a pill."
  (:require
   [clojure.string :as str]
   [metabase.filters.ask-ai.columns :as ask-ai.columns]
   [metabase.filters.ask-ai.dates :as ask-ai.dates]
   [metabase.filters.ask-ai.logic :as ask-ai.logic]
   [metabase.filters.ask-ai.prompt :as ask-ai.prompt]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.expression :as lib.schema.expression]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.number :as u.number]))

(def ^:private partial-operators
  #{"contains" "does-not-contain" "starts-with" "ends-with"})

(defn- invalid-answer
  "The 422 for an answer with a filter that can't be built. `reason` and `data` go to the log, never to the client."
  [reason data]
  (log/warnf "Ask AI got a filter it can't build: %s" reason)
  ;; only at debug: the model writes the data, so it can repeat the user's prompt or a value of the warehouse
  (log/debugf "The filter that Ask AI can't build: %s" (pr-str data))
  (ex-info (tru "Some of these filters could not be created with the columns of this question.")
           {:status-code 422, :error-code "invalid_filters"}))

(def ^:private max-reason-chars
  "Limit the length of the model's reason that the user sees, in characters."
  300)

(defn- check-not-rejected
  "Throws a 422 with the error code `rejected` when `answer` is rejected, has no filters, or names words of the request
  that no filter expresses. Its message is the model's reason, cut to [[max-reason-chars]], or a fixed sentence when
  there is none."
  [{:keys [status reason filters not_covered]}]
  (when (or (= "rejected" status) (empty? filters) (seq not_covered))
    (let [reason (some-> reason str/trim not-empty)]
      (throw (ex-info (if reason
                        (u/truncate reason max-reason-chars)
                        (tru "Ask AI could not turn this request into filters."))
                      {:status-code 422, :error-code "rejected"})))))

(defn- date-kind? [kind] (contains? #{:date :datetime} kind))

(defn- value-count-fits?
  [kind operator values]
  (let [n (count values)]
    (case (if (date-kind? kind) (ask-ai.dates/value-kind operator) (ask-ai.columns/value-kind operator))
      :none                 (zero? n)
      (:single :unit)       (= 1 n)
      (:range :amount-unit) (= 2 n)
      :multi                (pos? n))))

(defn- parse-number
  "`s` as a number, or nil when it is not a plain finite number. A whole number that is too big for a long is a `:value`
  clause, which keeps all its digits."
  [s]
  (or (parse-long s)
      (some-> (u.number/parse-bigint s) lib/value)
      ;; `parse-double` also reads Java forms such as "5d"
      (when (re-matches #"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?" s)
        (let [d (parse-double s)]
          (when-not (infinite? d) d)))))

(defn- known-values
  "`values`, each in the spelling of the value of `known` that it equals with case ignored, without repeats. With
  `complete?`, a value that equals none of `known` is left out; otherwise it stays as written."
  [values known complete?]
  (let [by-lower (into {} (map (juxt u/lower-case-en identity)) known)]
    ;; TODO (Bartosz 2026-12-17) -- revise the drop of unknown values when the evals show how often the model misses
    ;; the list spelling, such as "Widgets" for "Widget". Two options: keep an unknown value as written and
    ;; rely on `known_values` in the prompt alone, or match a value to the list with a looser rule than case.
    (into []
          (comp (keep #(or (by-lower (u/lower-case-en %)) (when-not complete? %)))
                (distinct))
          values)))

(defn- clause
  "The filter clause of `operator` and the parsed `values` on the prompt column `column`."
  [{:keys [column kind]} operator values]
  (case [kind operator]
    [:boolean "true"]  (lib/boolean-filter-clause := column [true])
    [:boolean "false"] (lib/boolean-filter-clause := column [false])
    (lib/expression-clause (keyword operator)
                           (into [column] values)
                           (if (contains? partial-operators operator) {:case-sensitive false} {}))))

(defn- non-date-clause
  "The clause of a filter on the text, number or boolean prompt column `column`, whose operator and number of values
  are already checked."
  [column column-key operator values]
  (let [values (case (:kind column)
                 (:number :coordinate) (mapv parse-number values)
                 ;; the warehouse compares `=` exactly, so a value that a complete list lacks matches no row
                 :string               (cond-> values
                                         (and (:values column) (#{"=" "!="} operator))
                                         (known-values (:values column) (:values-complete? column)))
                 values)]
    (when-not (every? some? values)
      (throw (invalid-answer "a value is not a number" {:column column-key, :operator operator})))
    (when-not (value-count-fits? (:kind column) operator values)
      (throw (invalid-answer "no known value" {:column column-key, :operator operator})))
    (clause column operator values)))

(defn- filter-clause
  "The clause of one filter of the answer. Throws a 422 when the filter names an unknown column, an operator that its
  column doesn't offer, the wrong number of values for the operator, a number value that isn't a number, a date value,
  number or unit that doesn't fit its date operator, or only values that a complete list of known values doesn't
  have."
  [columns-by-key now {column-key :column, :keys [operator values]}]
  (let [{:keys [kind] :as column} (get columns-by-key column-key)]
    (when-not column
      (throw (invalid-answer "unknown column" {:column column-key})))
    (when-not (some #{operator} (:operators column))
      (throw (invalid-answer "operator not offered" {:column column-key, :operator operator})))
    (when-not (value-count-fits? kind operator values)
      (throw (invalid-answer "wrong number of values" {:column column-key, :operator operator, :count (count values)})))
    (if (date-kind? kind)
      (or (ask-ai.dates/clause (:column column) kind operator values now)
          (throw (invalid-answer "a date value doesn't fit its operator" {:column column-key, :operator operator})))
      (non-date-clause column column-key operator values))))

(defn- logic-tree
  "The tree of the answer's `logic` for `filter-count` filters, as [[ask-ai.logic/parse]] returns it. Throws a 422 for a
  logic that is blank or doesn't parse: it never falls back to `and`, because the user may have asked for something
  else."
  [logic filter-count]
  (or (ask-ai.logic/parse logic filter-count)
      (throw (invalid-answer "invalid logic" {:logic logic, :filter-count filter-count}))))

(defn- combined
  [clauses tree]
  (if (int? tree)
    (nth clauses tree)
    (apply (case (first tree) :and lib/and :or lib/or)
           (map #(combined clauses %) (rest tree)))))

(mu/defn filter-clauses :- [:sequential ::lib.schema.expression/boolean]
  "The MBQL filter clauses of `answer`, to be applied together, for the prompt `columns` that
  [[metabase.filters.ask-ai.columns/prompt-columns]] returned. Its `:filters` combine as its `:logic` says: each part of
  a top-level `and` is a clause of its own, and an `or` is one clause. `now` is the current `ZonedDateTime` in the zone
  the query runs in, for the date operators that count back from today. Throws a 422 with the error code `rejected`
  when the answer is rejected, has no filters or has words in `:not_covered`, and one with `invalid_filters` when the
  logic is blank or invalid or any filter can't be built."
  [columns                            :- [:sequential ::ask-ai.columns/prompt-column]
   {:keys [filters logic] :as answer} :- ask-ai.prompt/answer-schema
   now                                :- (ms/InstanceOfClass java.time.ZonedDateTime)]
  (check-not-rejected answer)
  (let [tree           (logic-tree logic (count filters))
        columns-by-key (u/index-by :key columns)
        clauses        (mapv #(filter-clause columns-by-key now %) filters)]
    (if (and (vector? tree) (= :and (first tree)))
      (mapv #(combined clauses %) (rest tree))
      [(combined clauses tree)])))
