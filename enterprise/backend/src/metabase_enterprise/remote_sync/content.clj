(ns metabase-enterprise.remote-sync.content
  "The synced content of the app DB and of a git tree, each as a map from the `[model ref]` key of an entity to its
  document: `{:path :entity :yaml :resources}`, the path of its YAML file, the entity, the content of its YAML file,
  and the content of its resource files by their path relative to it; a document of a tree also has the `:blob-id`
  of its YAML file and the `:resource-ids` of its resource files."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- child-models
  "The models whose entities export nested in the entities of another model."
  []
  (into #{}
        (mapcat #(vals (:children (serialization/spec-of %))))
        (remote-sync/synced-models)))

(defn exported-models
  "The models whose rows export to files of their own."
  []
  (let [children (child-models)]
    (filterv #(not (children %)) (remote-sync/synced-models))))

(defn- directory
  "The directory of `path`, with its trailing slash."
  [^String path]
  (subs path 0 (inc (or (str/last-index-of path "/") -1))))

(defn- resource-file-path
  "The path of the file of the resource `resource` of the entity whose YAML file is at `path`."
  [path resource]
  (str (directory path) (str/join "/" (serialization/resource-path-segments resource))))

(defn- document
  "The document of `entity`, whose YAML file is at `path`."
  [path entity]
  {:path      path
   :entity    entity
   :yaml      (ee.serialization/entity-yaml entity)
   :resources (or (:serdes/resources entity) {})})

(defn same?
  "Whether documents `a` and `b`, either nil when absent, have the same content, wherever their files are."
  [a b]
  (= (some-> a (select-keys [:yaml :resources]))
     (some-> b (select-keys [:yaml :resources]))))

(defn same-documents?
  "Whether `a` and `b`, maps from key to document, have the same entities with the same content."
  [a b]
  (and (= (set (keys a)) (set (keys b)))
       (every? #(same? (get a %) (get b %)) (keys a))))

(defn files
  "The content of the files of `doc` by their path."
  [{:keys [path yaml resources]}]
  (into {path yaml}
        (map (fn [[resource content]] [(resource-file-path path resource) content]))
        resources))

(defn- exported
  "The `[row entity]` of each of the synced rows of `model`."
  [model]
  (into []
        (comp (partition-all serialization/batch-size)
              (mapcat (fn [rows]
                        (map (fn [row entity]
                               (when (instance? Exception entity)
                                 (throw entity))
                               [row entity])
                             rows
                             (serialization/export-batch model rows)))))
        (remote-sync.db/synced-rows model)))

(defn local-documents
  "The documents of the synced rows, each with the `:row` `[model pk]` it is exported from."
  []
  (let [namer (ee.serialization/file-namer)]
    (serialization/with-export-transaction
      (into {}
            (mapcat (fn [model]
                      (let [pk      (first (t2/primary-keys model))
                            pairs   (exported model)
                            paths   (ee.serialization/entity-file-paths namer (mapv second pairs))]
                        (map (fn [[row entity] path]
                               [(serialization/key-of entity)
                                (assoc (document path entity) :row [model (get row pk)])])
                             pairs
                             paths))))
            (exported-models)))))

(defn- parse-entity
  "The entity of the YAML file content `yaml-content`, without its resources."
  [yaml-content]
  (-> yaml-content
      (yaml/parse-string {:key-fn ee.serialization/parse-key})
      ee.serialization/read-timestamps
      serialization/restore-identity))

(defn- read-documents
  "The documents of the entity YAML files at `paths` of the tree whose file ids are `ids`, read from `repo`."
  [repo ids paths]
  (let [yamls    (protocol/read-blobs repo (mapv ids paths))
        docs     (mapv (fn [path]
                         (let [yaml-content (get yamls (get ids path))
                               entity       (parse-entity yaml-content)]
                           {:path         path
                            :entity       entity
                            :yaml         yaml-content
                            :blob-id      (get ids path)
                            :resource-ids (:serdes/resources
                                           (ee.serialization/read-resources entity #(get ids (resource-file-path path %)))
                                           {})}))
                       paths)
        contents (protocol/read-blobs repo (into [] (comp (mapcat (comp vals :resource-ids)) (remove nil?)) docs))]
    (mapv (fn [{:keys [entity resource-ids] :as doc}]
            (let [entity (ee.serialization/read-resources entity #(some->> (get resource-ids %) (get contents)))]
              (assoc doc :entity entity :resources (or (:serdes/resources entity) {}))))
          docs)))

(defn- reused-document
  "The document of `known`, a map from the id of the YAML file of a document to the document, whose YAML file has the
  id that `ids` gives `path`, and whose resource files have the ids that `ids` gives their paths beside `path`, moved
  to `path`, or nil."
  [known ids path]
  (when-let [doc (get known (get ids path))]
    (when (every? (fn [[resource id]] (= id (get ids (resource-file-path path resource))))
                  (:resource-ids doc))
      (assoc doc :path path))))

(defn tree-documents
  "The documents of the entity YAML files of the tree of `version` of `repo`, a [[protocol/Repository]], in tree order,
  reusing a document of the tree documents `known` whose YAML file and resource files have the same ids; none for a
  nil `version`."
  ([repo version]
   (tree-documents repo version {}))
  ([repo version known]
   (if version
     (let [exported? (set (exported-models))
           ids       (protocol/file-ids repo version)
           by-id     (into {} (map (juxt :blob-id identity)) (vals known))
           paths     (filterv ee.serialization/entity-file-path? (keys ids))
           reused    (into {} (keep #(some->> (reused-document by-id ids %) (vector %))) paths)
           fresh     (into {} (map (juxt :path identity)) (read-documents repo ids (filterv (complement reused) paths)))]
       (into {}
             (comp (map #(or (reused %) (fresh %)))
                   (map (juxt (comp serialization/key-of :entity) identity))
                   (filter (comp exported? ffirst)))
             paths))
     {})))
