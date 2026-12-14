(ns metabase.serialization.files
  "The files of an export: the YAML of an entity, its parsing back into an entity, the names and paths of the files of
  entities and their resources, and which paths name entity files."
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase.lib.core :as lib]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.storage :as serialization.storage]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.malli :as mu]
   [metabase.util.string :as u.str]
   [metabase.util.yaml :as yaml])
  (:import
   (java.io InputStream)
   (java.nio.charset StandardCharsets)
   (org.eclipse.jgit.lib Constants ObjectInserter$Formatter)))

(set! *warn-on-reflection* true)

(def ^:private serialization-order
  "The order of the keys of each entity map, by its path from the model, from `serialization-order.edn`."
  (delay (-> (edn/read-string (slurp (io/resource "serialization-order.edn")))
             (update-vals (fn [order]
                            (into {} (map vector order (range))))))))

(defn- serialization-sorted-map*
  "An empty map sorting the keys of the entity map at `order-key` that [[serialization-order]] knows in its order, then
  the others alphabetically."
  [order-key]
  (if-let [order (or (get @serialization-order order-key)
                     (get @serialization-order (last order-key)))]
    (let [getter #(if (contains? order %)
                    [0 (get order %)]
                    [1 %])]
      (sorted-map-by (fn [k1 k2]
                       (compare (getter k1) (getter k2)))))
    (sorted-map)))

(def serialization-sorted-map
  "The memoized [[serialization-sorted-map*]], whose cache the memoize monitor measures."
  (memoize/memo serialization-sorted-map*))

(defn serialization-deep-sort
  "The map `m` with every nested map sorted by [[serialization-sorted-map]], the same for the same content."
  ([m]
   (let [model (-> (:serdes/meta m) last :model)]
     (serialization-deep-sort m [(keyword model)])))
  ([m path]
   (cond
     (map? m)  (into (serialization-sorted-map path)
                     (for [[k v] m]
                       [k (serialization-deep-sort v (conj path k))]))
     (sequential? m) (mapv #(serialization-deep-sort % path) m)
     :else                  m)))

(defn yaml-content
  "The YAML of `obj`, with its maps sorted by [[serialization-deep-sort]]."
  [obj]
  (yaml/generate-string (serialization-deep-sort obj)
                        {:dumper-options {:flow-style :block :split-lines false}}))

(def ^:private max-label-length 100)

(def ^:private max-label-bytes
  "The most bytes of a label in a file name, below the 255 bytes a file name takes in ext4."
  200)

(defn slugify-name
  "Slugify a name for use as a file or directory name: lowercase, replace special chars with underscores,
  preserve dots and unicode, escape slashes. Truncated for filesystem safety."
  [^String s]
  (when (seq s)
    (-> s
        u/lower-case-en
        (str/replace "\\" "__BACKSLASH__")
        (str/replace "/"  "__SLASH__")
        (str/replace #"[^\p{L}\p{N}_.]" "_")
        (u.str/limit-bytes max-label-bytes)
        (u.str/limit-chars max-label-length))))

(defn- name-generator!
  [unique-name-fns resolved]
  (or (get @unique-name-fns resolved)
      (let [g (lib/non-truncating-unique-name-generator)]
        (swap! unique-name-fns assoc resolved g)
        g)))

(defn- resolve-path
  "Given a storage path (vector of `{:label ... :key ... :style ... :suffix ...}` maps), resolves to a vector of
  strings with deduplication per folder; a `:suffix` is appended after the label is slugified and truncated."
  [unique-name-fns path]
  (loop [remaining    path
         resolved     []]
    (if (empty? remaining)
      resolved
      (let [{:keys [label key style suffix] :or {style :name}} (first remaining)
            slug (str (case style
                        :name (slugify-name label)
                        :slug label)
                      suffix)
            unique-name ((name-generator! unique-name-fns resolved) key slug)]
        (recur (rest remaining)
               (conj resolved unique-name))))))

(defn file-namer
  "A new namer of exported files: the state that keeps the names of the files an export writes to one folder
  unique, for [[resolve-storage-paths]]."
  []
  (atom {}))

(mu/defn reserve-file-paths! :- :nil
  "Keeps `namer` (see [[file-namer]]) from giving any other entity the YAML file paths of `paths`, a map from each path
  to the entity id of the entity it holds, or nil. A path given with an entity id stays open to the folder of that
  entity with the same name."
  [namer :- [:fn #(instance? clojure.lang.Atom %)]
   paths :- [:map-of :string [:maybe :string]]]
  (doseq [[path entity-id] paths
          :let [segments (str/split path #"/")]]
    ((name-generator! namer (vec (butlast segments)))
     (or entity-id [::reserved path])
     (str/replace (last segments) #"\.yaml$" ""))))

(defn resolve-storage-paths
  "The resolved (slugified, deduplicated) storage path of each of `entities`, as a vector of strings whose last element
  is the file name without extension, with the names `namer` (see [[file-namer]]) has given out."
  [namer entities]
  (mapv #(resolve-path namer %) (serialization.storage/batch-storage-paths entities)))

(defn yaml-file-path
  "The `/`-separated path of the YAML file at the `resolved` storage path."
  [resolved]
  (str/join "/" (concat (drop-last resolved) [(str (last resolved) ".yaml")])))

(defn entity-file-paths
  "The path, relative to the export root, of the YAML file each of `entities` serializes to, with the names `namer`
  (see [[file-namer]]) has given out."
  [namer entities]
  (mapv yaml-file-path (resolve-storage-paths namer entities)))

(defn without-resources
  "The `entity` as written to its YAML file: [[serialization.storage/storable]], without its `:serdes/resources`."
  [entity]
  (serialization.storage/storable (dissoc entity :serdes/resources)))

(defn entity-yaml
  "The text of the YAML file the extracted `entity` serializes to."
  [entity]
  (yaml-content (without-resources entity)))

(defn resource-files
  "Each of `entity`'s `:serdes/resources` as `[path-segments content]`, next to its YAML file at `resolved`."
  [resolved entity]
  (for [[path content] (sort-by key (:serdes/resources entity))]
    [(into (vec (drop-last resolved)) (serialization.storage/resource-path-segments path)) content]))

(defn- read-timestamps
  "The parsed `entity` with its `:last_analyzed` and `*_at` values parsed as timestamps."
  [entity]
  (->> (keys entity)
       (filter #(or (#{:last_analyzed} %)
                    (.endsWith (name %) "_at")))
       (reduce #(update %1 %2 u.date/parse) entity)))

(defn- parse-key
  "Convert suitable string keys to clojure keywords, ignoring keys with whitespace, etc."
  [{k :key}]
  (if (and (string? k)
           (re-matches #"^[0-9a-zA-Z_\./\-]+$" k))
    (keyword k)
    k))

(defn- check-resource-path!
  "Throws unless `path` is a relative path that stays inside its entity's directory."
  [path]
  (when-not (serialization.storage/resource-path? path)
    (throw (ex-info (format "Invalid resource file path: %s" path) {:path path}))))

(defn parse-entity-yaml
  "The entity of the content `yaml` of its YAML file, without its resources: the inverse of [[entity-yaml]]."
  [yaml]
  (-> yaml
      (yaml/parse-string {:key-fn parse-key})
      read-timestamps
      serialization.entity/restore-identity))

(defn read-resources
  "The ingested `entity` with each of its [[serialization.storage/resource-paths]] read by `read-fn` into `:serdes/resources`."
  [entity read-fn]
  (if-let [paths (seq (serialization.storage/resource-paths entity))]
    (assoc entity :serdes/resources (into {}
                                          (map (fn [path]
                                                 (check-resource-path! path)
                                                 [path (read-fn path)]))
                                          paths))
    entity))

(def legal-top-level-paths
  "The top-level directories of an export, with `python-libraries` for the exports from before `python_libraries`."
  #{"actions" "channels" "collections" "custom_viz_plugins" "data_apps" "data_test_fixtures" "databases" "embedding_themes" "glossary" "metabots" "python_libraries" "python-libraries" "osi_ai_context" "snippets" "test_suites" "transforms"})

(def ^:private shared-top-level-paths
  "The [[legal-top-level-paths]] whose directories also hold files serialization does not own, such as a data app's
  or a custom viz plugin's source code, to the name of the entity files in them."
  {"data_apps"          "data_app.yaml"
   "custom_viz_plugins" "custom_viz_plugin.yaml"})

(defn entity-file-path?
  "Whether the `/`-separated relative `path` names an entity YAML file: a `.yaml` file that isn't a dotfile under one
  of the [[legal-top-level-paths]], with the entity file name of its directory when that is one of the
  [[shared-top-level-paths]]."
  [^String path]
  (let [top       (first (str/split path #"/" 2))
        file-name (subs path (inc (or (str/last-index-of path "/") -1)))]
    (boolean (and (str/includes? path "/")
                  (str/ends-with? file-name ".yaml")
                  (not (str/starts-with? file-name "."))
                  (contains? legal-top-level-paths top)
                  (if-let [entity-file-name (get shared-top-level-paths top)]
                    (= entity-file-name file-name)
                    true)))))

(defn blob-id
  "The id git gives a file with the content `content`, a string or bytes, or with the `size` bytes of the stream `in`."
  ([content]
   (.name (.idFor (ObjectInserter$Formatter.) Constants/OBJ_BLOB
                  ^bytes (if (string? content) (.getBytes ^String content StandardCharsets/UTF_8) content))))
  ([^InputStream in size]
   (.name (.idFor (ObjectInserter$Formatter.) Constants/OBJ_BLOB (long size) in))))
