(ns metabase-enterprise.serialization.v2.ingest
  "Ingestion is the first step of an import: reading the export format (eg. a tree of YAML files) into exported
  entities, each named by its `[model ref]` key (see [[metabase.serialization.core/key-of]])."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.yaml :as yaml]
   [potemkin.types :as p])
  (:import (java.io File)))

(set! *warn-on-reflection* true)

(p/defprotocol+ Ingestable
  ;; Represents a data source for deserializing previously-exported appdb content into this Metabase instance.
  ;; This is written as a protocol since overriding it with [[reify]] is useful for testing.
  (ingest-list
    [this]
    "Return a reducible stream of the `[model ref]` keys of the entities in the dump, in no particular order. Leaves
    out the files that [[ingest-errors]] reports.")

  (ingest-many
    [this ks]
    "Given a batch of the keys [[ingest-list]] returns, read in and return their entities, nil for a missing one.")

  (ingest-errors
    [this]
    "Return a vector of exceptions that occurred during ingestion (e.g. YAML parse failures).
    Returns [] if no errors occurred.")

  (ingest-path
    [this k]
    "The `/`-separated path, relative to the root of the dump, of the entity file with the key `k`, or nil."))

(defn- ingest-file
  "The entity of the YAML file `file`, ready to be passed to the `load` step."
  [file]
  (serialization/parse-entity-yaml (slurp file)))

(defn- read-entity
  "The entity of the YAML file `file`, with its resources read from the files next to it."
  [^File file]
  (serialization/read-resources (ingest-file file)
                                (fn [path]
                                  (let [^File resource (apply io/file (.getParentFile file) (serialization/resource-path-segments path))]
                                    (when (.isFile resource)
                                      (slurp resource))))))

(defn- relative-path
  "The `/`-separated path of `file` relative to `root-dir`."
  [^File root-dir ^File file]
  (str/replace (str (.relativize (.toPath root-dir) (.toPath file))) "\\" "/"))

(defn- read-error
  "The [[serialization/read-error]] of `file` under `root-dir` failing to read with `e`."
  [root-dir file e]
  (let [path (relative-path root-dir file)]
    (serialization/read-error (format "Failed to read file: %s" path) path e)))

(defn- ingestible-file?
  "Whether `file` is a regular file that [[serialization/entity-file-path?]] accepts. Dotfiles are excluded (editor temp files, see
  #41567)."
  [^File root-dir ^File file]
  (and (.isFile file)
       (serialization/entity-file-path? (relative-path root-dir file))))

(defn- file-key!
  "Parses `file` and returns the `[model ref]` key of its entity, or nil when it does not parse or names its resources by
  invalid paths, recording the exception in the `errors` atom."
  [root-dir ^File file errors]
  (try
    (serialization/key-of (serialization/read-resources (ingest-file file) (constantly nil)))
    (catch Exception e
      (log/warn (u/strip-error e "Error reading file during ingestion"))
      (swap! errors conj (read-error root-dir file e))
      nil)))

(def ^:private max-listed-paths
  "The most paths that the error of a file lists when several files hold its entity. Each of those files has an error, so
  without a limit the text of all the errors grows with the square of the number of files."
  5)

(defn- duplicate-errors
  "Takes the `files` under `root-dir` that hold the entity with the key `k`. Logs a warning that names them, and
  returns a [[serialization/duplicate-entity-error]] for each file."
  [root-dir [model ref :as k] files]
  (let [paths  (sort (map #(relative-path root-dir %) files))
        entity (str (name model) " " (pr-str ref))
        others (- (count paths) max-listed-paths)
        cause  (ex-info (format "The files %s%s hold the same entity"
                                (str/join ", " (take max-listed-paths paths))
                                (if (pos? others) (format " and %d more" others) ""))
                        {})]
    (log/warnf "More than one file holds an entity: %s is in %s" entity (str/join ", " paths))
    (for [path paths]
      (serialization/duplicate-entity-error (format "More than one file holds %s: %s" entity path) path k cause))))

(defn- missing-identity-error
  "The schema error of `file`, under `root-dir`, an entity of `model`, when it lacks an identity column that the schema
  requires, like a Collection with no entity id or a Table with no Database. Otherwise nil."
  [root-dir model file]
  (let [entity  (read-entity file)
        missing (remove #(some? (get entity %)) (serialization.spec/identity-columns model))]
    (when (seq missing)
      (try
        (run! #(serialization/check-entity model (serialization/external-entity model %))
              (serialization/loaded-entities model [entity]))
        nil
        (catch Exception e
          (when-not (serialization/schema-error? e)
            (throw e))
          (let [{:keys [error]} (ex-data e)]
            (when (and (map? error) (some #(contains? error %) missing))
              (log/warn (u/strip-error e "Error reading file during ingestion"))
              (ex-info (ex-message e) (assoc (ex-data e) :file (relative-path root-dir file)) (ex-cause e)))))))))

(defn- shared-key-errors
  "The errors of the `files` under `root-dir`, two or more, whose entities all have the key `k`. Entities that lack their
  identity share a key without being the same entity."
  [root-dir [model :as k] files]
  (let [error-of (into {} (keep (fn [file] (some->> (missing-identity-error root-dir model file) (vector file)))) files)
        same     (remove error-of files)]
    (into (vec (vals error-of))
          (when (seq same)
            (duplicate-errors root-dir k same)))))

(defn- ingest-all
  "Returns {:entities {key File}, :errors [Exception...]}.
  Dotfiles are silently skipped (editor temp files, see #41567).
  Non-dotfile YAML parse failures are collected in :errors.
  Entities appearing in more than one file are left out of :entities, and :errors has an exception for each of their
  files.
  :errors is in the order of the paths of the files."
  [^File root-dir]
  (let [errors   (atom [])
        files-of (group-by first (for [^File file (file-seq root-dir)
                                       :when (ingestible-file? root-dir file)
                                       :let  [k (file-key! root-dir file errors)]
                                       :when k]
                                   [k file]))]
    (-> (reduce-kv (fn [result k key-files]
                     (let [files (map second key-files)]
                       (if (next files)
                         (update result :errors into (shared-key-errors root-dir k files))
                         (assoc-in result [:entities k] (first files)))))
                   {:entities {}, :errors @errors}
                   files-of)
        (update :errors #(vec (sort-by (comp :file ex-data) %))))))

(defn- populate-cache! [cache errors-atom ingest-fn]
  (when-not @cache
    (let [result (ingest-fn)]
      (reset! cache (:entities result))
      (reset! errors-atom (:errors result)))))

(deftype YamlIngestion [^File root-dir settings settings-error cache errors-atom]
  Ingestable
  (ingest-list [_]
    (populate-cache! cache errors-atom #(ingest-all root-dir))
    (concat (keys @cache)
            (for [k (keys settings)]
              [:model/Setting (name k)])))

  (ingest-many [_ ks]
    (populate-cache! cache errors-atom #(ingest-all root-dir))
    (mapv (fn [[model id :as k]]
            (if (= model :model/Setting)
              (let [kw-id (keyword id)]
                (when (contains? settings kw-id)
                  {:serdes/meta [{:model "Setting"}] :key id :value (get settings kw-id)}))
              (when-let [file (get @cache k)]
                (try
                  (read-entity file)
                  (catch Exception e
                    (throw (read-error root-dir file e)))))))
          ks))

  (ingest-errors [_]
    (populate-cache! cache errors-atom #(ingest-all root-dir))
    (cond-> @errors-atom settings-error (conj settings-error)))

  (ingest-path [_ k]
    (populate-cache! cache errors-atom #(ingest-all root-dir))
    (some->> (get @cache k) (relative-path root-dir))))

(defn ingested
  "An eduction of the `[k entity]` of each of the keys `ks` of `ingestion`, read a batch at a time."
  [ingestion ks]
  (eduction (comp (partition-all serialization/batch-size)
                  (mapcat (fn [batch] (map vector batch (ingest-many ingestion (vec batch))))))
            ks))

(defn ingest-yaml
  "Creates a new Ingestable on a directory of YAML files, as created by
  [[metabase-enterprise.serialization.v2.storage.yaml]]."
  [root-dir]
  (let [root-dir         (io/file root-dir)
        file             (io/file root-dir "settings.yaml")
        [settings error] (try
                           [(into {} (yaml/from-file file)) nil]
                           (catch Exception e
                             [nil (read-error root-dir file e)]))]
    (->YamlIngestion root-dir settings error (atom nil) (atom []))))
