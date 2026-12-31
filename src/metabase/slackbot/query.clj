(ns metabase.slackbot.query
  "Ad-hoc query execution and visualization for slackbot."
  (:require
   [metabase.api.common :as api]
   [metabase.channel.render.core :as channel.render]
   [metabase.dynamic-goals.core :as dynamic-goals]
   [metabase.formatter.core :as formatter]
   [metabase.lib.core :as lib]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.schema :as qp.schema]
   [metabase.slackbot.db :as slackbot.db]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(def ^:private render-base-height-px
  "Base height in pixels for rendered PNGs. Width is calculated from aspect ratio."
  640)

(def ^:private render-padding-x-px
  "Horizontal padding in pixels applied to rendered PNGs."
  32)

(def ^:private display-aspect-ratios
  "Non-default aspect ratios (width:height) for display types, derived from dashboard card size defaults.
   Most display types use the default 2:1 ratio."
  {:pie       3/2  ; 12:8
   :waterfall 7/3  ; 14:6
   :sankey    8/5}) ; 16:10

(def ^:private default-aspect-ratio
  "Default aspect ratio when display type not found."
  2/1)

(defn- render-dimensions
  "Calculate render dimensions for a display type based on aspect ratios.
   Keeps height consistent at render-base-height-px and scales width by aspect ratio."
  [display]
  (let [aspect-ratio (get display-aspect-ratios (keyword display) default-aspect-ratio)
        render-width (long (* render-base-height-px aspect-ratio))]
    {:width  render-width
     :height render-base-height-px}))

(defn- throw-on-failed-query!
  [results]
  (when (= :failed (:status results))
    (throw (ex-info (or (:error results) "Query execution failed")
                    (select-keys results [:error :status])))))

(def ^:private link-keys
  "The `:info` keys that name the Metabot reply a chart's query run belongs to."
  [:metabot-conversation-id :metabot-message-id :metabot-rerun?])

(defn execute-adhoc-query
  "Execute an ad-hoc MBQL query in the context of Slackbot and return results. `link` names the Metabot reply that
  the run belongs to, as `:info` keys."
  ([query]
   (execute-adhoc-query query nil))
  ([query link]
   (binding [qp.i/*check-required-filter* true]
     (qp/process-query
      (-> query
          qp/userland-query-with-default-constraints
          (update :info merge
                  (select-keys link link-keys)
                  {:executed-by api/*current-user-id*
                   :context     :slackbot}))))))

(defn- generate-adhoc-png
  "Render query results to PNG."
  [results display]
  (let [adhoc-card {:display                display
                    :visualization_settings {}}
        {:keys [width]} (render-dimensions display)]
    (channel.render/render-adhoc-card-to-png
     adhoc-card
     results
     width
     {:channel.render/padding-x render-padding-x-px})))

;;; ------------------------------------------ Slack Table Blocks ----------------------------------------------------
;;; See https://docs.slack.dev/reference/block-kit/blocks/table-block/

(def slack-table-row-limit
  "Maximum data rows for Slack table blocks.
   Slack allows 100 total rows including header, so we use 99 for data."
  99)

(def ^:private slack-table-max-cols
  "Maximum number of columns Slack table blocks support."
  20)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *slack-table-max-cell-length*
  "Maximum text length per cell. Longer values are truncated with ellipsis."
  128)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *slack-table-max-chars*
  "Undocumented Slack limit: table blocks exceeding 10,000 characters are rejected with
   `table_character_count_must_not_exceed_10000`. We use 9,500 as a budget for cell text content
   to leave headroom for any structural overhead Slack may count."
  9500)

(def ^:private no-data-table-blocks
  [{:type            "table"
    :rows            [[{:type "raw_text"
                        :text "No data"}]]
    :column_settings [{:align "left"}]}])

(defn- normalize-column
  "Normalize column metadata from the wire format for use with formatters and type checks."
  [col]
  (lib/normalize ::qp.schema/result-metadata.column col))

(defn- numeric-column?
  [col]
  (let [{:keys [base_type effective_type]} (normalize-column col)]
    (isa? (or effective_type base_type) :type/Number)))

(defn- create-cell-formatters
  "Create formatter functions for each column using the standard formatter utility."
  [cols timezone-id viz-settings]
  (mapv #(formatter/create-formatter timezone-id (normalize-column %) viz-settings) cols))

(defn- format-cell
  "Format a cell value for Slack table display.
   Empty values are replaced with \"-\" since Slack requires non-empty text.
   Long values are truncated with ellipsis."
  [value formatter]
  (let [formatted (if (nil? value)
                    ""
                    (str (formatter value)))]
    (cond
      (= formatted "") "-"
      (> (count formatted) *slack-table-max-cell-length*)
      (str (u/truncate formatted (dec *slack-table-max-cell-length*)) "\u2026")
      :else formatted)))

(defn- make-column-settings
  "Generate column settings for Slack table. Numbers are right-aligned."
  [cols]
  (mapv (fn [col]
          (if (numeric-column? col)
            {:align "right"}
            {:align "left"}))
        cols))

(defn- make-table-row
  "Create a Slack table row from values and formatters."
  [row formatters]
  (mapv (fn [value fmt]
          {:type "raw_text"
           :text (format-cell value fmt)})
        row
        formatters))

(defn- row-char-count
  "Total character count of all cell text values in a formatted row."
  [row]
  (transduce (map (comp count :text)) + row))

(defn- take-rows-within-char-budget
  "Take as many rows as fit within the character budget."
  [rows budget]
  (let [n (->> (map row-char-count rows)
               (reductions +)
               (take-while #(<= % budget))
               count)]
    (vec (take (max 1 n) rows))))

(defn format-results-as-table-blocks
  "Format query results as Slack table blocks.
   Truncates results if they exceed Slack's limits (100 rows, 20 columns, ~10k chars).
   Cell text is truncated to [[*slack-table-max-cell-length*]] characters.
   Works for any result shape including single-cell scalars.
   Filters hidden columns and handles FK remapping.
   Adds a context block with truncation message if results were truncated."
  [results]
  (let [{:keys [cols rows]} (:data results)
        timezone-id         (get results :results_timezone)
        viz-settings        {}
        {:keys [cols rows]} (channel.render/prepare-table-data cols rows)
        total-rows          (count rows)
        display-cols        (vec (take slack-table-max-cols cols))
        display-rows        (take slack-table-row-limit rows)
        truncated-rows      (mapv #(vec (take slack-table-max-cols %)) display-rows)
        formatters          (create-cell-formatters display-cols timezone-id viz-settings)
        headers             (mapv #(str (or (:display_name %) (:name %) "")) display-cols)
        header-row          (mapv (fn [h] {:type "raw_text" :text (str h)}) headers)
        data-rows           (mapv #(make-table-row % formatters) truncated-rows)
        data-rows           (take-rows-within-char-budget
                             data-rows
                             (- *slack-table-max-chars* (row-char-count header-row)))
        displayed-rows      (count data-rows)
        all-rows            (into [header-row] data-rows)
        column-settings     (make-column-settings display-cols)
        table-block         {:type            "table"
                             :rows            all-rows
                             :column_settings column-settings}
        rows-truncated?     (> total-rows displayed-rows)]
    (cond
      (zero? total-rows)
      no-data-table-blocks

      rows-truncated?
      [table-block
       {:type     "context"
        :elements [{:type "mrkdwn"
                    :text (format "Showing %d of %d rows" displayed-rows total-rows)}]}]

      :else
      [table-block])))

(def ^:private supported-png-display-types
  "Display types that should render as PNG images rather than Slack tables."
  #{:smartscalar :gauge :progress
    :bar :line :area :combo :row :pie
    :scatter :boxplot :waterfall :funnel :sankey})

(defn generate-adhoc-output
  "Generate output for an ad-hoc query based on display type.
   Returns a map with :type (:table or :image) and :content.
   Always executes the query directly.

   - Chart display types (bar, line, pie, etc.) render as PNG
   - Table display (or nil) renders as native Slack table blocks"
  [query & {:keys [display link]
            :or   {display :table}}]
  (let [display (keyword display)
        results (execute-adhoc-query query link)]
    (throw-on-failed-query! results)
    (if (and (contains? supported-png-display-types display)
             (seq (get-in results [:data :rows])))
      {:type    :image
       :content (generate-adhoc-png results display)}
      {:type    :table
       :content (format-results-as-table-blocks results)})))

;;; ------------------------------------------ Saved Card Visualization ----------------------------------------------------

(defn pulse-card-query-results
  "Execute a query for a saved card, returning results suitable for rendering. `link` names the Metabot reply that
  the run belongs to, as `:info` keys."
  {:arglists '([card] [card link])}
  ([card]
   (pulse-card-query-results card nil))
  ([{query :dataset_query, card-id :id} link]
   ;; Use the same approach as pulse API - this works for accessible cards
   (binding [qp.perms/*card-id* card-id]
     (qp/process-query
      (qp/userland-query
       (assoc query
              :middleware {:process-viz-settings? true
                           :js-int-to-string?     false})
       (merge (select-keys link link-keys)
              {:executed-by api/*current-user-id*
               :context     :pulse
               :card-id     card-id}))))))

(defn- render-saved-card-png
  "Render a saved card (already fetched from DB) and pre-fetched results to PNG bytes. `goal-values` resolve the card's
  dynamic goals."
  [card results goal-values]
  (let [{:keys [width]} (render-dimensions (:display card))
        options          {:channel.render/include-title? false
                          :channel.render/padding-x      render-padding-x-px
                          :channel.render/padding-y      0
                          :channel.render/goal-values    goal-values}]
    ;; TODO: should we use the user's timezone for this?
    (channel.render/render-pulse-card-to-png (channel.render/defaulted-timezone card)
                                             card
                                             results
                                             width
                                             options)))

(defn generate-card-output
  "Generate output for a saved card based on its display type.
   Returns a map with :type (:table or :image), :content, and :card-name.

   - `table` and display types not supported by static viz render as native Slack table blocks
   - static viz chart types render as PNG

   `link` names the Metabot reply that the run belongs to, as `:info` keys."
  [card-id & [link]]
  (let [card      (slackbot.db/card card-id)
        _         (when-not card
                    (throw (ex-info "Card not found" {:card-id card-id :type :card-not-found})))
        card-name (:name card)
        results   (pulse-card-query-results card link)]
    (throw-on-failed-query! results)
    (if (and (-> card :display keyword supported-png-display-types)
             (seq (get-in results [:data :rows])))
      {:type      :image
       :content   (render-saved-card-png card results (dynamic-goals/chart-goal-values-or-nil card nil))
       :card-name card-name}
      {:type      :table
       :content   (format-results-as-table-blocks results)
       :card-name card-name})))
