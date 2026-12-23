(ns metabase.mcp.v2.recovery-hints
  "The v2 surface's recovery sentences for the shared representations pipeline's agent errors.

   The pipeline throws a bare statement of what went wrong plus structured `ex-data`; it does
   not know which tools the caller has. This namespace turns that `ex-data` into the message
   telling *this* surface's agent how to recover.

   Keep every sentence inside v2's own vocabulary — `browse_data`, `search`, numeric ids. An
   error key with no entry here yields no sentence, which is the intended failure mode: a
   missing hint reads as terse, a wrong one sends the agent at a tool it does not have."
  (:require
   [clojure.string :as str]
   [metabase.mcp.v2.message :as message]))

(set! *warn-on-reflection* true)

(defn- uri-hint
  "The `source-table:`-took-a-URI sentence, which varies by what the URI pointed at."
  [entity-type entity-id]
  ;; The pipeline matched the id as digits, so it parses and interpolates bare; anything else stays quoted.
  (let [id (or (parse-long (str entity-id)) entity-id)]
    (case entity-type
      "metric"
      (message/msg [(str "Metrics are aggregations, not sources. To use metric %s, build the stage on its required "
                         "source: its base table's numeric ID in `source-table:`, or its saved question or model's "
                         "numeric ID in `source-card:` (find it via \"search\" or \"browse_data\"). "
                         "Then reference the metric by its numeric ID: `aggregation: [[metric, {}, %s]]`.")]
                   id id)

      ("question" "model" "card")
      (message/msg [(str "To reference a saved question or model as a query source, put its bare "
                         "numeric id into `source-card:` — not a URI: `\"source-card\": %s`.")]
                   id)

      "table"
      (message/msg ["Use the bare numeric table id in `source-table:` — not a URI: `\"source-table\": %s`."]
                   id)

      (message/msg ["`source-table:` accepts a numeric table id; `source-card:` accepts a saved-card numeric id."]))))

(defn- usable-sources-hint
  "Return the usable source IDs from an `:incompatible-metric` or `:metric-as-source-card` error as MCP guidance."
  [usable-sources]
  (when (seq usable-sources)
    (apply message/msg
           [(str "Use numeric IDs here: " (str/join "; " (repeat (count usable-sources) "%s")) ".")]
           (for [[metric-id {:keys [source-table source-card]}] (sort-by key usable-sources)]
             (if source-table
               (message/msg ["metric %s needs `\"source-table\": %s`"] metric-id source-table)
               (message/msg ["metric %s needs `\"source-card\": %s`"] metric-id source-card))))))

(defn- card-fields-hint
  "Return MCP guidance for listing the source card's columns, or nil when the error names no card."
  [source-card source-card-type]
  (when (and source-card source-card-type)
    (message/msg [(str "Call \"get_content\" with items [{\"type\": %s, \"id\": %s}] and include [\"fields\"] to "
                       "list the columns it returns.")]
                 source-card-type source-card)))

(defn recovery-hint
  "The v2 recovery message for an agent error's `ex-data`, or nil when it has none."
  [{:keys [error entity-type entity-id field-id metric-ids usable-sources source-card source-card-type]}]
  (case error
    :incompatible-metric
    (usable-sources-hint usable-sources)

    :metric-as-source-card
    (when-let [sources-hint (usable-sources-hint usable-sources)]
      (message/msg ["%s Then reference the metric by its numeric ID: `aggregation: [[\"metric\", {}, %s]]`."]
                   sources-hint (first metric-ids)))

    :uri-in-source-table
    (uri-hint entity-type entity-id)

    (:unknown-table :unknown-table-id)
    ;; On the numeric-id surface both keys resolve the same way: list the tables and pick a
    ;; numeric id. (v1 keeps them separate because a portable-FK miss and a numeric-id miss want
    ;; different vocabulary; here both want the numeric id.)
    (message/msg [(str "Call \"browse_data\" with action \"list_tables\" to list available "
                       "tables with their numeric ids, then use one as \"source-table\".")])

    :ambiguous-table
    (message/msg [(str "Call \"browse_data\" with action \"list_tables\" for the database, "
                       "then retry with the numeric table id — it is never ambiguous.")])

    (:unknown-field :unknown-field-id :ambiguous-field)
    (message/msg [(str "Call \"browse_data\" with action \"get_fields\" for "
                       "the table to list its columns with their numeric ids.")])

    :ambiguous-fk
    (if-let [card-fields (card-fields-hint source-card source-card-type)]
      ;; A card returns a joined foreign key under its join alias (`O2__USER_ID`), which the table's fields don't show.
      (message/msg [(str "%s Put the foreign-key column's `id` in `source-field` and its `lib/desired-column-alias` "
                         "(its `name` when it has none) in `source-field-name`.")]
                   card-fields)
      (message/msg [(str "Call \"browse_data\" with action \"get_fields\" for the "
                         "source table to list the available foreign-key columns.")]))

    ;; Raised only on a `source-card:` stage, where the way out is a column the card returns.
    (:column-not-returned :unexportable-fk)
    (card-fields-hint source-card source-card-type)

    :no-fk-path
    (message/msg [(str "If a metric relates to that table, call \"browse_data\" with action \"get_fields\" for the "
                       "table that owns the metric to read its dimensions, which give the exact `joins:` clause.")])

    (:unknown-card :unknown-card-id)
    (message/msg ["Find the question or model with \"search\" and put its bare numeric id into `source-card:`."])

    (:unknown-measure :unknown-measure-id)
    (message/msg [(str "Call \"browse_data\" with action \"get_fields\" for the table that "
                       "owns the measure and use the numeric id from its measures list.")])

    (:unknown-segment :unknown-segment-id)
    (message/msg [(str "Call \"browse_data\" with action \"get_fields\" for the table that "
                       "owns the segment and use the numeric id from its segments list.")])

    (:cross-database-card :cross-database-measure :cross-database-segment :cross-database-table)
    (message/msg [(str "Don't combine data from two databases in Metabase (two different `database_id`s) in one "
                       "query, in a structured query or in SQL. Tell the user that you can't combine data from these "
                       "two databases in one query, and say what you can do instead.")])

    (:unknown-database :ambiguous-database-name)
    (message/msg [(str "Use a numeric table id in `source-table:` (from \"browse_data\" "
                       "action \"list_tables\"), which needs no database name at all.")])

    :missing-source-in-first-stage
    (message/msg ["`source-table:` takes a numeric table id; `source-card:` takes a saved-card numeric id."])

    :query-preprocessing-failed
    (message/msg ["Fix that part of the query and retry."])

    :query-not-permitted
    (message/msg [(str "Tell the user that they need access to that data. "
                       "Do not retry with another query on the same data. "
                       "If the query joins other data, a query without it may still run.")])

    :query-access-rules-failed
    (message/msg [(str "Tell the user to ask an admin to check the access rules for this data: "
                       "the user's groups and attributes, the setup of the rule, and the paid plan. "
                       "Do not retry with another query on the same data. "
                       "If the query joins other data, a query without it may still run.")])

    :query-source-unavailable
    (message/msg [(str "Tell the user why the query cannot run. "
                       "Do not retry with another query on the same data. "
                       "If the query joins other data, a query without it may still run.")])

    :missing-required-filter
    (if field-id
      (message/msg ["Add a filter on the required column in the first stage of the query and retry."])
      (message/msg [(str "The user cannot start a new query from this table because they cannot access "
                         "the required filter column. Use saved questions or models built on this table instead.")]))

    nil))
