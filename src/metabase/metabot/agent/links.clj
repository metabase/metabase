(ns metabase.metabot.agent.links
  "Link resolution for metabase:// URIs in streaming text.
  Converts internal metabase:// links to proper Metabase URLs using agent memory state."
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.string :as str]
   [metabase.lib.core :as lib]
   [metabase.lib.schema]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.query-repair :as query-repair]
   [metabase.system.core :as system]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;;; Link Types

(def ^:private link-type-paths
  "Map of metabase:// link types to their URL paths."
  {"model"     "/model"
   "metric"    "/metric"
   "dashboard" "/dashboard"
   "document"  "/document"
   "question"  "/question"
   "table"     "/table"
   "transform" "/data-studio/transforms"})

;;; Query/Chart URL Generation

(defn ->frontend-query
  "Prepare a query for frontend links and chart data.

  An MBQL 5 query, structured or native, is normalized and keeps its `:parameters`.

  A query with `:stages` but no `:lib/type` is still MBQL 5, and goes out with its `:lib/type` if it normalizes to a
  valid query; see [[query-repair/normalize-query]] for the refs it repairs on the way. Conversation state repairs
  such a query as it is read, so this is the last guard, for a query that reaches a link by another way.

  Any other value is returned unchanged: a legacy query from a conversation older than Metabot's MBQL 5 queries, a
  value that is not a query, a query without `:lib/type` that does not normalize into a valid one, and a query whose
  normalization throws.
  The last two are logged at warn.
  A query that has its `:lib/type` is not validated."
  [query]
  (or (when (and (map? query) (or (:lib/type query) (:stages query)))
        (try
          (let [normalized (query-repair/normalize-query query)]
            ;; Normalizing a query that lost its `:lib/*` keys gives every clause a new `:lib/uuid`, which can leave
            ;; a ref dangling. Such a query goes out as it came in, and the warning shows how often that happens.
            (if (or (:lib/type query) (mr/validate :metabase.lib.schema/query normalized))
              (cond-> (lib/prepare-for-serialization normalized)
                (:parameters normalized) (assoc :parameters (:parameters normalized)))
              (log/warn "Normalized MBQL 5 query for the frontend is not valid, so it goes out as it came in"
                        {:stages (count (:stages query))})))
          (catch Exception e
            ;; A link to a query the frontend cannot open costs less than a failed agent turn.
            (log/warn e "Failed to normalize MBQL 5 query for the frontend")
            nil)))
      query))

(defn- query->url-hash
  "Convert an MBQL query to a base64-encoded URL hash for /question# URLs."
  [query]
  (-> {:dataset_query          (->frontend-query query)
       :type                   "question"
       :visualization_settings {}}
      json/encode
      (.getBytes "UTF-8")
      codecs/bytes->b64-str))

(defn pseudo-card->link
  "Convert a map of card properties into a link.

  Relevant keys include `dataset_query`, `display` and `displayIsLocked`.
  `:visualization_settings` defaults to `{}` so the frontend always gets a populated map to read chart settings from.
  `:dataset_query` goes through [[->frontend-query]]."
  [pc]
  (let [pc (cond-> (merge {:visualization_settings {}} pc)
             (:dataset_query pc) (update :dataset_query ->frontend-query))]
    (str "/question#"
         (-> pc
             json/encode
             (.getBytes "UTF-8")
             codecs/bytes->b64-str))))

(defn query-and-viz-link
  "Generate a question link for query and chart type, with the `column-settings` of the chart's columns when it has
  any."
  ([query chart-type]
   (query-and-viz-link query chart-type nil))
  ([query chart-type column-settings]
   ;; Without a chart type the frontend picks the display from the results, as it did in the conversation.
   (pseudo-card->link
    (cond-> {:dataset_query query}
      chart-type            (assoc :displayIsLocked true
                                   :display (keyword chart-type))
      (seq column-settings) (assoc :visualization_settings {:column_settings column-settings})))))

(defn- resolve-query-link
  "Resolve a metabase://query/{id} link to a /question# URL."
  [query-id queries-state]
  (if-let [query (get queries-state query-id)]
    (str "/question#" (query->url-hash query))
    (do
      (log/warn "Query not found for link resolution" {:query-id query-id
                                                       :available (keys queries-state)})
      nil)))

(defn- resolve-chart-link
  "Resolve a metabase://chart/{id} link to a proper URL.
  Charts contain visualization settings and reference queries.
  Falls back to treating the ID as a query ID if no chart is found
  (handles LLM mistakes where it uses chart/ instead of query/)."
  [chart-id charts-state queries-state]
  (if-let [chart (get charts-state chart-id)]
    (let [{[query] :queries
           {:keys [chart_type column_settings]} :visualization_settings} chart]
      (if (nil? query)
        (log/warn "Query not found for chart" {:chart-id chart-id})
        (query-and-viz-link query chart_type column_settings)))
    ;; Chart not found - fall back to checking if it's actually a query ID
    ;; (LLM sometimes uses metabase://chart/ when it should use metabase://query/)
    (if-let [query (get queries-state chart-id)]
      (do
        (log/debug "Treating chart link as query link" {:id chart-id})
        (str "/question#" (query->url-hash query)))
      (do
        (log/warn "Chart not found for link resolution" {:chart-id chart-id
                                                         :available-charts (keys charts-state)
                                                         :available-queries (keys queries-state)})
        nil))))

(def ^:private entity-id-pattern
  "Matches the ID of a `metabase://{type}/{id}` link that names an entity, and captures the numeric ID. It takes a
  bare numeric ID, a numeric ID with a frontend slug (lowercase, because that is the output of `slugg`), and a numeric
  ID with a `read_resource` sub-path or query string."
  #"(\d+)(?:-[a-z0-9-]+|[/?#].*)?")

(defn- resolve-entity-or-conversation-link
  "Resolve a metabase://{type}/{id} link to a proper URL. `entity-path` is the [[link-type-paths]] value of the type.
  The frontend reads the ID with `parseInt`, so a leading digit selects an entity. Thus only a value that matches
  [[entity-id-pattern]] goes to an entity page, and the page gets the numeric ID alone.
  A canonical UUID never goes to an entity page: chart IDs are UUIDs, and a UUID can match the slug form of
  [[entity-id-pattern]] when it starts with eight digits.
  A bare numeric ID is an entity, also when a chart seeded from that entity has the same ID. The model can also put
  the ID of a query or chart from this conversation in such a link, so any other ID that is in the conversation opens
  the ad-hoc query. Any other ID resolves to nil."
  [entity-path entity-id charts-state queries-state]
  (let [numeric-id       (when-not (re-matches u/uuid-regex entity-id)
                           (second (re-matches entity-id-pattern entity-id)))
        in-conversation? (or (contains? charts-state entity-id)
                             (contains? queries-state entity-id))]
    (if (and numeric-id
             (or (= numeric-id entity-id)
                 (not in-conversation?)))
      (str entity-path "/" numeric-id)
      (resolve-chart-link entity-id charts-state queries-state))))

(defn- resolve-measure-link
  "Resolve a metabase://measure/{id} link to the measure's Data Studio page, or nil when the measure is
  unknown."
  [entity-id measure-table-ids]
  (let [measure-id (parse-long entity-id)
        table-id   (get measure-table-ids measure-id)]
    (if table-id
      (str "/data-studio/library/tables/" table-id "/measures/" measure-id)
      (log/warn "Measure not found for link resolution" {:measure-id entity-id}))))

(defn- resolve-segment-link
  "Resolve a metabase://segment/{id} link to an ad-hoc question on the segment's table filtered by the
  segment, or nil when the segment is unknown."
  [entity-id segment-tables]
  (let [segment-id                       (parse-long entity-id)
        {table-id :table_id db-id :db_id} (get segment-tables segment-id)]
    (if db-id
      (str "/question#?db=" db-id "&table=" table-id "&segment=" segment-id)
      (log/warn "Segment not found for link resolution" {:segment-id entity-id}))))

;;; Main Link Resolution

(defn- uri-type-and-id
  "The entity type and ID of the metabase:// URI `uri`, or nil when it is not one or either part is blank."
  [uri]
  (when (and uri (str/starts-with? uri "metabase://"))
    (let [[entity-type entity-id] (str/split (subs uri 11) #"/" 2)]
      (when-not (or (str/blank? entity-type) (str/blank? entity-id))
        [entity-type entity-id]))))

(defn- uri-entity-ids
  "The positive numeric IDs of the URIs among `uris` whose entity type is `entity-type`."
  [entity-type uris]
  (into #{}
        (comp (keep uri-type-and-id)
              (keep (fn [[uri-type entity-id]]
                      (when (= uri-type entity-type)
                        (parse-long entity-id))))
              (filter pos-int?))
        uris))

(defn- link-entities
  "The Table IDs of the measures and the Table and Database IDs of the segments that `uris` name, read once."
  [uris]
  (let [measure-ids (uri-entity-ids "measure" uris)
        segment-ids (uri-entity-ids "segment" uris)]
    {:measure-table-ids (when (seq measure-ids) (metabot.db/measure-table-ids measure-ids))
     :segment-tables    (when (seq segment-ids) (metabot.db/segment-tables segment-ids))}))

(defn resolve-metabase-uri
  "Resolve a metabase:// URI to a proper Metabase URL.

  Supported URI formats:
  - metabase://query/{uuid} - Links to query results
  - metabase://chart/{uuid} - Links to chart visualizations
  - metabase://question/{id} - Links to saved questions
  - metabase://model/{id} - Links to models
  - metabase://metric/{id} - Links to metrics
  - metabase://dashboard/{id} - Links to dashboards
  - metabase://document/{id} - Links to documents
  - metabase://table/{id} - Links to tables
  - metabase://measure/{id} - Links to measures
  - metabase://segment/{id} - Links to segments (as questions)
  - metabase://transform/{id} - Links to transforms

  Types that map to an entity path also open a query or chart from this conversation when `{id}` is its ID. See
  [[resolve-entity-or-conversation-link]].

  `entities` is what [[link-entities]] returns for the URIs of the text; without it, this reads them for `uri` alone.

  Returns the resolved URL or nil if resolution fails."
  ([uri queries-state charts-state]
   (resolve-metabase-uri uri queries-state charts-state (link-entities [uri])))
  ([uri queries-state charts-state {:keys [measure-table-ids segment-tables]}]
   (when-let [[entity-type entity-id] (uri-type-and-id uri)]
     (case entity-type
       "query"    (resolve-query-link entity-id queries-state)
       "chart"    (resolve-chart-link entity-id charts-state queries-state)
       "measure"  (resolve-measure-link entity-id measure-table-ids)
       "segment"  (resolve-segment-link entity-id segment-tables)
       (if-let [entity-path (get link-type-paths entity-type)]
         (resolve-entity-or-conversation-link entity-path entity-id charts-state queries-state)
         (log/warn "Unknown entity type for link" {:type entity-type :id entity-id}))))))

;;; Markdown Link Processing

(def link-pattern
  "Regex matching a complete markdown link [text](url)."
  #"\[([^\[\]]*)\]\(([^()]*)\)")

(defn resolve-links
  "Resolve all metabase:// links in text, replacing them with proper URLs.

  Takes text containing markdown links like [Chart](metabase://chart/uuid)
  and replaces metabase:// URLs with proper Metabase URLs.
  Non-metabase:// links are preserved unchanged.

  `link-registry-atom` is an atom of {resolved-url original-metabase-uri}.
  Every successful resolution is recorded so that resolved URLs can later be
  inverted back to metabase:// URIs (see [[invert-links]]).

  Returns the text with all resolvable links replaced."
  [text queries-state charts-state link-registry-atom]
  (when (string? text)
    (let [entities (link-entities (map #(nth % 2) (re-seq link-pattern text)))]
      (str/replace text link-pattern
                   (fn [[_ link-text url]]
                     (if (str/starts-with? url "metabase://")
                       (if-let [resolved (resolve-metabase-uri url queries-state charts-state entities)]
                         (do
                           (swap! link-registry-atom assoc resolved url)
                           (str "[" link-text "](" resolved ")"))
                         (do
                           (log/warn "Failed to resolve link URL" {:url url})
                           link-text))
                       (str "[" link-text "](" url ")")))))))

;;; Link Inversion

(defn- invert-matched-links
  "Replace resolved URLs with original metabase:// URIs using pattern matching.
  `match->url` extracts the URL from a regex match.
  `rebuild` reconstructs the link syntax given [match-groups original-uri]."
  [text pattern match->url rebuild registry-map]
  (if (or (not (string? text))
          (empty? text)
          (empty? registry-map))
    text
    (str/replace text pattern
                 (fn [match]
                   (if-let [original (get registry-map (match->url match))]
                     (rebuild match original)
                     (first match))))))

(defn invert-links
  "Replace resolved URLs with their original metabase:// URIs.

  Only replaces URLs that appear inside `[text](url)` markdown syntax.
  `registry-map` is a map of {resolved-url original-metabase-uri}.

  Returns `text` unchanged if `registry-map` is empty or nil."
  [text registry-map]
  (invert-matched-links text
                        link-pattern
                        (fn [[_ _ url]] url)
                        (fn [[_ link-text _] original]
                          (str "[" link-text "](" original ")"))
                        registry-map))

;;; Slack Link Processing

(def slack-link-pattern
  "Regex matching a complete Slack-format link <metabase://type/id|text>."
  #"<(metabase://[^>|]+)(?:\|([^>]*))?>")

(defn- resolve-slack-link
  "Resolve a single Slack-format metabase:// link match. Returns the replacement string."
  [queries charts entities link-registry-atom [_ url link-text]]
  (if-let [resolved (resolve-metabase-uri url queries charts entities)]
    (let [absolute-url (str (system/site-url) resolved)]
      (swap! link-registry-atom assoc absolute-url url)
      (if link-text
        (str "<" absolute-url "|" link-text ">")
        (str "<" absolute-url ">")))
    (do
      (log/warn "Failed to resolve Slack link URL" {:url url})
      (or link-text url))))

(defn resolve-slack-links
  "Resolve all Slack-format metabase:// links in text.

  `link-registry-atom` is an atom of {absolute-url original-metabase-uri}.
  Every successful resolution is recorded so that resolved URLs can later
  be inverted back to metabase:// URIs (see [[invert-slack-links]])."
  [text queries charts link-registry-atom]
  (let [entities (link-entities (map second (re-seq slack-link-pattern text)))]
    (str/replace text slack-link-pattern (partial resolve-slack-link queries charts entities link-registry-atom))))

(def ^:private slack-url-link-pattern
  "Regex matching a Slack-format link <url|text> with any HTTP(S) URL."
  #"<(https?://[^>|]+)(?:\|([^>]*))?>")

(defn invert-slack-links
  "Replace resolved absolute URLs with their original metabase:// URIs in Slack-format links.

  Only replaces URLs that appear inside `<url|text>` Slack link syntax.
  `registry-map` is a map of {resolved-absolute-url original-metabase-uri}.

  Returns `text` unchanged if `registry-map` is empty or nil."
  [text registry-map]
  (invert-matched-links text
                        slack-url-link-pattern
                        (fn [[_ url _]] url)
                        (fn [[_ _ link-text] original]
                          (if link-text
                            (str "<" original "|" link-text ">")
                            (str "<" original ">")))
                        registry-map))

(defn resolve-links-xf
  "Transducer that resolves metabase:// links in text parts.

  Takes queries-state and charts-state for link resolution.
  For :text parts, resolves metabase:// links to proper URLs.
  For other part types, passes through unchanged."
  [queries-state charts-state link-registry-atom]
  (map (fn [part]
         (if (and (= (:type part) :text) (:text part))
           (update part :text resolve-links queries-state charts-state link-registry-atom)
           part))))

;;; Part Processing (deprecated, use resolve-links-xf)

(defn process-part-links
  "Process metabase:// links in a part's text content.

  For :text parts, processes the text to resolve metabase:// links.
  For other part types, returns unchanged.

  Deprecated: Use resolve-links-xf transducer instead."
  [part queries-state charts-state link-registry-atom]
  (if (and (= (:type part) :text) (:text part))
    (update part :text resolve-links queries-state charts-state link-registry-atom)
    part))

(defn process-parts-links
  "Process metabase:// links in all parts.
  Returns parts with all text links resolved.

  Deprecated: Use resolve-links-xf transducer instead."
  [parts queries-state charts-state link-registry-atom]
  (into [] (resolve-links-xf queries-state charts-state link-registry-atom) parts))
