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
    Returns [] if no errors occurred."))

(defn- ingest-file
  "The entity of the YAML file `file`, ready to be passed to the `load` step."
  [file]
  (serialization/parse-entity-yaml (slurp file)))

(defn- loaded-entity
  "The entity of the YAML file `file`, whose listing found it not [[serialization/too-new?]], throwing when it now is:
  the file changed during the import."
  [^File file]
  (let [entity (ingest-file file)]
    (when (serialization/too-new? entity)
      (throw (ex-info (format "%s changed during the import to a schema version newer than this Metabase reads"
                              (.getName file))
                      {:file (.getName file)})))
    entity))

(defn- relative-path
  "The `/`-separated path of `file` relative to `root-dir`."
  [^File root-dir ^File file]
  (str/replace (str (.relativize (.toPath root-dir) (.toPath file))) "\\" "/"))

(defn- ingestible-file?
  "Whether `file` is a regular file that [[serialization/entity-file-path?]] accepts. Dotfiles are excluded (editor temp files, see
  #41567)."
  [^File root-dir ^File file]
  (and (.isFile file)
       (serialization/entity-file-path? (relative-path root-dir file))))

(defn- file-key!
  "Parses `file`, in the directory `root-dir`, and returns the `[model ref]` key of its entity; nil when the entity is
  [[serialization/too-new?]] for this instance, and nil when reading it throws, after recording the exception in the
  `errors` atom."
  [^File root-dir ^File file errors]
  (try
    (let [entity (ingest-file file)]
      (if (serialization/too-new? entity)
        (log/warn (serialization/too-new-message (relative-path root-dir file) entity))
        (serialization/key-of entity)))
    (catch Exception e
      (log/warn (u/strip-error e "Error reading file during ingestion"))
      (let [file-name (.getName file)]
        (swap! errors conj (ex-info (format "Failed to parse file: %s" file-name)
                                    {:file file-name} e)))
      nil)))

(defn- ingest-all
  "Returns {:entities {key File}, :errors [Exception...]}.
  Dotfiles are silently skipped (editor temp files, see #41567).
  Non-dotfile YAML parse failures are collected in :errors."
  [^File root-dir]
  (let [errors (atom [])]
    {:entities (into {} (for [^File file (file-seq root-dir)
                              :when (ingestible-file? root-dir file)
                              :let  [k (file-key! root-dir file errors)]
                              :when k]
                          [k file]))
     :errors   @errors}))

(defn- populate-cache! [cache errors-atom ingest-fn]
  (when-not @cache
    (let [result (ingest-fn)]
      (reset! cache (:entities result))
      (reset! errors-atom (:errors result)))))

(deftype YamlIngestion [^File root-dir settings cache errors-atom]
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
                  (serialization/read-resources (loaded-entity file)
                                                (fn [path]
                                                  (let [^File resource (apply io/file (.getParentFile ^File file) (serialization/resource-path-segments path))]
                                                    (when (.isFile resource)
                                                      (slurp resource)))))
                  (catch Exception e
                    (throw (ex-info "Unable to ingest file" {:file (.getName ^File file) :key k} e)))))))
          ks))

  (ingest-errors [_]
    (or @errors-atom [])))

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
  (->YamlIngestion (io/file root-dir) (yaml/from-file (io/file root-dir "settings.yaml")) (atom nil) (atom [])))
