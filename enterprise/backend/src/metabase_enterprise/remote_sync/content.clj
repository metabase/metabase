(ns metabase-enterprise.remote-sync.content
  "The synced content of the app DB and of a git tree, each as a map from the `[model ref]` key of an entity to its
  document: `{:yaml :resources :blob-id :resource-ids :entity :path}`, the content of its YAML file, the content of its
  resource files by their path relative to it, the git ids of both, the entity, which [[entity]] reads since a
  document of the app DB parses it only when it is read, and the path of its YAML file, which a document of the app DB
  has only after [[with-paths]]. A document of the app DB also has the `:row` `[model pk]` it is exported from, and a
  document of a tree whose files have the ids of a known document is that document, so its YAML is not parsed."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.dependencies.serialized-entities :as serialized-entities]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- directory
  "The directory of `path`, with its trailing slash."
  [^String path]
  (subs path 0 (inc (or (str/last-index-of path "/") -1))))

(defn- resource-file-path
  "The path of the file of the resource `resource` of the entity whose YAML file is at `path`."
  [path resource]
  (str (directory path) (str/join "/" (serialization/resource-path-segments resource))))

(defn entity
  "The entity of the document `doc`, parsing its YAML the first time it is read."
  [doc]
  (force (:entity doc)))

(defn- document
  "The document of the entity `entity`, or the delay of it, whose YAML file holds `yaml` with the git id `blob-id`, and
  whose resource files hold `resources`."
  [entity yaml blob-id resources]
  {:entity       entity
   :yaml         yaml
   :blob-id      blob-id
   :resources    resources
   :resource-ids (update-vals resources serialization/blob-id)})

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
  "The entity of each of `rows` of `model`, exported in batches."
  [model rows]
  (into []
        (comp (partition-all serialization/batch-size)
              (mapcat #(serialization/export-batch model %))
              (map (fn [entity]
                     (when (instance? Exception entity)
                       (throw entity))
                     entity)))
        rows))

(defn- parse-entity
  "The entity of the YAML file content `yaml-content`, without its resources."
  [yaml-content]
  (-> yaml-content
      (yaml/parse-string {:key-fn serialization/parse-key})
      serialization/read-timestamps
      serialization/restore-identity))

(defn- synced-documents
  "The `[key document]` of each of the synced rows of `model`, keyed by their identity columns, from the YAML the
  serialized entity job exported, which is parsed only when its entity is read, and exported here when it is not
  current."
  [model]
  (let [pk       (first (t2/primary-keys model))
        rows     (remote-sync.db/synced-identity-rows model)
        pks      (mapv #(get % pk) rows)
        cached   (serialized-entities/serialized-entities model)
        missing  (filterv (complement cached) pks)
        exported (zipmap missing (exported model (remote-sync.db/rows-by-pks model missing)))]
    (mapv (fn [k pk]
            [k (assoc (if-let [{:keys [yaml resources blob-id]} (cached pk)]
                        (document (delay (cond-> (parse-entity yaml) (seq resources) (assoc :serdes/resources resources)))
                                  yaml blob-id resources)
                        (let [entity (exported pk)
                              yaml   (serialization/entity-yaml entity)]
                          (document entity yaml (serialization/blob-id yaml) (or (:serdes/resources entity) {}))))
                      :row [model pk])])
          (serialization/row-keys model rows)
          pks)))

(defn local-documents
  "The documents of the synced rows, without the paths of their files (see [[with-paths]])."
  []
  (serialized-entities/drain!)
  (serialization/with-export-transaction
    (into {} (mapcat synced-documents) (remote-sync/exported-models))))

(defn with-paths
  "The documents of the app DB `docs` with the paths of their YAML files, named as an export of all of them names them."
  [docs]
  (let [namer    (serialization/file-namer)
        by-model (group-by (comp first :row val) docs)]
    (serialization/with-export-transaction
      (into {}
            (mapcat (fn [model]
                      (let [model-docs (sort-by (comp second :row val) (by-model model))
                            paths      (serialization/entity-file-paths namer (mapv (comp entity val) model-docs))]
                        (map (fn [[k doc] path] [k (assoc doc :path path)]) model-docs paths))))
            (remote-sync/exported-models)))))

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
                                           (serialization/read-resources entity #(get ids (resource-file-path path %)))
                                           {})}))
                       paths)
        contents (protocol/read-blobs repo (into [] (comp (mapcat (comp vals :resource-ids)) (remove nil?)) docs))]
    (mapv (fn [{:keys [entity resource-ids] :as doc}]
            (let [entity (serialization/read-resources entity #(some->> (get resource-ids %) (get contents)))]
              (assoc doc :entity entity :resources (or (:serdes/resources entity) {}))))
          docs)))

(defn- reused-document
  "The `[key document]` of `known`, a map from the id of the YAML file of a document to its `[key document]`, whose
  YAML file has the id that `ids` gives `path`, and whose resource files have the ids that `ids` gives their paths
  beside `path`, moved to `path` as a document of the tree, or nil."
  [known ids path]
  (when-let [[k doc] (get known (get ids path))]
    (when (every? (fn [[resource id]] (= id (get ids (resource-file-path path resource))))
                  (:resource-ids doc))
      [k (-> doc (assoc :path path) (dissoc :row))])))

(defn tree-documents
  "The documents of the entity YAML files of the tree of `version` of `repo`, a [[protocol/Repository]], reusing a
  document of `known`, documents of a tree or of the app DB, whose YAML file and resource files have the same ids, and
  reading and parsing only the other files; none for a nil `version`."
  ([repo version]
   (tree-documents repo version {}))
  ([repo version known]
   (if version
     (let [exported? (set (remote-sync/exported-models))
           ids       (protocol/file-ids repo version)
           by-id     (into {} (map (fn [[k doc]] [(:blob-id doc) [k doc]])) known)
           paths     (filterv serialization/entity-file-path? (keys ids))
           reused    (into {} (keep #(some->> (reused-document by-id ids %) (vector %))) paths)
           fresh     (into {} (map (juxt :path identity)) (read-documents repo ids (filterv (complement reused) paths)))]
       (into {}
             (comp (map #(or (reused %) (let [doc (fresh %)] [(serialization/key-of (:entity doc)) doc])))
                   (filter (comp exported? ffirst)))
             paths))
     {})))
