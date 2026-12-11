(ns metabase.driver.sync
  "General functions and utilities for sync operations across multiple drivers."
  (:require
   [clojure.string :as str]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.log :as log]
   [metabase.workspaces.core :as workspaces])
  (:import
   (java.time Instant LocalDateTime OffsetDateTime ZoneOffset ZonedDateTime)
   (java.util Date)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(defn schema-pattern->re-pattern
  "Converts a schema pattern, as entered in the UI, into regex pattern suitable to be passed into [[re-pattern]].  The
  conversion that happens is from commas into pipes (disjunction), and wildcard characters (`*`) into greedy wildcard
  matchers (`.*`).  These only occur if those characters are not preceded by a backslash, which serves as an escape
  character for purposes of this conversion.  Any whitespace before and after commas is trimmed.

  Examples:
    a,b => a|b
    test* => test.*
    foo*,*bar => foo.*|.*bar
    foo  ,  ba*r  , baz => foo|ba.*r|baz
    crazy\\*schema => crazy\\*schema"
  ^Pattern [^String schema-pattern]
  (re-pattern (->> (str/split schema-pattern #",")
                   (map (comp #(str/replace % #"(^|[^\\\\])\*" "$1.*") str/trim))
                   (str/join "|"))))

(defn- schema-patterns->filter-fn*
  [inclusion-patterns exclusion-patterns]
  (let [inclusion-blank? (str/blank? inclusion-patterns)
        exclusion-blank? (str/blank? exclusion-patterns)]
    (cond
      (and inclusion-blank? exclusion-blank?)
      (constantly true)

      (and (not inclusion-blank?) (not exclusion-blank?))
      (throw (ex-info "Inclusion and exclusion patterns cannot both be specified"
                      {::inclusion-patterns inclusion-patterns
                       ::exclusion-patterns exclusion-patterns}))

      :else
      (let [inclusion? exclusion-blank?
            pattern    (schema-pattern->re-pattern (if inclusion? inclusion-patterns exclusion-patterns))
            match-fn   (fn match-fn [^String s]
                         (when s
                           (let [m (.matcher pattern s)]
                             (.matches m))))]
        ;; for inclusion patterns, never match a `nil` schema; for exclusion patterns, always consider a `nil` schema to
        ;; be ok
        (if inclusion?
          match-fn
          (complement match-fn))))))

(def ^:private schema-patterns->filter-fn (memoize schema-patterns->filter-fn*))

(defn db-details->schema-filter-patterns
  "Given an optional `prop-nm` (which is expected to be a connection property of type `:schema-filters`), and a `database`
  instance, return a vector containing [inclusion-patterns exclusion-patterns]."
  {:added "0.42.0"}
  ([database]
   (let [{prop-name :name} (driver.u/find-schema-filters-prop (driver.u/database->driver database))]
     (db-details->schema-filter-patterns prop-name database)))
  ([prop-nm database]
   (when prop-nm
     (let [db-details             (driver.conn/effective-details database)
           schema-filter-type     (get db-details (keyword (str prop-nm "-type")))
           schema-filter-patterns (get db-details (keyword (str prop-nm "-patterns")))]
       (case schema-filter-type
         "exclusion" [nil schema-filter-patterns]
         "inclusion" [schema-filter-patterns nil]
         [nil nil])))))

(defn include-schema?
  "Returns true if the given `schema-name` should be included/synced, considering the given `inclusion-patterns` and
  `exclusion-patterns` (either provided explicitly or taken from the driver's connection properties). Patterns are
  comma-separated, and can contain wildcard characters (`*`).

  Workspace isolation schemas (`mb__isolation_*`) are excluded on **parent (stats) instances** -- they are
  local-side state created by workspace provisioning and must not bleed into stats's view of the warehouse.
  On **child (workspace-mode) instances** they are NOT excluded -- those are the schemas the local instance
  needs to sync (with table remapping) to surface its workspace's data. The gate is
  `(metabase.workspaces.core/workspace-mode?)`: false on parent (OSS fallback) or any EE instance that
  didn't load a `:workspace` section, true on child instances that did. See GHY-3489 for context."
  {:added "0.42.0"}
  ([database schema-name]
   (let [[inclusion-patterns exclusion-patterns] (db-details->schema-filter-patterns database)]
     (include-schema? inclusion-patterns exclusion-patterns schema-name)))
  ([inclusion-patterns exclusion-patterns schema-name]
   (and (or (workspaces/workspace-mode?)
            (not (driver.u/workspace-isolated-schema? schema-name)))
        (let [filter-fn (schema-patterns->filter-fn inclusion-patterns exclusion-patterns)]
          (filter-fn schema-name)))))

(def valid-table-types
  "Normalized physical relation types stored in `metabase_table.table_type`."
  #{"table" "view" "materialized_view" "dynamic_table" "external_table" "foreign_table" "other"})

(defn normalize-table-type
  "Normalize a raw JDBC or warehouse catalog `TABLE_TYPE` string into one of [[valid-table-types]], or nil when `raw`
  is nil or blank."
  [raw]
  (when (and (some? raw) (not (str/blank? (str raw))))
    (let [s (-> (str raw) str/trim str/upper-case (str/replace #"[\s_-]+" " "))]
      (case s
        ("TABLE" "BASE TABLE" "PARTITIONED TABLE" "MANAGED" "CLONE" "SNAPSHOT"
                 "MEMORY TABLE" "LOG TABLE" "EVENT TABLE" "ICEBERG TABLE" "HYBRID TABLE") "table"
        ("VIEW" "SYSTEM VIEW" "VIRTUAL" "LATE BINDING VIEW")                      "view"
        ("MATERIALIZED VIEW")                                                     "materialized_view"
        ("DYNAMIC TABLE")                                                         "dynamic_table"
        ("EXTERNAL" "EXTERNAL TABLE")                                             "external_table"
        ("FOREIGN" "FOREIGN TABLE" "REMOTE TABLE")                                "foreign_table"
        "other"))))

(defn with-normalized-table-type
  "Convert a raw `:type` or `:table_type` entry on `table` into a normalized `:table_type`, dissociating `:type`."
  [table]
  (let [normalized (or (when (contains? valid-table-types (:table_type table))
                         (:table_type table))
                       (normalize-table-type (or (:table_type table) (:type table))))]
    (cond-> (dissoc table :type)
      normalized (assoc :table_type normalized))))

(defn ->offset-datetime
  "Coerce a warehouse catalog timestamp (`OffsetDateTime`, `ZonedDateTime`, `Instant`, `LocalDateTime`, `Date`,
  epoch-millis `Number`, or ISO-8601 `String`) to a UTC `OffsetDateTime`, or `nil` when blank or unparseable."
  ^OffsetDateTime [v]
  (try
    (cond
      (nil? v)                      nil
      (instance? OffsetDateTime v)  v
      (instance? ZonedDateTime v)   (.toOffsetDateTime ^ZonedDateTime v)
      (instance? Instant v)         (OffsetDateTime/ofInstant ^Instant v ZoneOffset/UTC)
      (instance? LocalDateTime v)   (.atOffset ^LocalDateTime v ZoneOffset/UTC)
      (instance? Date v)            (OffsetDateTime/ofInstant (.toInstant ^Date v) ZoneOffset/UTC)
      (number? v)                   (OffsetDateTime/ofInstant (Instant/ofEpochMilli (long v)) ZoneOffset/UTC)
      (and (string? v)
           (not (str/blank? v)))    (let [parsed (u.date/parse (str/trim v))]
                                      (->offset-datetime parsed))
      :else                         nil)
    (catch Throwable _
      nil)))

(defn collect-capability
  "Run `thunk` to query system catalog view `source-view` during Stage 1B internals collection.
  Returns `{:capability {:status \"available\", :source_view source-view}, :rows (vec ...)}` on success, or catches
  permission, missing-view, or timeout errors and returns
  `{:capability {:status \"unavailable\", :source_view source-view, :reason <message>}, :rows []}`."
  [source-view thunk]
  (try
    (let [rows (vec (thunk))]
      {:capability {:status      "available"
                    :source_view source-view}
       :rows       rows})
    (catch Throwable e
      (log/debugf e "Stage 1B system view %s is unavailable: %s" source-view (ex-message e))
      {:capability {:status      "unavailable"
                    :source_view source-view
                    :reason      (or (not-empty (some-> (ex-message e) str/trim))
                                     (.getSimpleName (class e)))}
       :rows       []})))

(def ^:private sql-reserved-words
  #{"on" "where" "group" "order" "having" "limit" "offset" "inner" "left" "right" "full" "cross"
    "outer" "join" "union" "except" "intersect" "window" "qualify" "returning" "set" "values" "as"
    "and" "or" "not" "in" "is" "null" "true" "false" "select" "from"})

(defn- clean-sql-ident
  [s]
  (when (and (string? s) (not (str/blank? s)))
    (-> s
        str/trim
        (str/replace #"^[\"`\[]+|[\"`\]]+$" ""))))

(defn extract-query-digest-stats
  "Pure helper extracting observed equi-join pairs and WHERE filter columns per table from normalized SQL query digest
  rows `query-rows` (`[{:query String, :calls Number}]`).

  `known-tables` is a collection of `{:schema String|nil, :name String}` maps used to resolve unqualified table names to
  their canonical `[lower-schema lower-name]` key when unambiguous. Returns a map of
  `{[lower-schema lower-table] {:observed_joins [...], :observed_filter_columns [...]}}`."
  [known-tables query-rows]
  (let [canonical-by-pair (into {}
                                (map (fn [{:keys [schema name]}]
                                       [[(some-> schema u/lower-case-en) (u/lower-case-en name)]
                                        {:schema schema, :name name}]))
                                known-tables)
        by-bare-name      (reduce (fn [acc {:keys [schema name]}]
                                    (update acc (u/lower-case-en name) (fnil conj [])
                                            [(some-> schema u/lower-case-en) (u/lower-case-en name)]))
                                  {}
                                  known-tables)
        resolve-table     (fn [raw-schema raw-table]
                            (let [ls (some-> (clean-sql-ident raw-schema) not-empty u/lower-case-en)
                                  lt (some-> (clean-sql-ident raw-table) not-empty u/lower-case-en)]
                              (when (and lt (not (contains? sql-reserved-words lt)))
                                (cond
                                  (and ls (contains? canonical-by-pair [ls lt]))
                                  [ls lt]

                                  (nil? ls)
                                  (let [matches (get by-bare-name lt)]
                                    (when (= 1 (count matches))
                                      (first matches)))

                                  :else nil))))
        rel-pattern       #"(?i)\b(?:from|join)\s+((?:\"[^\"]+\"|`[^`]+`|[A-Za-z_][A-Za-z0-9_$]*)(?:\.(?:\"[^\"]+\"|`[^`]+`|[A-Za-z_][A-Za-z0-9_$]*))?)(?:\s+(?:as\s+)?([A-Za-z_][A-Za-z0-9_$]*))?"
        equi-pattern      #"(?i)\b([A-Za-z_][A-Za-z0-9_$]*)\.(\"[A-Za-z0-9_]+\"|[A-Za-z_][A-Za-z0-9_$]*)\s*=\s*([A-Za-z_][A-Za-z0-9_$]*)\.(\"[A-Za-z0-9_]+\"|[A-Za-z_][A-Za-z0-9_$]*)"
        where-pattern     #"(?is)\bwhere\b(.*?)(?:\bgroup\s+by\b|\border\s+by\b|\bhaving\b|\blimit\b|\bunion\b|;|$)"
        qual-col-pattern  #"([A-Za-z_][A-Za-z0-9_$]*)\.(\"[A-Za-z0-9_]+\"|[A-Za-z_][A-Za-z0-9_$]*)"
        bare-col-pattern  #"(?i)\b([A-Za-z_][A-Za-z0-9_$]*)\s*(?:=|<|>|!=|<>|\bin\b|\blike\b|\bis\s+(?:not\s+)?null\b|\bbetween\b)"]
    (let [{:keys [joins filters]}
          (reduce
           (fn [acc {:keys [query calls]}]
             (if (str/blank? query)
               acc
               (let [call-cnt  (max 1 (long (or calls 1)))
                     alias-map (reduce
                                (fn [m [_ raw-rel raw-alias]]
                                  (let [parts   (str/split raw-rel #"\." 2)
                                        [rs rt] (if (= 2 (count parts)) parts [nil (first parts)])
                                        tkey    (resolve-table rs rt)
                                        alias-k (some-> raw-alias u/lower-case-en)]
                                    (if-not tkey
                                      m
                                      (cond-> (assoc m (second tkey) tkey)
                                        (and alias-k (not (contains? sql-reserved-words alias-k)))
                                        (assoc alias-k tkey)))))
                                {}
                                (re-seq rel-pattern query))
                     tables-in (vec (distinct (vals alias-map)))
                     acc-joins (reduce
                                (fn [jacc [_ la lc ra rc]]
                                  (let [lt   (get alias-map (u/lower-case-en la))
                                        rt   (get alias-map (u/lower-case-en ra))
                                        lcol (clean-sql-ident lc)
                                        rcol (clean-sql-ident rc)]
                                    (if (and lt rt (not= lt rt) (not (str/blank? lcol)) (not (str/blank? rcol)))
                                      (-> jacc
                                          (update-in [lt [rt [lcol] [rcol]]] (fnil + 0) call-cnt)
                                          (update-in [rt [lt [rcol] [lcol]]] (fnil + 0) call-cnt))
                                      jacc)))
                                (:joins acc)
                                (re-seq equi-pattern query))
                     where-str (second (re-find where-pattern query))
                     acc-filts (if (str/blank? where-str)
                                 (:filters acc)
                                 (let [qual-matches (re-seq qual-col-pattern where-str)
                                       with-qual    (reduce
                                                     (fn [facc [_ al col]]
                                                       (let [tk   (get alias-map (u/lower-case-en al))
                                                             ccol (clean-sql-ident col)]
                                                         (if (and tk (not (str/blank? ccol)))
                                                           (update-in facc [tk ccol] (fnil + 0) call-cnt)
                                                           facc)))
                                                     (:filters acc)
                                                     qual-matches)]
                                   (if (= 1 (count tables-in))
                                     (let [only-tk (first tables-in)]
                                       (reduce
                                        (fn [facc [_ col]]
                                          (let [ccol (clean-sql-ident col)]
                                            (if (and (not (str/blank? ccol))
                                                     (not (contains? sql-reserved-words (u/lower-case-en ccol))))
                                              (update-in facc [only-tk ccol] (fnil + 0) call-cnt)
                                              facc)))
                                        with-qual
                                        (re-seq bare-col-pattern where-str)))
                                     with-qual)))]
                 {:joins   acc-joins
                  :filters acc-filts})))
           {:joins {}, :filters {}}
           query-rows)
          all-tkeys (distinct (concat (keys joins) (keys filters)))]
      (into {}
            (map (fn [tk]
                   (let [jmap (get joins tk)
                         fmap (get filters tk)
                         obs-joins (->> jmap
                                        (sort-by (fn [[[_ target-lt local-cols target-cols] cnt]]
                                                   [(- cnt) target-lt local-cols target-cols]))
                                        (mapv (fn [[[target-tk local-cols target-cols] cnt]]
                                                (let [canon (get canonical-by-pair target-tk)]
                                                  {:target_schema   (:schema canon)
                                                   :target_table    (or (:name canon) (second target-tk))
                                                   :local_columns   local-cols
                                                   :target_columns  target-cols
                                                   :query_count_30d cnt}))))
                         obs-filts (->> fmap
                                        (sort-by (fn [[col cnt]] [(- cnt) col]))
                                        (mapv first))]
                     [tk (cond-> {}
                           (seq obs-joins) (assoc :observed_joins obs-joins)
                           (seq obs-filts) (assoc :observed_filter_columns obs-filts))])))
            all-tkeys))))
