(ns metabase.app-db.liquibase-yaml-cache
  "Test-only caching Liquibase YAML changelog parser.

  Migration and app-DB tests parse the same classpath Liquibase YAML files dozens of times per JVM. Caching the raw
  SnakeYAML map and deep-copying it before Liquibase's parameter substitution avoids repeated YAML parsing while
  keeping every parse isolated. The raw map is reused only while the resource contents match."
  (:import
   (java.io ByteArrayInputStream)
   (java.lang.reflect Constructor)
   (java.util ArrayList Arrays LinkedHashMap List Map Map$Entry)
   (java.util.concurrent ConcurrentHashMap)
   (liquibase ContextExpression Labels)
   (liquibase.changelog ChangeLogParameters DatabaseChangeLog)
   (liquibase.exception ChangeLogParseException)
   (liquibase.parser ChangeLogParserFactory)
   (liquibase.parser.core ParsedNode)
   (liquibase.parser.core.yaml YamlChangeLogParser YamlParser)
   (liquibase.resource ClassLoaderResourceAccessor ResourceAccessor)
   (org.yaml.snakeyaml LoaderOptions Yaml)
   (org.yaml.snakeyaml.constructor BaseConstructor)))

(set! *warn-on-reflection* true)

(defonce ^:private raw-yaml-cache (ConcurrentHashMap.))

(defn bypass-cache?
  "When true, delegate directly to Liquibase's stock YamlChangeLogParser so tests can cover the unmodified parse path."
  []
  false)

(defonce ^:private custom-safe-constructor-ctor
  (delay
    (let [cls  (Class/forName "liquibase.parser.core.yaml.YamlChangeLogParser$CustomSafeConstructor")
          ctor (.getDeclaredConstructor cls (into-array Class [LoaderOptions]))]
      (.setAccessible ctor true)
      ctor)))

(defn- deep-copy-yaml [x]
  (cond
    (instance? Map x)
    (let [^Map m x
          copy   (LinkedHashMap. (.size m))]
      (doseq [^Map$Entry entry (.entrySet m)]
        (.put copy (.getKey entry) (deep-copy-yaml (.getValue entry))))
      copy)

    (instance? List x)
    (let [^List l x
          copy    (ArrayList. (.size l))]
      (doseq [item l]
        (.add copy (deep-copy-yaml item)))
      copy)

    :else
    x))

(defn- cached-raw-yaml-map [^String path normalized ^ResourceAccessor resource-accessor]
  (let [resource (.get resource-accessor path)]
    (when-not (.exists resource)
      (throw (ChangeLogParseException. (str path " does not exist"))))
    ;; A changelog can change at the same classpath path between test runs in a REPL.
    (let [content (with-open [in (.openInputStream resource)]
                    (.readAllBytes in))
          [^bytes cached-content cached-yaml] (.get ^ConcurrentHashMap raw-yaml-cache normalized)]
      (if (Arrays/equals ^bytes content cached-content)
        cached-yaml
        (let [^Constructor ctor  @custom-safe-constructor-ctor
              ^BaseConstructor c (.newInstance ctor (object-array [(YamlParser/createLoaderOptions)]))
              parsed             (.load (Yaml. c) (ByteArrayInputStream. content))]
          (when (instance? Map parsed)
            (.put ^ConcurrentHashMap raw-yaml-cache normalized [content parsed]))
          parsed)))))

(defonce ^:private installed? (atom false))

(defn install!
  "Register a caching [[YamlChangeLogParser]] with Liquibase's [[ChangeLogParserFactory]] once per JVM."
  []
  (when (compare-and-set! installed? false true)
    (.register
     (ChangeLogParserFactory/getInstance)
     (proxy [YamlChangeLogParser] []
       (getPriority []
         (+ 10 (proxy-super getPriority)))
       (parse [^String physical-location ^ChangeLogParameters params ^ResourceAccessor resource-accessor]
         (if (or (bypass-cache?)
                 (not (instance? ClassLoaderResourceAccessor resource-accessor)))
           (proxy-super parse physical-location params resource-accessor)
           (let [normalized (DatabaseChangeLog/normalizePath physical-location)
                 raw        (cached-raw-yaml-map physical-location normalized resource-accessor)]
             (cond
               (or (nil? raw) (not (instance? Map raw)) (.isEmpty ^Map raw))
               (throw (ChangeLogParseException. (str "Empty file " physical-location)))

               (some (fn [entry]
                       (and (instance? Map entry)
                            (let [prop (.get ^Map entry "property")]
                              (and (instance? Map prop) (.containsKey ^Map prop "file")))))
                     (let [entries (.get ^Map raw "databaseChangeLog")]
                       (when (instance? List entries) entries)))
               (proxy-super parse physical-location params resource-accessor)

               :else
               (try
                 (let [^Map parsed-map (deep-copy-yaml raw)
                       change-log      (DatabaseChangeLog. normalized)]
                   (when-not (.containsKey parsed-map "databaseChangeLog")
                     (throw (ChangeLogParseException. "Could not find databaseChangeLog node")))
                   (let [entries (.get parsed-map "databaseChangeLog")]
                     (cond
                       (nil? entries)
                       (do
                         (.setChangeLogParameters change-log params)
                         change-log)

                       (not (instance? List entries))
                       (throw (ChangeLogParseException.
                               "databaseChangeLog does not contain a list of entries. Each changeSet must begin ' - changeSet:'"))

                       :else
                       (do
                         (doseq [entry ^List entries]
                           (when (instance? Map entry)
                             (when-let [^Map prop (.get ^Map entry "property")]
                               (when (.containsKey prop "name")
                                 (let [global-val (.get prop "global")
                                       global?    (if (nil? global-val) true (boolean global-val))]
                                   (.set params
                                         ^String (.get prop "name")
                                         (.get prop "value")
                                         (ContextExpression. ^String (.get prop "context"))
                                         (Labels. ^String (.get prop "labels"))
                                         ^String (.get prop "dbms")
                                         global?
                                         change-log))))))
                         (proxy-super replaceParameters parsed-map params change-log)
                         (.setChangeLogParameters change-log params)
                         (let [root (doto (ParsedNode. nil "databaseChangeLog")
                                      (.setValue entries))]
                           (.load change-log root resource-accessor))
                         change-log))))
                 (catch ChangeLogParseException e
                   (throw e))
                 (catch Exception e
                   (throw (ChangeLogParseException.
                           (str "Error parsing " physical-location " : " (.getMessage e))
                           e))))))))))))
