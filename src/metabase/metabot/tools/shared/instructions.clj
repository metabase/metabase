(ns metabase.metabot.tools.shared.instructions
  "Instruction texts for LLM tool results, and the rules that more than one tool description states."
  (:require
   [clojure.string :as str]))

(def field-values-sample-rule
  "The rule on how to use field values and statistics."
  (str "Field values and statistics come from a sample. Use them to plan a query (value format, empty values), "
       "never to answer the question. Use the user's value even when the sample does not have it, in the format "
       "that the sample shows, and say so in your answer."))

(def not-saved-instruction
  "Tells the model that what it just built has no card, so that it does not claim a save."
  (str "- It is not saved. Do not bring this up unless the user asks about saving, "
       "or what they asked for needs it saved. "
       "Say that it is saved only after a tool result says so."))

(def answer-sources-instructions
  "Instructions for LLM when processing available answer sources (metrics and models)."
  "These are the available metrics and models for answering questions.
Use this information to understand what data sources are available.
Reference items using: [name](metabase://type/id)")

(defn query-created-instructions-for
  "Generate instructions for a newly created SQL query, embedding the query ID
   in the link template.
   With `results-readable?`, the model is told it can read the results with `run_query`.
   With `chart-id`, the query already has that chart, so the model is told not to make another, and with
   `edit-chart?` how to change its chart type. With `formatted-chart?` the chart has column formats, which only a link
   to the chart keeps, so the model is told to link the chart instead of the query."
  [query-id results-readable? & [chart-id edit-chart? formatted-chart?]]
  (str "The assistant needs to:\n"
       (if results-readable?
         "- Run the query with `run_query` when the answer needs a value from its results\n"
         "- Remember you cannot view the results directly yourself\n")
       "- Always provide a direct link using `[Link text]("
       (if (and chart-id formatted-chart?)
         (str "metabase://chart/" chart-id)
         (str "metabase://query/" query-id))
       ")` so the user can open it themselves\n"
       not-saved-instruction "\n"
       (if chart-id
         (str "- It is already drawn as a chart with `chart_id` `" chart-id "`, so don't call `create_chart` for it"
              (when edit-chart? ". To show another chart type, call `edit_chart` with that `chart_id`"))
         "- Consider whether to create a chart or graph when that better matches the user's intent")))

(def query-loaded-in-editor-instructions
  "Instructions for a SQL query proposed in the user's open SQL editor buffer. The editor shows it as
   a suggested change the user accepts or rejects — it is not applied to the buffer until they accept."
  (str "The assistant needs to:\n"
       "- Remember you cannot view the results directly yourself\n"
       "- Tell the user the query is waiting in their SQL editor as a proposed change to accept or "
       "reject — do not offer a link, the query is already in front of them\n"
       "- Present what the query does in a way that matches the user's intent and follow up if they need clarification"))

(def client-query-shown-instruction
  "Added to the instructions for an edit of the user's own query that the model asked to hide, which is shown anyway."
  "This is the user's own query, so the change was shown to them although you passed `show_chart: false`.")

(def client-query-variant-instruction
  "Follows [[client-query-shown-instruction]] when run_query can read SQL results, to say how to read a variant."
  (str "To read a variant of their query without showing it, write the SQL with `create_sql_query` (pass "
       "`show_chart: false`) and run that query with `run_query`."))

(defn query-hidden-instructions-for
  "Instructions for a query, SQL or notebook, that the model asked not to show the user. When `create-chart?`, the
   create_chart tool is offered, and the model is told it can show the query with it rather than build it again.
   With `formatted-chart-id`, the query has that chart with column formats, which only a link to the chart keeps."
  [query-id create-chart? & [formatted-chart-id]]
  (str "The user has not been shown this query.\n"
       "- To read its values, call `run_query` with `query_id` `" query-id "`, then give the user the values in "
       "your answer.\n"
       (when create-chart?
         (str "- If the user asked to see this data or a chart, show it to them: call `create_chart` with `query_id` `"
              query-id "` in `data_source`. Don't build the query again.\n"))
       "- If the user wants to open the query, link it using `[Link text]("
       (if formatted-chart-id
         (str "metabase://chart/" formatted-chart-id)
         (str "metabase://query/" query-id))
       ")`.\n"
       not-saved-instruction))

(defn add-to-dashboard-instruction
  "The line telling the model how to put the chart `chart-id` on a dashboard with `write_dashboard`."
  [chart-id]
  (str "- To add it to a dashboard, pass `chart_id` `" chart-id "` to `write_dashboard`, with no `create_chart` call."))

(defn- delivery-instruction
  "The delivery line for an updated query, by how it reached the user.
   That is `:editor` when it is proposed in their open editor buffer for them to accept or reject.
   It is `:link` when it is handed back as a query they open themselves, and `:hidden` when it is not shown at all.
   When `create-chart?`, the create_chart tool is offered: an editor proposal points at it for a chart the user asked
   for, since the proposal sets only the SQL, and a hidden query points at it to be shown without being built again."
  [query-id delivery create-chart?]
  (case delivery
    :editor (str "- The updated query is proposed in the user's SQL editor for them to accept or reject — "
                 "tell them it's waiting there, do not offer a link"
                 (when create-chart?
                   (str "\n- The proposal changes only the SQL, not how the results are displayed. If the user asked "
                        "for a chart or a chart type, also call `create_chart` with `query_id` `" query-id "` in "
                        "`data_source` and that `chart_type` in `viz_settings`.")))
    :link   (str "- Always provide a direct link using: "
                 "`[Updated Query](metabase://query/" query-id ")` "
                 "where Updated Query is a meaningful link text\n"
                 not-saved-instruction)
    :hidden (query-hidden-instructions-for query-id create-chart?)))

(defn column-formats-cleared-instruction
  "Added to the instructions for a SQL edit that took the column formats from the charts `chart-ids`, whose query it
  changed. With `edit-chart?` the model is told how to format the columns again."
  [chart-ids edit-chart?]
  (str "The edit changed the query of the chart" (when (next chart-ids) "s") " "
       (str/join ", " (map #(str "`" % "`") chart-ids))
       ", so " (if (next chart-ids) "their" "its") " column formats were removed."
       (when edit-chart?
         (str " If a column should still be shown in a number format, such as a percent, call `edit_chart` to "
              "format it again."))))

(defn edit-sql-query-instructions-for
  "Generate instructions for an edited SQL query.
   The `delivery` argument is how the result reached the user, and `create-chart?` whether create_chart is offered, as
   [[delivery-instruction]] takes them."
  [query-id delivery create-chart?]
  (str "The updated query is shown in the result data above.\n\n"
       "**If the returned SQL query is NOT correct:**\n\n"
       "- Make further refinements using this tool again\n\n"
       "**If the returned SQL query is correct:**\n\n"
       (delivery-instruction query-id delivery create-chart?)))

(defn replace-sql-query-instructions-for
  "Generate instructions for a replaced SQL query.
   The `delivery` argument is how the result reached the user, and `create-chart?` whether create_chart is offered, as
   [[delivery-instruction]] takes them."
  [query-id delivery create-chart?]
  (str "The updated query is shown in the result data above.\n\n"
       "**If the returned SQL query is NOT correct:**\n\n"
       "- Make further refinements using this tool or edit_sql_query again\n\n"
       "**If the returned SQL query is correct:**\n\n"
       (delivery-instruction query-id delivery create-chart?)))

(def sql-dialect-checklist
  "Dialect differences to check after SQL syntax validation fails."
  (str
   "Common issues to check:\n"
   "- Dialect-specific function names (e.g., DATE_TRUNC vs TRUNC, ILIKE vs LIKE)\n"
   "- Quote style for identifiers (double quotes vs backticks vs square brackets)\n"
   "- String concatenation operators (|| vs + vs CONCAT)\n"
   "- Date/time literal syntax and formatting functions\n"
   "- NULL handling differences between dialects\n"
   "- Case sensitivity of identifiers\n"))

(defn sql-reference-warnings-instructions
  "Instructions that list possible bad table references in a constructed SQL query, or nil when there are none.

  When `repeated?`, this turn has already shown each of the warnings and the query is accepted, so the text asks the
  model to do nothing about them."
  [warnings repeated?]
  (when (seq warnings)
    (let [warning-list (apply str (map #(str "- " % "\n") warnings))]
      (if repeated?
        (str "The query was created and accepted, although checking its table references against the "
             "database metadata found possible problems that this turn has already reported:\n"
             warning-list)
        (str "The query was created, but checking its table references against the database metadata "
             "found possible problems:\n"
             warning-list
             "\n"
             "This check can report false positives. Verify each reference against the table metadata you "
             "have gathered, and fix any that are wrong. If the references are correct, keep the query: when you can "
             "only respond with tool calls, send the same complete SQL again to accept it (after an edit, as a full "
             "replacement of the query). If you are unsure, "
             "ask the user (with `ask_for_sql_clarification` when that tool is available).")))))

(defn with-sql-reference-warnings
  "`text` followed by [[sql-reference-warnings-instructions]] for the `:warnings` of `validation-result`, or `text`
  when there are none."
  [text {:keys [warnings repeated-warnings?] :as _validation-result}]
  (if-let [warnings-text (sql-reference-warnings-instructions warnings repeated-warnings?)]
    (str text "\n\n" warnings-text)
    text))
