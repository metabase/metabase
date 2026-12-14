(ns metabase-enterprise.remote-sync.content
  "The synced content of the app DB and of a git tree, each as a map from the `[model ref]` key of an entity to its
  document: `{:blob-id :resource-blob-ids}`, the git blob ids of its YAML file and of its resource files by path relative
  to it, nil for each one its YAML names but that is missing, which tell whether two documents have the same content,
  and `:yaml`, `:resources` and `:entity`, the content of those files and the entity, which a document of a tree read
  from its files has and [[load-documents]] gives the others. A document of the app DB also has the `:row` `[model pk]`
  it is exported from, and a document of a tree, or one of the app DB after [[assoc-paths]], the `:path` of its YAML
  file."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.dependencies.remote-sync-object :as deps.remote-sync-object]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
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
  "The `[key document]` of each of the synced rows of `model`, keyed by their identity columns, with the blob ids
  [[deps.remote-sync-object/remote-sync-objects]] gives them."
  [model]
  (let [pk   (first (t2/primary-keys model))
        rows (deps.remote-sync-object/remote-sync-objects model (serialization/identity-columns model))]
    (mapv (fn [k {:keys [row] :as doc}]
            [k (assoc doc :row [model (get row pk)])])
          (serialization/row-keys model (mapv :row rows))
          rows)))

(defn local-documents
  "The documents of the synced rows, unloaded and without the paths of their files (see [[assoc-paths]])."
  []
  (task.remote-sync-object/drain!)
  (serialization/with-export-transaction
    (into {} (mapcat synced-documents) (remote-sync/exported-models))))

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

(defn- name-files
  "The path of the YAML file of each of `entries`, `{:id :key :entity}` maps, by `:id`, named by a new namer that first
  reserves the paths `taken` (see [[serialization/reserve-file-paths!]]), a model at a time, and in a model by key."
  [entries taken]
  (let [namer    (doto (serialization/file-namer) (serialization/reserve-file-paths! taken))
        by-model (group-by (comp first :key) entries)]
    (into {}
          (mapcat (fn [model]
                    (let [sorted (sort-by (comp str :key) (by-model model))]
                      (map (fn [entry path] [(:id entry) path])
                           sorted
                           (serialization/entity-file-paths namer (mapv :entity sorted))))))
          (remote-sync/exported-models))))

(defn- taken-paths
  "The map from the path of each of the `skipped` files to the entity id of its entity."
  [skipped]
  (into {} (map (fn [{:keys [path entity]}] [path (:entity_id entity)])) skipped))

(defn- paths-with-skipped
  "The paths [[name-files]] gives the `entries` when it names them with the `skipped` files whose models this instance
  knows, or nil when it gives one of those files another path, or an entry the path of a skipped file."
  [entries skipped]
  (let [held  (into [] (keep-indexed (fn [i file] (when (:key file) (assoc file :id [::skipped i])))) skipped)
        paths (name-files (into entries held) (taken-paths (remove :key skipped)))]
    (when (and (every? #(= (:path %) (get paths (:id %))) held)
               (not-any? (comp (set (map :path skipped)) paths :id) entries))
      paths)))

(defn assoc-paths
  "The loaded documents of the app DB `docs` with the paths of their YAML files, named as an export of all of them and
  of the entities of the `skipped` files (see [[tree-documents]]) names them, so that same-named entities get the same
  file names on every instance. None gets the path of a skipped file."
  [docs skipped]
  (let [entries (mapv (fn [[k doc]] {:id k :key k :entity (entity doc)}) docs)
        paths   (serialization/with-export-transaction
                  (or (try
                        (paths-with-skipped entries skipped)
                        (catch Exception e
                          (log/warn e "Naming the files around the skipped files, which this Metabase cannot name")
                          nil))
                      (name-files entries (taken-paths skipped))))]
    (into {} (keep (fn [[k doc]] (some->> (get paths k) (assoc doc :path) (vector k)))) docs)))

(defn- read-entity
  [path yaml]
  (try
    (let [entity (serialization/parse-entity-yaml yaml)]
      [entity (serialization/too-new? entity)])
    (catch Exception e
      (throw (ex-info (tru "Failed to read {0}: {1}" path (ex-message e)) {:path path} e)))))

(defn- skipped-key
  [entity]
  (when (serialization/spec (serialization/model-of entity))
    (serialization/key-of entity)))

(defn- skipped-resource-paths
  "The paths of the resource files of the too-new `entity` of the file at `path` that the tree whose file ids are `ids`
  holds; none when this instance cannot read them."
  [ids path entity]
  (try
    (into []
          (comp (map #(resource-file-path path (key %))) (filter ids))
          (:serdes/resources (serialization/read-resources entity (constantly nil))))
    (catch Exception e
      (log/warnf e "Cannot read the resource paths of %s" (pr-str path))
      [])))

(defn- skipped-file
  [ids path entity]
  {:path           path
   :key            (skipped-key entity)
   :entity         entity
   :resource-paths (skipped-resource-paths ids path entity)})

(defn- readable-documents
  "The loaded `[key document]` of each `[path entity]` of `files`, files of the tree whose file ids are `ids` and whose
  YAML by id is `yamls`, reading their resource files from `repo`."
  [repo ids yamls files]
  (let [resource-ids (mapv (fn [[path entity]]
                             (let [resource-id #(get ids (resource-file-path path %))]
                               (:serdes/resources (serialization/read-resources entity resource-id) {})))
                           files)
        contents     (protocol/read-blobs repo (into [] (comp (mapcat vals) (remove nil?)) resource-ids))]
    (mapv (fn [[path entity] resource-blob-ids]
            (let [entity (serialization/read-resources entity #(some->> (get resource-blob-ids %) (get contents)))]
              [(serialization/key-of entity)
               {:path              path
                :blob-id           (get ids path)
                :resource-blob-ids resource-blob-ids
                :yaml              (get yamls (get ids path))
                :resources         (or (:serdes/resources entity) {})
                :entity            entity}]))
          files
          resource-ids)))

(defn- read-documents
  "The `:documents` and `:skipped` (see [[tree-documents]]) of the entity YAML files at `paths` of the tree whose file
  ids are `ids`, read from `repo`."
  [repo ids paths]
  (let [yamls                         (protocol/read-blobs repo (mapv ids paths))
        {readable false too-new true} (group-by #(nth % 2)
                                                (mapv #(into [%] (read-entity % (get yamls (get ids %)))) paths))]
    {:documents (readable-documents repo ids yamls readable)
     :skipped   (mapv (fn [[path entity]] (skipped-file ids path entity)) too-new)}))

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
  "Of the entity YAML files of the tree of `version` of `repo`, a [[protocol/Repository]]: `:documents`, their
  documents, reusing a document of `known`, documents of a tree or of the app DB, whose YAML file and resource files
  have the same ids, and reading and parsing only the other files; and `:skipped`, for each file whose entity is
  [[serialization/too-new?]] for this instance, a map of its `:path`, the `:key` of its entity, nil when this instance
  does not know its model, the `:entity`, and the `:resource-paths` of its resource files. Both are empty for a nil
  `version`."
  [repo version known]
  (if version
    (let [exported?              (set (remote-sync/exported-models))
          ids                    (protocol/file-ids repo version)
          by-id                  (into {} (map (fn [[k doc]] [(:blob-id doc) [k doc]])) known)
          paths                  (filterv serialization/entity-file-path? (keys ids))
          reused                 (into {} (keep #(some->> (reused-document by-id ids %) (vector %))) paths)
          {:keys [documents
                  skipped]}      (read-documents repo ids (filterv (complement reused) paths))
          fresh                  (into {} (map (juxt (comp :path second) identity)) documents)]
      {:documents (into {}
                        (comp (keep #(or (reused %) (fresh %)))
                              (filter (comp exported? ffirst)))
                        paths)
       :skipped   skipped})
    {:documents {} :skipped []}))

(defn warn-skipped!
  "Logs a warning for each of the `skipped` files (see [[tree-documents]])."
  [skipped]
  (doseq [{:keys [path entity]} skipped]
    (log/warn (serialization/too-new-message path entity))))

(mu/defn skipped-keys :- [:set :metabase.serialization.entity/key]
  "The keys of the entities whose files the `trees`, results of [[tree-documents]], skip."
  [& trees :- [:* [:map [:skipped [:sequential [:map [:key [:maybe :metabase.serialization.entity/key]]]]]]]]
  (into #{} (comp (mapcat :skipped) (keep :key)) trees))
