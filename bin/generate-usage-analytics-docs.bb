#!/usr/bin/env bb

(ns generate-usage-analytics-docs
  "Generate a markdown reference for the Usage Analytics collection by walking
   the shipped serdes YAML files. Also extracts a few categorical column-value
   lists from their canonical sources (Malli schemas, event derives, SQL views).

   Run from the repo root:

     ./bin/generate-usage-analytics-docs.bb

   Output: docs/usage-and-performance-tools/usage-analytics-reference.md"
  (:require [babashka.fs :as fs]
            [clj-yaml.core :as yaml]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def ^:private config
  {:yaml-dir "resources/instance_analytics/collections/main/usage_analytics"
   :template "bin/templates/usage-analytics-reference-intro.md"
   :output   "docs/usage-and-performance-tools/usage-analytics-reference.md"
   :sources  {:query-sources     "src/metabase/lib/schema/info.cljc"
              :audit-log-events  "src/metabase/audit_app/events/audit_log.clj"
              :source-dirs       ["src" "enterprise/backend/src"]
              :content-views     "resources/migrations/instance_analytics_views/content"
              :view-log-views    "resources/migrations/instance_analytics_views/view_log"}})

;; ---------------------------------------------------------------------------
;; Categorical-column rename/exclusion config
;; ---------------------------------------------------------------------------

(def ^:private audit-topic-renames
  "Topic renames applied by the v_audit_log SQL view's CASE statement.
   Keep in sync with resources/migrations/instance_analytics_views/audit_log/v*/mysql-audit_log.sql."
  {"pulse-create" "subscription-create"
   "pulse-delete" "subscription-delete"})

(def ^:private audit-topic-exclusions
  "Topics filtered out of the v_audit_log SQL view's WHERE clause."
  #{"card-read" "card-query" "dashboard-read" "dashboard-query"})

(def ^:private event-derive-re
  "Matches `(events/derive! :event/<topic> <parent>)`. Group 1 is the topic; group 2 matches
   only when the parent is a keyword, so its absence means the call shape drifted and we
   would silently drop that topic."
  #"\((?:[a-zA-Z0-9.-]+/)?derive!\s+:event/([a-z0-9-]+)(\s+:)?")

(def ^:private audit-spec-namespaces
  "Namespaces whose `spec` multimethod holds the audit spec of a model."
  #{'metabase.audit-app.core 'metabase.audit-app.spec})

(def ^:private default-topic-prefixes
  "For each audited model whose spec has no `:topics` (and no `:parent`), the prefix of the
   `:event/<prefix>-create|update|delete` lifecycle events its write functions publish. Without
   `:topics`, the audit log stores each write under the name of its event. A value is the prefix,
   for a model that publishes all three events, or `{:prefix \"x\" :ops #{\"create\" \"update\"}}`
   for a model that publishes only some. Hardcoded because the event name is not derivable from
   the model name; see [[default-spec-topics]], which throws when a model is missing here or its
   events no longer appear in code, [[audit-spec-topics]], which throws when an entry is no longer
   used, and [[check-prefixed-events!]], which throws on other events with the same prefix."
  {:model/CardTest        "card-test"
   :model/CustomVizPlugin "custom-viz-plugin"
   :model/Database        "database"
   :model/Glossary        "glossary"
   :model/Measure         "measure"
   :model/PermissionsGroup "group"
   :model/Segment         "segment"
   :model/SegmentTest     "segment-test"
   :model/TestSuite       "test-suite"
   :model/TransformTest   "transform-test"})

(def ^:private unaudited-events
  "Events whose names start with a prefix in [[default-topic-prefixes]] but that the audit log
   does not record: no `derive!` in the audit-log event file and no audit spec names them. Listed
   so that [[check-prefixed-events!]] can throw on any other such event, which can carry rows of
   the model under a topic that this generator does not know."
  #{"database-router-create" "database-router-delete" "database-router-update"
    ;; The :topics of PermissionsGroupMembership leave out :update, so an update records nothing.
    "group-membership-update"})

(def ^:private content-card-types
  "Values from report_card.type yielded by the `type AS entity_type` UNION
   arm in the v_content SQL view."
  ["model" "question"])

(def ^:private view-log-entity-types
  "Entity types written to view_log by the event handlers in
   src/metabase/view_log/events/view_log.clj and src/metabase/documents/view_log.clj.
   Hardcoded because `model AS entity_type` leaves no SQL literals to extract; see
   [[assert-view-log-sql-shape!]]."
  ["card" "collection" "dashboard" "document" "table"])

;; ---------------------------------------------------------------------------
;; Shared helpers
;; ---------------------------------------------------------------------------

(defn- sorted-values
  "Every extractor's output contract: a sorted, deduped, non-empty vector. Throws when empty
   so a moved or renamed source surfaces loudly instead of silently emptying a documented list."
  [label coll]
  (let [values (vec (sort (distinct coll)))]
    (when (empty? values)
      (throw (ex-info (str "Extracted 0 " label "; source likely moved or changed shape")
                      {:extractor label})))
    values))

(defn- latest-vN-dir
  "Return the directory under `parent` with the highest numeric vN suffix."
  [parent]
  (let [dirs (->> (fs/list-dir parent)
                  (filter fs/directory?)
                  (filter #(re-matches #"v\d+" (fs/file-name %))))]
    (when (empty? dirs)
      (throw (ex-info (str "No vN directories under " parent) {:parent parent})))
    (->> dirs
         (sort-by #(Long/parseLong (subs (fs/file-name %) 1)))
         last)))

;; ---------------------------------------------------------------------------
;; YAML loading + classification
;; ---------------------------------------------------------------------------

(defn- yaml-file? [p]
  (boolean (re-find #"\.ya?ml$" (str p))))

(defn- read-yaml
  "Parse a YAML file into `{:path ... :doc ...}`."
  [path]
  (try
    {:path (str path)
     :doc  (yaml/parse-string (slurp (str path)))}
    (catch Exception e
      (throw (ex-info (str "Failed to parse YAML: " path)
                      {:path (str path) :cause (.getMessage e)} e)))))

(defn- serdes-model
  "Read the entity kind from a YAML's serdes/meta block (last entry wins —
   nested entities such as DashboardCards put their parent first)."
  [doc]
  (some-> doc :serdes/meta last :model))

(defn- dashboard? [doc] (= "Dashboard" (serdes-model doc)))
(defn- model?     [doc] (and (= "Card" (serdes-model doc))
                             (= "model" (some-> doc :type name))))

;; ---------------------------------------------------------------------------
;; Collectors
;; ---------------------------------------------------------------------------

(defn- top-level-yamls
  "Return `{:path :doc}` maps for every YAML directly in the usage-analytics
   collection (excluding files inside dashboard subdirectories)."
  [yaml-dir]
  (->> (fs/list-dir yaml-dir)
       (filter #(and (fs/regular-file? %) (yaml-file? %)))
       (map read-yaml)
       (sort-by :path)))

(defn- dashboard-card-names
  "Card display names from the sibling subdir holding the Card YAMLs that a dashboard's
   inline DashboardCards reference, ordered by filename."
  [dashboard-path]
  (let [dir (fs/path (fs/parent dashboard-path)
                     (str/replace (fs/file-name dashboard-path) #"\.ya?ml$" ""))]
    (when (fs/directory? dir)
      (->> (fs/list-dir dir)
           (filter yaml-file?)
           (map read-yaml)
           (sort-by :path)
           (keep (comp :name :doc))))))

(defn- dashboard-entries [yamls]
  (for [{:keys [path doc]} yamls
        :when (dashboard? doc)]
    {:name        (:name doc)
     :description (:description doc)
     :label       "Cards"
     :items       (dashboard-card-names path)}))

(defn- model-entries [yamls]
  (for [{:keys [doc]} yamls
        :when (model? doc)]
    {:name        (:name doc)
     :description (:description doc)
     :label       "Columns"
     :items       (keep :display_name (:result_metadata doc))}))

;; ---------------------------------------------------------------------------
;; Categorical-column extractors
;; ---------------------------------------------------------------------------

(defn- query-sources
  "Read the [:enum ...] body of `::context` in info.cljc and return its
   keyword names as sorted strings."
  [src]
  (let [content (slurp src)
        ;; Only an optional docstring may sit between `::context` and its `[:enum`, so a
        ;; `::context` that stops being an enum throws below rather than matching some later
        ;; definition's `[:enum` and yielding a plausible-looking wrong list.
        m       (re-find #"(?s)\(mr/def\s+::context\s*(?:\"[^\"]*\"\s*)?\[:enum(.*?)\]\)" content)]
    (when-not m
      (throw (ex-info (str "Could not find (mr/def ::context [:enum ...]) in " src)
                      {:source src})))
    (->> (re-seq #":([a-z][a-z0-9-]*(?:/[a-z][a-z0-9-]*)?)" (second m))
         (map second)
         (remove #(str/includes? % "/"))
         (sorted-values "query sources"))))

(defn- derived-event-topics
  "Grep [[event-derive-re]] over the audit-log event file: the topics of the events that it
   records by name."
  [src]
  (let [forms   (re-seq event-derive-re (slurp src))
        ;; Guard against partial drift: `sorted-values` only catches the case where every
        ;; call site changed shape, not where a few did and get silently dropped.
        drifted (keep #(when-not (nth % 2) (second %)) forms)]
    (when (seq drifted)
      (throw (ex-info (str "`derive!` parent is no longer a keyword for: " (str/join ", " drifted))
                      {:source src :topics (vec drifted)})))
    (sorted-values "derived audit log topics" (map second forms))))

;; Model writes record topics through the `audit/spec` multimethod (`:topics` and `:moments`),
;; not through `derive!`, so those are read by parsing the spec forms.

(defn- parse-forms
  "Parse every top-level form of the Clojure file `path`, keeping `::kw` and aliases unresolved
   for [[ns-aliases]] to handle."
  [path]
  (edamame/parse-string-all (slurp (str path))
                            {:all          true
                             :read-cond    :allow
                             :features     #{:clj}
                             :auto-resolve (fn [alias] (if (= :current alias) 'current (symbol (str alias))))}))

(defn- ns-context
  "The namespace of the `ns` form in `forms`, with the aliases (`:as`, `:as-alias`) and referred
   symbols of its `:require`, as `{:ns :aliases :refers}`."
  [forms]
  (let [ns-form  (first (filter #(and (seq? %) (= 'ns (first %))) forms))
        libspecs (for [clause (rest ns-form)
                       :when  (and (seq? clause) (= :require (first clause)))
                       spec   (rest clause)
                       :let   [[ns-sym & opts] (if (symbol? spec) [spec] spec)]
                       ;; Skip prefix lists such as `[metabase.foo bar [baz :as b]]`.
                       :when  (and (symbol? ns-sym)
                                   (even? (count opts))
                                   (every? keyword? (take-nth 2 opts)))]
                   [ns-sym (apply hash-map opts)])]
    {:ns      (second ns-form)
     :required (set (map first libspecs))
     :aliases (into {} (for [[ns-sym opts] libspecs
                             alias         (keep opts [:as :as-alias])]
                         [alias ns-sym]))
     :refers  (into {} (for [[ns-sym {:keys [refer]}] libspecs
                             :when (sequential? refer)
                             sym   refer]
                         [sym ns-sym]))}))

(defn- resolve-ns
  "The namespace that `sym`, as written in a file with `ctx` (see [[ns-context]]), belongs to, or
   nil when its alias is unknown."
  [{:keys [ns aliases refers required]} sym]
  (if-let [qualifier (some-> (namespace sym) symbol)]
    (or (get aliases qualifier)
        (when (or (contains? required qualifier) (= qualifier ns)) qualifier))
    (get refers sym ns)))

(defn- ns-file
  "The source file of the namespace `ns-sym` under `source-dirs`."
  [source-dirs ns-sym]
  (let [base (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))]
    (or (first (for [dir source-dirs, ext [".clj" ".cljc"]
                     :let [f (fs/path dir (str base ext))]
                     :when (fs/exists? f)]
                 f))
        (throw (ex-info (str "No source file for namespace " ns-sym) {:ns ns-sym})))))

(defn- tail-topics
  "The keywords that `form` can return. Throws on a tail form it does not understand, so a topic
   fn that changes shape fails loudly instead of dropping topics."
  [form]
  (cond
    (keyword? form)       #{form}
    (or (nil? form) (false? form)) #{}
    (and (seq? form) ('#{if if-not if-let if-some} (first form)))
    (into (tail-topics (nth form 2 nil)) (tail-topics (nth form 3 nil)))

    (and (seq? form) ('#{when when-not when-let when-some let do} (first form)))
    (tail-topics (last form))

    (and (seq? form) (= 'cond (first form)))
    (into #{} (mapcat tail-topics) (take-nth 2 (drop 2 form)))

    (and (seq? form) (= 'or (first form)))
    (into #{} (mapcat tail-topics) (rest form))

    ;; (case expr test result ... default?): the results, then the default.
    (and (seq? form) (= 'case (first form)))
    (let [clauses (drop 2 form)]
      (into #{} (mapcat tail-topics) (concat (take-nth 2 (rest clauses))
                                             (when (odd? (count clauses)) [(last clauses)]))))

    ;; (condp pred expr test result ... default?); `:>>` passes the test result to a fn.
    (and (seq? form) (= 'condp (first form)) (not (some #{:>>} form)))
    (let [clauses (drop 3 form)]
      (into #{} (mapcat tail-topics) (concat (take-nth 2 (rest clauses))
                                             (when (odd? (count clauses)) [(last clauses)]))))

    :else
    (throw (ex-info (str "Cannot tell which topics this form returns: " (pr-str form))
                    {:form form}))))

(defn- fn-topics
  "The topics that the topic fn `sym`, as written in the spec of `model` in the file `path` with
   `ctx`, returns."
  [source-dirs {:keys [model path ctx]} sym]
  (let [ns-sym (or (resolve-ns ctx sym)
                   (throw (ex-info (str "Unknown alias in topic fn " sym " in spec of " model)
                                   {:fn sym :model model :source (str path)})))
        path   (if (= ns-sym (:ns ctx)) path (ns-file source-dirs ns-sym))
        defn   (or (first (filter #(and (seq? %)
                                        (contains? '#{defn defn- mu/defn mu/defn-} (first %))
                                        (= (name sym) (str (second %))))
                                  (parse-forms path)))
                   (throw (ex-info (str "No defn of topic fn " sym " in " path) {:fn sym :source (str path)})))]
    (tail-topics (last defn))))

(defn- code-only
  "`text` with its strings, comments and character literals removed, so that a search finds
   only code."
  [text]
  (->> (re-seq #"(?s)\"(?:[^\"\\]|\\.)*\"|;[^\n]*|\\.|([^\";\\]+)" text)
       (keep second)
       (str/join " ")))

(def ^:private spec-defmethod-re
  "Matches the head of a `(defmethod <ns>/spec :model/X` form. Group 1 is the namespace or alias,
   if any, and group 2 is the model name."
  #"\(defmethod\s+(?:([a-zA-Z0-9.-]+)/)?spec\s+:model/([A-Za-z0-9.-]+)")

(defn- audit-spec-sym?
  "True when the `spec` symbol `sym`, as written in a file with `ctx`, can be the audit spec
   multimethod: it resolves to [[audit-spec-namespaces]], or it does not resolve. The second case
   keeps a spec with an unknown alias in the checks of [[file-spec-forms]], which then throw."
  [ctx sym]
  (let [ns-sym (resolve-ns ctx sym)]
    (or (nil? ns-sym) (contains? audit-spec-namespaces ns-sym))))

(defn- file-spec-forms
  "The audit specs in the file `path`, as `{:model :spec :path :ctx}`. Throws when a `spec`
   defmethod on a model has a namespace that cannot be resolved, or when [[spec-defmethod-re]]
   finds an audit spec that parsing does not, so that no spec drops out quietly. Specs of other
   multimethods, such as `serialization/spec`, are left out before the checks."
  [path text]
  (let [forms     (parse-forms path)
        ctx       (ns-context forms)
        defmethods (for [form  forms
                         :when (and (seq? form)
                                    (= 'defmethod (first form))
                                    (symbol? (second form))
                                    (= "spec" (name (second form)))
                                    (keyword? (nth form 2 nil))
                                    (= "model" (namespace (nth form 2)))
                                    (audit-spec-sym? ctx (second form)))]
                     form)
        grepped   (set (for [[_ qualifier model] (re-seq spec-defmethod-re (code-only text))
                             :when (audit-spec-sym? ctx (symbol qualifier "spec"))]
                         (keyword "model" model)))
        parsed    (set (map #(nth % 2) defmethods))]
    (when (not= grepped parsed)
      (throw (ex-info (str "Text and parsed `spec` defmethods differ in " path)
                      {:source (str path) :grepped grepped :parsed parsed})))
    (for [form  defmethods
          :let  [model  (nth form 2)
                 ns-sym (or (resolve-ns ctx (second form))
                            (throw (ex-info (str "Cannot resolve " (second form) " for " model " in " path)
                                            {:source (str path) :model model})))]
          :when (contains? audit-spec-namespaces ns-sym)
          :let  [spec (last form)]]
      (if (map? spec)
        {:model model :spec spec :path path :ctx ctx}
        (throw (ex-info (str "Audit spec of " model " is no longer a map literal in " path)
                        {:source (str path) :model model}))))))

(defn- spec-forms
  "Every `(defmethod <audit>/spec :model/X [...] {...})` under `source-dirs`, as
   `{:model :spec :path :ctx}`."
  [source-dirs]
  (for [dir   source-dirs
        path  (fs/glob dir "**.{clj,cljc}")
        :let  [text (slurp (str path))]
        :when (re-find spec-defmethod-re text)
        spec  (file-spec-forms path text)]
    spec))

(defn- default-spec-topics
  "The topics of a model whose spec has no `:topics`: the names of the lifecycle events that its
   write functions publish, checked against the code in `all-source`. This is a best guess: it
   assumes that the model's rows come only through `:event/<prefix>-create|update|delete`. A row
   that another event carries is stored under that event's name, which this list does not have."
  [all-source model]
  (let [entry            (or (get default-topic-prefixes model)
                             (throw (ex-info (str "Audit spec of " model " has no :topics. Add the prefix of its"
                                                  " lifecycle events to default-topic-prefixes.")
                                             {:model model})))
        {:keys [prefix ops]} (if (string? entry) {:prefix entry} entry)]
    (for [op (sort (or ops #{"create" "update" "delete"}))
          :let [topic (str prefix "-" op)]]
      (if (re-find (re-pattern (str ":event/" topic "(?![A-Za-z0-9*+!?<>=_/-])")) all-source)
        (keyword topic)
        (throw (ex-info (str "No :event/" topic " in source for " model ". If " model " no longer"
                             " publishes it, give its entry in default-topic-prefixes as"
                             " {:prefix \"" prefix "\" :ops #{...}} without \"" op "\".")
                        {:model model :topic topic}))))))

(defn- prefix-of
  "The event prefix of an entry in [[default-topic-prefixes]]."
  [entry]
  (if (string? entry) entry (:prefix entry)))

(defn- check-prefixed-events!
  "Throws when the code in `all-source` has an `:event/<prefix>-...` keyword, for a prefix in
   [[default-topic-prefixes]], that is not in `topics` (every topic found before renames and
   exclusions) or [[unaudited-events]]. Such an event can carry rows of a model without `:topics`
   to the audit log under a topic that [[default-spec-topics]] does not give."
  [all-source topics]
  (let [known   (into (set topics) unaudited-events)
        unknown (sort (distinct (for [entry (vals default-topic-prefixes)
                                      [_ topic] (re-seq (re-pattern (str ":event/(" (prefix-of entry)
                                                                         "-[a-z0-9-]*[a-z0-9])"))
                                                        all-source)
                                      :when (not (contains? known topic))]
                                  topic)))]
    (when (seq unknown)
      (throw (ex-info (str "Events with the prefix of a model without :topics, not known to the audit"
                           " log topics: " (str/join ", " unknown) ". If the audit log records one,"
                           " add it to default-topic-prefixes (as an op) or derive it; if not, add"
                           " it to unaudited-events.")
                      {:events (vec unknown)})))))

(defn- event-source
  "The code, without strings and comments, of every file under `source-dirs` that names an event."
  [source-dirs]
  (str/join "\n" (for [dir source-dirs, p (fs/glob dir "**.{clj,cljc}")
                       :let [text (slurp (str p))]
                       :when (str/includes? text ":event/")]
                   (code-only text))))

(defn- audit-spec-topics
  "The topics that the audit specs of models record: their `:topics` (keywords, or the keywords
   their topic fns return), their `:moments`, or the default lifecycle-event names."
  [source-dirs all-source]
  (let [specs      (spec-forms source-dirs)
        ;; An entry is used only by a spec that has neither `:topics` nor `:parent`.
        used       (set (for [{:keys [model spec]} specs
                              :when (not (or (contains? spec :topics) (:parent spec)))]
                          model))
        stale      (remove used (keys default-topic-prefixes))]
    (when (empty? specs)
      (throw (ex-info "Found no audit specs; source likely moved" {:dirs source-dirs})))
    (when (seq stale)
      (throw (ex-info (str "default-topic-prefixes names models that do not use it (no audit spec,"
                           " or a spec with :topics or :parent): "
                           (str/join ", " stale))
                      {:models (vec stale)})))
    (->> (for [{:keys [model spec] :as spec-form} specs
               topic (concat
                      ;; A child's own writes are recorded under its parent's topics, but the
                      ;; audit log records the moments of every spec.
                      (cond
                        (:parent spec)
                        nil

                        (contains? spec :topics)
                        (mapcat (fn [v]
                                  (cond
                                    (keyword? v) [v]
                                    (symbol? v)  (fn-topics source-dirs spec-form v)
                                    :else        (throw (ex-info (str "Unsupported :topics value in spec of " model)
                                                                 {:model model :value v}))))
                                (vals (:topics spec)))

                        :else
                        (default-spec-topics all-source model))
                      (map :topic (:moments spec)))]
           (if (keyword? topic)
             (name topic)
             (throw (ex-info (str "Non-keyword topic in spec of " model) {:model model :topic topic}))))
         (sorted-values "audit spec topics"))))

(defn- audit-log-topics
  "Combine the topics of events derived in the audit-log event file with those of the audit
   specs of models, then apply the v_audit_log SQL view's rename and exclusion rules so the list
   matches what users see in the analytics model."
  [{:keys [audit-log-events source-dirs]}]
  (let [all-source (event-source source-dirs)
        topics     (concat (derived-event-topics audit-log-events)
                           (audit-spec-topics source-dirs all-source))]
    (check-prefixed-events! all-source topics)
    (->> topics
         (remove audit-topic-exclusions)
         (map #(get audit-topic-renames % %))
         (sorted-values "audit log topics"))))

(defn- content-entity-types
  "Pull `'X' AS entity_type` literals from the latest mysql-content.sql view,
   plus the report_card.type values when the view's CASE-on-type arm is
   present."
  [views-dir]
  (let [sql-file      (str (fs/path (latest-vN-dir views-dir) "mysql-content.sql"))
        content       (slurp sql-file)
        literals      (->> (re-seq #"(?i)'([a-z_]+)'\s+as\s+entity_type" content)
                           (map second))
        has-card-arm? (and (re-find #"(?i)type\s+as\s+entity_type" content)
                           (re-find #"(?i)report_card" content))]
    (->> (concat literals (when has-card-arm? content-card-types))
         (sorted-values "content entity types"))))

(defn- assert-view-log-sql-shape!
  "Throws if the v_view_log SQL view stops using `model AS entity_type` —
   the assumption that lets us hardcode [[view-log-entity-types]]."
  [views-dir]
  (let [sql-file (str (fs/path (latest-vN-dir views-dir) "mysql-view_log.sql"))]
    (when-not (re-find #"(?i)model\s+as\s+entity_type" (slurp sql-file))
      (throw (ex-info "v_view_log SQL no longer uses `model AS entity_type`. Re-derive view-log-entity-types manually."
                      {:source sql-file})))))

(defn- categorical-entries
  "The fixed-value column lists, each read from its canonical source."
  [sources]
  [{:name        "Activity log topics"
    :description "The Topic column on the [Activity log](#activity-log) model takes one of:"
    :items       (audit-log-topics sources)}
   {:name        "Query log query sources"
    :description "The Query Source column on the [Query log](#query-log) model takes one of:"
    :items       (query-sources (:query-sources sources))}
   {:name        "Content entity types"
    :description "The Entity Type column on the [Content](#content) model takes one of:"
    :items       (content-entity-types (:content-views sources))}
   {:name        "View log entity types"
    :description "The Entity Type column on the [View log](#view-log) model takes one of:"
    :items       view-log-entity-types}])

;; ---------------------------------------------------------------------------
;; Markdown rendering
;; ---------------------------------------------------------------------------

(defn- bullet-list [items]
  (str/join "\n" (map #(str "- " %) items)))

(defn- section-markdown
  "Render one `###` subsection from `{:name :description :label :items}`. The list is
   dropped when `items` is empty, and rendered bare when there is no `label`."
  [{:keys [name description label items]}]
  (->> [(str "### " name)
        description
        (when (seq items)
          (str (when label (str label ":\n\n")) (bullet-list items)))]
       (remove str/blank?)
       (str/join "\n\n")))

(defn- sections-markdown [entries]
  (str/join "\n\n" (map section-markdown entries)))

(defn- document-markdown
  [{:keys [intro dashboards models categorical]}]
  (str (str/join "\n\n"
                 (remove str/blank?
                         [(str/trimr intro)
                          "## Dashboards"
                          (sections-markdown dashboards)
                          "## Models"
                          (sections-markdown models)
                          "## Categorical column values"
                          "Some columns in the models above hold one of a fixed set of values."
                          (sections-markdown categorical)]))
       "\n"))

;; ---------------------------------------------------------------------------
;; Entry point
;; ---------------------------------------------------------------------------

(defn- generate! [{:keys [yaml-dir template output sources]}]
  (when-not (fs/directory? yaml-dir)
    (throw (ex-info (str "YAML directory does not exist: " yaml-dir)
                    {:yaml-dir yaml-dir
                     :cwd      (str (fs/cwd))})))
  (assert-view-log-sql-shape! (:view-log-views sources))
  (let [yamls       (top-level-yamls yaml-dir)
        dashboards  (dashboard-entries yamls)
        models      (model-entries     yamls)
        categorical (categorical-entries sources)
        content     (document-markdown
                     {:intro       (slurp template)
                      :dashboards  dashboards
                      :models      models
                      :categorical categorical})]
    (io/make-parents output)
    (spit output content)
    (println (format "Wrote %s" output))
    (println (format "  %d dashboards, %d models, %d categorical columns (%s values)"
                     (count dashboards)
                     (count models)
                     (count categorical)
                     (str/join ", " (map (comp count :items) categorical))))))

(defn -main [& _args]
  (try
    (generate! config)
    (catch Exception e
      (println "Error:" (.getMessage e))
      (when-let [data (ex-data e)]
        (println "  data:" (pr-str data)))
      (System/exit 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
