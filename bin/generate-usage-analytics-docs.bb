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
  "For each audited model whose spec has neither `:topics` nor `:parent`, the prefix of the
   `:event/<prefix>-create|update|delete` events it publishes. The audit log stores such a write
   under the name of its event. Hardcoded because the event name is not derivable from the model
   name. [[default-spec-topics]] throws when an entry is missing or names an event that is not
   in the code. [[audit-log-topics]] throws when an entry is unused."
  {:model/ActionTest       "action-test"
   :model/CardTest         "card-test"
   :model/CustomVizPlugin  "custom-viz-plugin"
   :model/Database         "database"
   :model/Glossary         "glossary"
   :model/Measure          "measure"
   :model/MeasureTest      "measure-test"
   :model/PermissionsGroup "group"
   :model/Segment          "segment"
   :model/SegmentTest      "segment-test"
   :model/TestFixture      "test-fixture"
   :model/TestSuite        "test-suite"
   :model/TransformTest    "transform-test"})

(def ^:private unaudited-events
  "Events with a prefix from [[default-topic-prefixes]] that the audit log does not record.
   [[check-prefixed-events!]] throws on any other unknown event with such a prefix, because it
   could carry rows of the model under a topic that this generator does not list."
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
;; not through `derive!`, so those are read by parsing the source.

(defn- parse-file
  "The forms of the Clojure file `path`, as `{:path :forms :aliases}`, where `:aliases` maps each
   `:as` or `:as-alias` of the `ns` form to its namespace."
  [path]
  (let [forms   (edamame/parse-string-all (slurp (str path))
                                          {:all          true
                                           :read-cond    :allow
                                           :features     #{:clj}
                                           :auto-resolve (fn [alias] (symbol (str alias)))})
        ns-form (first (filter #(and (seq? %) (= 'ns (first %))) forms))]
    {:path    path
     :forms   forms
     :aliases (some-> ns-form edamame/parse-ns-form :aliases)}))

(defn- resolve-ns
  "The namespace of the qualified symbol `sym` in `file`. A qualifier that is not an alias is
   taken as the full namespace name."
  [{:keys [aliases]} sym]
  (when-let [q (some-> (namespace sym) symbol)]
    (get aliases q q)))

(defn- all-forms
  "Every form in `file`, nested ones too."
  [file]
  (mapcat #(tree-seq coll? seq %) (:forms file)))

(defn- audit-specs
  "Every `(defmethod <audit>/spec :model/X [...] {...})` in `files`, as `{:model :spec :file}`."
  [files]
  (for [file  files
        form  (all-forms file)
        :when (and (seq? form)
                   (= 'defmethod (first form))
                   (symbol? (second form))
                   (= "spec" (name (second form)))
                   (contains? audit-spec-namespaces (resolve-ns file (second form))))
        :let  [model (nth form 2)
               spec  (last form)]]
    (if (map? spec)
      {:model model :spec spec :file file}
      (throw (ex-info (str "Audit spec of " model " is no longer a map literal")
                      {:source (str (:path file)) :model model})))))

(defn- tail-topics
  "The keywords that `form` can return. Throws on a tail form it does not understand, so a topic
   fn that changes shape fails loudly instead of dropping topics."
  [form]
  (let [op (when (seq? form) (first form))]
    (cond
      (keyword? form)                    #{form}
      (nil? form)                        #{}
      ('#{if if-not} op)                 (into (tail-topics (nth form 2 nil)) (tail-topics (nth form 3 nil)))
      ('#{when when-not let do} op)      (tail-topics (last form))
      (= 'cond op)                       (into #{} (mapcat tail-topics) (take-nth 2 (drop 2 form)))
      :else (throw (ex-info (str "Cannot tell which topics this form returns: " (pr-str form))
                            {:form form})))))

(defn- fn-topics
  "The topics that the topic fn `sym`, named in the audit spec in `file`, returns."
  [source-dirs file sym]
  (let [ns-sym (or (resolve-ns file sym)
                   (throw (ex-info (str "Topic fn " sym " is not namespace-qualified")
                                   {:source (str (:path file)) :fn sym})))
        base   (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))
        path   (or (first (for [dir source-dirs, ext [".clj" ".cljc"]
                                :let  [f (fs/path dir (str base ext))]
                                :when (fs/exists? f)]
                            f))
                   (throw (ex-info (str "No source file for namespace " ns-sym) {:ns ns-sym})))
        defn   (or (first (filter #(and (seq? %)
                                        ('#{defn defn- mu/defn mu/defn-} (first %))
                                        (= (name sym) (str (second %))))
                                  (:forms (parse-file path))))
                   (throw (ex-info (str "No defn of topic fn " sym " in " path) {:fn sym})))]
    (tail-topics (last defn))))

(defn- default-topics?
  "True when the audit spec `spec` records writes under the names of the model's own events: it
   has neither `:topics` nor `:parent`. `contains?`, because `:topics {}` records nothing."
  [spec]
  (not (or (:parent spec) (contains? spec :topics))))

(defn- default-spec-topics
  "The topics of `model`, whose spec has no `:topics`: the names of the events with its prefix
   in [[default-topic-prefixes]], each checked against `events`, the event names in the code."
  [events model]
  (let [prefix (or (get default-topic-prefixes model)
                   (throw (ex-info (str "Audit spec of " model " has no :topics. Add the prefix of its"
                                        " lifecycle events to default-topic-prefixes.")
                                   {:model model})))]
    (for [op ["create" "update" "delete"]
          :let [topic (str prefix "-" op)]]
      (if (contains? events topic)
        topic
        (throw (ex-info (str "No :event/" topic " in source for " model)
                        {:model model :topic topic}))))))

(defn- spec-topics
  "The topics that the audit spec of one model records: its `:topics` (keywords, or what its
   topic fns return) or the default event names, and the topics of its `:moments`. A child
   (`:parent`) records its writes under its parent's topics, but its moments are its own."
  [source-dirs events {:keys [model spec file]}]
  (concat
   (cond
     (default-topics? spec)    (default-spec-topics events model)
     (:parent spec)            nil
     :else                     (for [v     (vals (:topics spec))
                                     topic (cond
                                             (keyword? v) [v]
                                             (symbol? v)  (fn-topics source-dirs file v)
                                             :else (throw (ex-info (str "Unsupported :topics value in spec of " model)
                                                                   {:model model :value v})))]
                                 (name topic)))
   (map (comp name :topic) (:moments spec))))

(defn- check-prefixed-events!
  "Throws when `events` has an event with a prefix from [[default-topic-prefixes]] that is not
   in `topics` or [[unaudited-events]]."
  [events topics]
  (let [known   (into (set topics) unaudited-events)
        unknown (sort (for [event  events
                            :when  (not (known event))
                            :when  (some #(str/starts-with? event (str % "-")) (vals default-topic-prefixes))]
                        event))]
    (when (seq unknown)
      (throw (ex-info (str "Events with the prefix of a model without :topics, not known to the audit"
                           " log topics: " (str/join ", " unknown) ". If the audit log records one,"
                           " derive it; if not, add it to unaudited-events.")
                      {:events (vec unknown)})))))

(defn- audit-log-topics
  "Combine the topics of events derived in the audit-log event file with those of the audit
   specs of models, then apply the v_audit_log SQL view's rename and exclusion rules so the list
   matches what users see in the analytics model."
  [{:keys [audit-log-events source-dirs]}]
  (let [files  (for [dir  source-dirs
                     path (fs/glob dir "**.{clj,cljc}")
                     :let [text (slurp (str path))]
                     ;; For speed: only a file that names an event, or a namespace of the audit
                     ;; spec, can hold an event or a spec.
                     :when (or (str/includes? text ":event/")
                               (some #(str/includes? text (str %)) audit-spec-namespaces))]
                 (parse-file path))
        events (set (for [file files, form (all-forms file)
                          :when (and (keyword? form) (= "event" (namespace form)))]
                      (name form)))
        specs  (audit-specs files)
        used   (set (for [{:keys [model spec]} specs
                          :when (default-topics? spec)]
                      model))
        stale  (remove used (keys default-topic-prefixes))
        topics (concat (derived-event-topics audit-log-events)
                       (sorted-values "audit spec topics" (mapcat #(spec-topics source-dirs events %) specs)))]
    (when (seq stale)
      (throw (ex-info (str "default-topic-prefixes names models without an audit spec that uses it: "
                           (str/join ", " stale))
                      {:models (vec stale)})))
    (check-prefixed-events! events topics)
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
