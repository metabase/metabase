(ns metabase.custom-expressions.api
  "`/api/custom-expression` routes.

  Drafts or revises Metabase custom expressions from natural-language requests. The client is responsible for
  compiling and validating the generated expressions."
  (:require
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.metabot.core :as metabot]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private feature-id
  "The feature's entry in the `metabase.metabot.ai` registry."
  :custom-expressions/generate)

(def ^:private expression-modes
  ["aggregation" "expression" "filter"])

(def ^:private max-prompt-chars
  "Limit the length of a request's natural-language prompt, in characters."
  500)

(def ^:private max-source-chars
  "Limit the length of the current formula that a request revises, in characters."
  2000)

(def ^:private max-seq-items
  "Limit the number of items in each request list."
  200)

(def ^:private max-string-input-chars
  "Limit the length of input names and type hints, in characters."
  256)

(def ^:private max-formula-tokens
  ;; a formula needs a few dozen tokens, but reasoning models spend this budget before the forced tool call
  2048)

(def ^:private llm-timeout-ms
  "Limit how long a request waits for the LLM, retries included, in milliseconds."
  60000)

(def ^:private max-name-chars
  "Limit the length of a drafted formula's name, in characters."
  60)

(def ^:private capped-non-blank-string-schema
  [:and ms/NonBlankString [:string {:max max-string-input-chars}]])

(def ^:private type-hint-schema
  [:and
   capped-non-blank-string-schema
   (mu/with-api-error-message
    [:re #"\A[A-Za-z0-9 _./-]+\z"]
    (deferred-tru "Types can only have letters, digits, spaces and _ . / -"))])

(def ^:private escaped-reference-schema
  [:and
   capped-non-blank-string-schema
   (mu/with-api-error-message
    ;; Match a bracketed reference with no unescaped brackets, backslashes or control characters that
    ;; `formatIdentifier` escapes.
    [:re #"\A\[(?:[^\[\]\\\x08\t\n\f\r\x0B]|\\[^\n\r])+\]\z"]
    (deferred-tru "Column, metric and measure names must be references like [Total], with any [ or ] escaped."))])

(def ^:private typed-references-schema
  [:sequential {:max max-seq-items}
   [:map {:closed true}
    [:name escaped-reference-schema]
    [:type {:optional true} [:maybe type-hint-schema]]]])

(mr/def ::request-schema
  ;; The rules on which inputs each mode needs are in [[check-inputs!]], so that their errors have a message.
  [:map {:closed true}
   [:mode        (into [:enum] expression-modes)]
   [:prompt      [:and ms/NonBlankString [:string {:max max-prompt-chars}]]]
   [:columns     typed-references-schema]
   [:metrics     {:optional true} [:maybe typed-references-schema]]
   [:measures    {:optional true} [:maybe typed-references-schema]]
   [:table_name  {:optional true} [:maybe capped-non-blank-string-schema]]
   [:source      {:optional true} [:maybe [:and ms/NonBlankString [:string {:max max-source-chars}]]]]
   [:database_id ms/PositiveInt]])

(mr/def ::response-schema
  [:map {:closed true}
   [:expression ms/NonBlankString]
   [:name       [:and ms/NonBlankString [:string {:max max-name-chars}]]]])

(def ^:private answer-schema
  "The schema of the LLM's answer, which [[generate]] cleans into a `::response-schema`."
  [:map {:closed true}
   [:expression [:string {:description (str "A Metabase custom expression, without a leading =. "
                                            "Empty when nothing in the columns fits the request.")}]]
   [:name       [:string {:description "A short name describing the formula. No quotes."}]]])

(def ^:private shared-rules
  (str
   "Metabase custom expression syntax:\n"
   "- Reference columns as [Column Name], exactly as listed, including any \" → \" for related tables and any "
   "backslash escapes, like \\[ and \\] inside a name.\n"
   "- Strings use double quotes. Numbers are bare. Operators: + - * / = != < > <= >= and or not.\n"
   "- case(condition, value, condition, value, ..., default) for conditional values.\n"
   "- Useful functions: coalesce, concat, lower, upper, trim, length, substring, contains, startsWith, "
   "endsWith, isNull, notNull, isEmpty, between, abs, round, floor, ceil, power, sqrt, log, "
   "year, quarter, month, week, day, weekday, hour, datetimeDiff([Start], [End], \"day\"), "
   "datetimeAdd([A], 1, \"month\"), now().\n"
   "- datetimeDiff([Start], [End], unit) is positive when End is after Start. For the time since a date, put that "
   "date first: datetimeDiff([Created At], now(), \"day\").\n\n"
   "Rules:\n"
   "- Use only the columns listed. Never invent a column.\n"
   "- Pick the closest reasonable interpretation; the user typed a quick phrase, not a spec.\n"
   "- If no listed column can answer the request, return an empty expression.\n"
   "- The name is 1 to 5 words, sentence case, describing the value (\"Average order total\").\n"
   "- The table name, columns, metrics and request are in the <table-name>, <columns>, <metrics> and "
   "<user-request> blocks of the user message, one column or metric per line, with its type in parentheses after "
   "the name when known. Reference column and metric names exactly as they appear, character for character.\n\n"))

(def ^:private aggregation-system-prompt
  (str
   "You write one Metabase custom aggregation for the Values of a summary (a pivot or chart), from a short "
   "natural-language request.\n\n"
   shared-rules
   "Aggregation functions: Count(), CountIf(condition), Sum([A]), SumIf([A], condition), Average([A]), "
   "Median([A]), Min([A]), Max([A]), Distinct([A]), DistinctIf([A], condition), StandardDeviation([A]), "
   "Variance([A]), Percentile([A], 0.9), Share(condition), CumulativeSum([A]), CumulativeCount(). "
   "Count() and CumulativeCount() take no arguments but still need the parentheses. Aggregations can be combined with arithmetic, "
   "like Sum([Total]) / Count(). Share(condition) takes a per-row condition on columns.\n"
   "Metrics, when listed, are already aggregations. Use one as [Metric Name] on its own or combine it with arithmetic, "
   "like [Revenue] / Count(). Never wrap a metric in another aggregation function such as Sum, Share or CountIf. "
   "For the share of rows a counting metric covers, divide it by Count(): [Large orders] / Count().\n\n"
   "Examples:\n"
   "\"avg total\" -> {\"expression\": \"Average([Total])\", \"name\": \"Average total\"}\n"
   "\"how many big orders\" -> {\"expression\": \"CountIf([Total] > 100)\", \"name\": \"Orders over 100\"}\n"
   "\"unique customers\" -> {\"expression\": \"Distinct([User ID])\", \"name\": \"Unique customers\"}\n"
   "\"revenue per order\" -> {\"expression\": \"Sum([Total]) / Count()\", \"name\": \"Revenue per order\"}\n"
   "\"share of discounted\" -> {\"expression\": \"Share(notNull([Discount]))\", \"name\": \"Share discounted\"}"))

(def ^:private expression-system-prompt
  (str
   "You write one Metabase custom column expression to group a summary (a pivot or chart) by, from a short "
   "natural-language request. It is computed per row, so it must not use aggregation functions.\n\n"
   shared-rules
   "Examples:\n"
   "\"order size\" -> {\"expression\": \"case([Total] > 100, \\\"Large\\\", [Total] > 50, \\\"Medium\\\", \\\"Small\\\")\", \"name\": \"Order size\"}\n"
   "\"year created\" -> {\"expression\": \"year([Created At])\", \"name\": \"Year created\"}\n"
   "\"has discount\" -> {\"expression\": \"notNull([Discount])\", \"name\": \"Has discount\"}\n"
   "\"search vs other traffic\" -> {\"expression\": \"case([Source] = \\\"Google\\\" or [Source] = \\\"Bing\\\", \\\"Search\\\", \\\"Other\\\")\", \"name\": \"Traffic type\"}"))

(def ^:private filter-system-prompt
  (str
   "You write one Metabase custom filter expression from a short natural-language request. It is a condition "
   "checked per row that must be true or false, and it keeps the rows where it is true. It must not use aggregation "
   "functions.\n\n"
   shared-rules
   "Combine comparisons and true/false functions with and, or and not. A column or value on its own is a filter only "
   "when it is true/false. The name describes the rows the filter keeps.\n\n"
   "Examples:\n"
   "\"big orders\" -> {\"expression\": \"[Total] > 100\", \"name\": \"Orders over 100\"}\n"
   "\"discounted\" -> {\"expression\": \"[Discount] > 0\", \"name\": \"Discounted orders\"}\n"
   "\"created this year\" -> {\"expression\": \"year([Created At]) = year(now())\", \"name\": \"Created this year\"}\n"
   "\"gmail users\" -> {\"expression\": \"endsWith([User → Email], \\\"@gmail.com\\\")\", \"name\": \"Gmail users\"}"))

(def ^:private edit-rules
  (str
   "\n\nRevising a formula:\n"
   "- The current formula is in the <current-formula> block.\n"
   "- Apply the request to the current formula and return the complete revised formula. Keep the parts that the "
   "request doesn't change.\n"
   "- The name describes the revised formula."))

(defn- format-reference
  [{reference-name :name reference-type :type}]
  (str reference-name
       (when reference-type
         (str " (" reference-type ")"))))

(defn- untrusted-blocks
  "Return the `:untrusted` blocks of the LLM prompt for `request`, in the order the system prompts list them."
  [{:keys [prompt columns metrics measures table_name source]}]
  ;; An array map keeps this order. Metrics and measures are both just named aggregations to the LLM, so they're
  ;; listed together under "metrics".
  (let [references (fn [items] (str/join "\n" (map format-reference items)))
        aggregates (concat metrics measures)]
    (cond-> (array-map)
      (not (str/blank? table_name)) (assoc :table-name table_name)
      (seq columns)                 (assoc :columns (references columns))
      (seq aggregates)              (assoc :metrics (references aggregates))
      source                        (assoc :current-formula source)
      true                          (assoc :user-request prompt))))

(defn- clean-expression
  [expression]
  (when (string? expression)
    (some-> expression
            str/trim
            (str/replace #"^`+|`+$" "")
            str/trim
            (str/replace #"^=\s*" "")
            (str/replace #"^`+|`+$" "")
            str/trim
            u/not-blank)))

(defn- clean-name
  [suggested-name]
  (when (string? suggested-name)
    (some-> suggested-name
            str/trim
            (str/replace #"\s+" " ")
            (str/replace #"^[\"'`]+|[\"'`]+$" "")
            (u/truncate max-name-chars)
            (str/replace #"[.!?:]+$" "")
            str/trim
            u/not-blank)))

(defn- check-inputs!
  "Throw a 400 unless `request` has the columns, metrics and measures its mode needs."
  [{:keys [mode columns metrics measures]}]
  (let [invalid! (fn [field message]
                   (throw (ex-info message {:status-code   400
                                            :errors        {field message}
                                            ::error-reason "invalid-input"})))]
    (case mode
      ("expression"
       "filter")    (cond
                      (seq metrics)
                      (invalid! :metrics (tru "Metrics can only be used in aggregation mode."))

                      (seq measures)
                      (invalid! :measures (tru "Measures can only be used in aggregation mode."))

                      (empty? columns)
                      (invalid! :columns (tru "Provide at least one column.")))
      "aggregation" (when-not (or (seq columns) (seq metrics) (seq measures))
                      (invalid! :columns (tru "Provide at least one column, metric or measure."))))))

(def ^:private error-type->reason
  "The errors metric `:reason` for each `:type` of error the LLM call throws."
  {:metabot/ai-disabled                  "metabot-disabled"
   :metabot/metabot-disabled             "metabot-disabled"
   :metabot/permission-denied            "permission-denied"
   :metabot/llm-not-configured           "no-llm"
   :metabot/managed-limit-reached        "managed-limit"
   :metabot/usage-limit-reached          "usage-limit"
   :metabot/prompt-too-large             "llm-error"
   :metabot/provider-failure             "llm-error"
   :metabot/timeout                      "llm-error"
   :metabot/structured-output-incomplete "llm-error"
   :metabot/structured-output-invalid    "llm-error"
   :metabot/unexpected                   "unexpected"})

(def ^:private error-reason-labels
  "The `:reason` labels for the custom expression generation errors metric."
  (into #{"database-access" "invalid-input" "no-match" "unexpected"} (vals error-type->reason)))

(defn- error-reason
  "Return the errors metric `:reason` for the exception `e`."
  [e]
  (let [{reason ::error-reason error-type :type} (ex-data e)]
    (or reason (error-type->reason error-type) "unexpected")))

(defn- check-database-access!
  "Throw an HTTP exception unless the current user can query the database with `database-id`."
  [database-id]
  (try
    (api/query-check :model/Database database-id)
    (catch clojure.lang.ExceptionInfo e
      (throw (ex-info (ex-message e) (assoc (ex-data e) ::error-reason "database-access") e)))))

(defn- llm-prompt
  [{:keys [mode source] :as request}]
  {:system    (str (case mode
                     "aggregation" aggregation-system-prompt
                     "expression"  expression-system-prompt
                     "filter"      filter-system-prompt)
                   (when source
                     edit-rules))
   :user      (if source
                "Revise the formula in the <current-formula> block as the <user-request> block asks."
                "Write the formula for the request in the <user-request> block.")
   :untrusted (untrusted-blocks request)})

(mu/defn- generate :- ::response-schema
  "Draft a custom expression and a name for it from `request`, for `audience`.

  The request map follows `::request-schema`:

  - `:prompt` is the natural-language request.
  - `:mode` is `\"aggregation\"` for an aggregation, `\"expression\"` for a custom column or `\"filter\"` for a
    condition that is true or false for each row.
  - `:columns` contains maps with `:name` and an optional `:type` hint, such as `number` or `type/Integer`.
  - `:metrics` and `:measures` are optional lists of named aggregation references, allowed only in aggregation mode.
  - `:table_name` is an optional table name for context.
  - `:source` is the optional current formula that the request revises.
  - `:database_id` identifies the query's database, which the current user must be allowed to query.

  Column, metric and measure references must use escaped expression syntax, such as `[User → Name]` or `[Foo\\]]`.
  Expression and filter modes require at least one column, and aggregation mode at least one column, metric or
  measure.

  The `audience` is who the request serves, which picks the Metabot setting that must be on.

  Returns `{:expression <formula> :name <name>}`, with both strings nonblank.

  Throws an HTTP exception when params are invalid, AI is unavailable, access is denied, or the LLM call fails."
  [{:keys [database_id prompt] :as request} :- ::request-schema
   audience                                  :- :keyword]
  (check-inputs! request)
  ;; A fresh id makes the usage-limit check skip its cache, and the LLM call reuses the pre-check's answer.
  (let [request-id (str (random-uuid))]
    (metabot/check-ai-feature! feature-id audience request-id)
    (check-database-access! database_id)
    (let [{:keys [expression name]} (metabot/call-llm! feature-id
                                                       {:audience   audience
                                                        :request-id request-id
                                                        :prompt     (llm-prompt request)
                                                        :response   {:schema     answer-schema
                                                                     :max-tokens max-formula-tokens}
                                                        :timeout-ms llm-timeout-ms})
          expression (clean-expression expression)
          ;; a usable expression is still worth returning when its name cleans to blank
          name       (or (clean-name name) (clean-name prompt))]
      (when-not (and expression name)
        (throw (ex-info (tru "Nothing in this data matches that.") {:status-code 422 ::error-reason "no-match"})))
      {:expression expression :name name})))

(api.macros/defendpoint :post "/generate" :- ::response-schema
  "Draft a custom expression from the natural-language request in `body`, or revise the formula in its `source`."
  [_route-params
   _query-params
   body :- ::request-schema
   request]
  (let [labels {:mode (:mode body)}]
    (analytics/inc! :metabase-metabot/custom-expression-generate-requests labels)
    (try
      (generate body (metabot/ai-feature-request-audience request))
      (catch Exception e
        (analytics/inc! :metabase-metabot/custom-expression-generate-errors (assoc labels :reason (error-reason e)))
        (throw e)))))

(defmethod analytics.core/known-labels :metabase-metabot/custom-expression-generate-requests [_]
  (for [mode expression-modes]
    {:mode mode}))

(defmethod analytics.core/known-labels :metabase-metabot/custom-expression-generate-errors [_]
  (for [mode   expression-modes
        reason error-reason-labels]
    {:mode mode :reason reason}))
