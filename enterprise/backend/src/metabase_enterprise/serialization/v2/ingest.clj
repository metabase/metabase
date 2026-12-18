(ns metabase-enterprise.serialization.v2.ingest
  "Ingestion is the first step of an import: reading the export format (eg. a tree of YAML files) into exported
  entities, each named by its `[model ref]` key (see [[metabase.serialization.core/key-of]])."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [metabase.serialization.core :as serialization]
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
    "Return a reducible stream of the `[model ref]` keys of the entities in the dump, in no particular order.")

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

(defn- duplicate-error
  "The [[serialization/read-error]] of the files `paths`, under the root of the dump, each of which holds the entity with
  the key `[model ref]`: it names every one of them."
  [[model ref] paths]
  (serialization/read-error (format "These files hold the same %s %s, and an import reads it from one file: %s"
                                    (name model) ref (str/join ", " paths))
                            (second paths)))

(defn- ingest-all
  "Returns {:entities {key File}, :errors [Exception...]}.
  Dotfiles are silently skipped (editor temp files, see #41567).
  Non-dotfile YAML parse failures are collected in :errors, and so is each key that more than one file holds: of those
  files, the first by path is the key's. Each error is logged, so an import that continues on errors reports it."
  [^File root-dir]
  (let [errors     (atom [])
        keyed      (sort-by (comp :path second)
                            (for [^File file (file-seq root-dir)
                                  :when (ingestible-file? root-dir file)
                                  :let  [k (file-key! root-dir file errors)]
                                  :when k]
                              [k {:file file :path (relative-path root-dir file)}]))
        by-key     (group-by first keyed)
        duplicates (into []
                         (keep (fn [[k files]]
                                 (when (< 1 (count files))
                                   (duplicate-error k (mapv (comp :path second) files)))))
                         by-key)]
    ;; As [[file-key!]] logs a file that does not read.
    (doseq [e duplicates]
      (log/warn (ex-message e)))
    {:entities (update-vals by-key (comp :file second first))
     :errors   (into @errors duplicates)}))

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
                  (serialization/read-resources (ingest-file file)
                                                (fn [path]
                                                  (let [^File resource (apply io/file (.getParentFile ^File file) (serialization/resource-path-segments path))]
                                                    (when (.isFile resource)
                                                      (slurp resource)))))
                  (catch Exception e
                    (throw (read-error root-dir file e)))))))
          ks))

  (ingest-errors [_]
    (cond-> (or @errors-atom []) settings-error (conj settings-error)))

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
