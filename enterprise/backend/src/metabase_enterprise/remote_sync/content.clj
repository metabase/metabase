(ns metabase-enterprise.remote-sync.content
  "The synced content of the app DB and of a git tree, each as a map from the `[model ref]` key of an entity to its
  document: `{:blob-id :resource-blob-ids}`, the git blob ids of its YAML file and of its resource files by path relative
  to it, nil for each one its YAML names but that is missing, which tell whether two documents have the same content,
  and `:yaml`, `:resources` and `:entity`, the content of those files and the entity, which a document of a tree read
  from its files has and [[load-documents]] gives the others. A document of the app DB also has the `:row` `[model pk]`
  it is exported from, and a document of a tree, or one of the app DB after [[assoc-paths]], the `:path` of its YAML
  file. A document of a tree whose entity gets values from being in the repository has the `:blob-id` and `:yaml` of the
  file that says so, so that it equals the document of the row loaded from it."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.dependencies.remote-sync-object :as deps.remote-sync-object]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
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
  "The entity of the document `doc`, nil when absent, which [[load-documents]] must have loaded."
  [doc]
  (when doc
    (or (:entity doc)
        (throw (ex-info "The document was not loaded" (select-keys doc [:row :path]))))))

(defn same?
  "Whether documents `a` and `b`, either nil when absent, have the same content, wherever their files are."
  [a b]
  (= (some-> a (select-keys [:blob-id :resource-blob-ids]))
     (some-> b (select-keys [:blob-id :resource-blob-ids]))))

(defn same-documents?
  "Whether `a` and `b`, maps from key to document, have the same entities with the same content."
  [a b]
  (and (= (set (keys a)) (set (keys b)))
       (every? #(same? (get a %) (get b %)) (keys a))))

(defn file-ids
  "The git blob ids of the files of `doc` by their path, but those of the resources it lacks."
  [{:keys [path blob-id resource-blob-ids]}]
  (into {path blob-id}
        (keep (fn [[resource id]] (when id [(resource-file-path path resource) id])))
        resource-blob-ids))

(defn files
  "The content of the files of the loaded document `doc` by their path, but those of the resources it lacks."
  [{:keys [path yaml resources]}]
  (into {path yaml}
        (keep (fn [[resource content]] (when content [(resource-file-path path resource) content])))
        resources))

(defn- synced-documents
  "The `[key document]` of each of the rows of `model` synced with `opts`, keyed by their identity columns, with the
  blob ids [[deps.remote-sync-object/remote-sync-objects]] gives them."
  [model opts]
  (let [pk   (first (t2/primary-keys model))
        rows (deps.remote-sync-object/remote-sync-objects model (serialization/identity-columns model) opts)]
    (mapv (fn [k {:keys [row] :as doc}]
            [k (assoc doc :row [model (get row pk)])])
          (serialization/row-keys model (mapv :row rows))
          rows)))

(defn local-documents
  "The documents of the synced rows, unloaded and without the paths of their files (see [[assoc-paths]])."
  []
  (task.remote-sync-object/drain!)
  (serialization/with-export-transaction
    (let [opts (deps.remote-sync-object/synced-filter-opts)]
      (into {} (mapcat #(synced-documents % opts)) (remote-sync/exported-models)))))

(defn synced-keys
  "The keys of the rows that remote sync syncs with the `::metabase.remote-sync.schema/synced-filter-opts` `opts`."
  [opts]
  (into #{} (mapcat #(serialization/row-keys % (remote-sync.db/synced-rows % opts))) (remote-sync/exported-models)))

(defn- parsed
  "The document `doc`, holding its `:yaml` and `:resources`, with its `:entity`."
  [{:keys [yaml resources] :as doc}]
  (assoc doc :entity (cond-> (serialization/parse-entity-yaml yaml)
                       (seq resources) (assoc :serdes/resources resources))))

(defn- app-db-contents
  "The `{:yaml :resources}` of the documents of the app DB `docs` by their `:row`, read from their RemoteSyncObjects
  a model at a time."
  [docs]
  (into {}
        (mapcat (fn [[model model-docs]]
                  (for [[id contents] (deps.remote-sync-object/remote-sync-object-contents
                                       model
                                       (into {} (map (fn [{[_ id] :row :as doc}]
                                                       [id (select-keys doc [:blob-id :resource-blob-ids])]))
                                             model-docs))]
                    [[model id] contents])))
        (group-by (comp first :row) docs)))

(defn- tree-contents
  "The function from each of the documents of a tree `docs` to its `{:yaml :resources}`, read from `repo` at once."
  [repo docs]
  (let [blobs (protocol/read-blobs repo (into []
                                              (comp (mapcat #(cons (:blob-id %) (vals (:resource-blob-ids %))))
                                                    (remove nil?)
                                                    (distinct))
                                              docs))]
    (fn [{:keys [blob-id resource-blob-ids]}]
      {:yaml      (get blobs blob-id)
       :resources (update-vals resource-blob-ids #(some->> % (get blobs)))})))

(defn load-documents
  "`docs` with the documents of the keys `ks` loaded: given their `:yaml`, `:resources` and `:entity`, read a model at
  a time from the RemoteSyncObjects of the rows of those of the app DB, and at once from `repo` for those of a tree."
  [repo docs ks]
  (let [pending (into [] (keep #(when-let [doc (get docs %)] (when-not (:entity doc) [% doc]))) (distinct ks))
        unread  (into [] (comp (map second) (remove :yaml)) pending)
        by-row  (app-db-contents (filter :row unread))
        by-blob (tree-contents repo (remove :row unread))]
    (into docs
          (map (fn [[k doc]]
                 [k (parsed (cond
                              (:yaml doc) doc
                              (:row doc)  (merge doc (by-row (:row doc)))
                              :else       (merge doc (by-blob doc))))]))
          pending)))

(defn assoc-paths
  "The loaded documents of the app DB `docs` with the paths of their YAML files, named as an export of all of them names
  them, a model at a time and by key, the entity id for models that have one, so that same-named entities get the
  same file names on every instance."
  [docs]
  (let [namer    (serialization/file-namer)
        by-model (group-by (comp first :row val) docs)]
    (serialization/with-export-transaction
      (into {}
            (mapcat (fn [model]
                      (let [model-docs (sort-by (comp str key) (by-model model))
                            paths      (serialization/entity-file-paths namer (mapv (comp entity val) model-docs))]
                        (map (fn [[k doc] path] [k (assoc doc :path path)]) model-docs paths))))
            (remote-sync/exported-models)))))

(defn- with-repository-entity
  "`doc`, a loaded document of a tree with the key `[model ref]`, with the values that its entity gets from being in the
  repository, and the `:blob-id` and `:yaml` of the file that has them."
  [[model _ref] {:keys [entity] :as doc}]
  (let [completed (remote-sync/repository-entity model entity)]
    (if (= entity completed)
      doc
      (let [yaml (serialization/entity-yaml completed)]
        (assoc doc :entity completed, :yaml yaml, :blob-id (serialization/blob-id yaml))))))

(defn- read-documents
  "The loaded `[key document]` of each of the entity YAML files at `paths` of the tree whose file ids are `ids`, read
  from `repo`."
  [repo ids paths]
  (let [yamls    (protocol/read-blobs repo (mapv ids paths))
        parsed   (mapv (fn [path]
                         (let [entity (serialization/parse-entity-yaml (get yamls (get ids path)))]
                           [path entity (:serdes/resources
                                         (serialization/read-resources entity #(get ids (resource-file-path path %)))
                                         {})]))
                       paths)
        contents (protocol/read-blobs repo (into [] (comp (mapcat (comp vals #(nth % 2))) (remove nil?)) parsed))]
    (mapv (fn [[path entity resource-blob-ids]]
            (let [entity (serialization/read-resources entity #(some->> (get resource-blob-ids %) (get contents)))
                  k      (serialization/key-of entity)]
              [k (with-repository-entity k {:path              path
                                            :blob-id           (get ids path)
                                            :resource-blob-ids resource-blob-ids
                                            :yaml              (get yamls (get ids path))
                                            :resources         (or (:serdes/resources entity) {})
                                            :entity            entity})]))
          parsed)))

(defn- reused-document
  "The `[key document]` of `known`, a map from the id of the YAML file of a document to its `[key document]`, whose
  YAML file has the id that `ids` gives `path`, and whose resource files have the ids that `ids` gives their paths
  beside `path`, moved to `path` as a document of the tree, or nil."
  [known ids path]
  (when-let [[k doc] (get known (get ids path))]
    (when (every? (fn [[resource id]] (= id (get ids (resource-file-path path resource))))
                  (:resource-blob-ids doc))
      [k (-> doc (assoc :path path) (dissoc :row))])))

(defn tree-documents
  "The documents of the entity YAML files of the tree of `version` of `repo`, a [[protocol/Repository]], reusing a
  document of `known`, documents of a tree or of the app DB, whose YAML file and resource files have the same ids, and
  reading and parsing only the other files; none for a nil `version`."
  [repo version known]
  (if version
    (let [exported? (set (remote-sync/exported-models))
          ids       (protocol/file-ids repo version)
          by-id     (into {} (map (fn [[k doc]] [(:blob-id doc) [k doc]])) known)
          paths     (filterv serialization/entity-file-path? (keys ids))
          reused    (into {} (keep #(some->> (reused-document by-id ids %) (vector %))) paths)
          fresh     (into {} (map (juxt (comp :path second) identity)) (read-documents repo ids (filterv (complement reused) paths)))]
      (into {}
            (comp (map #(or (reused %) (fresh %)))
                  (filter (comp exported? ffirst)))
            paths))
    {}))
