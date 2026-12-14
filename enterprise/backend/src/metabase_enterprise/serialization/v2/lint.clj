(ns metabase-enterprise.serialization.v2.lint
  "Lint and normalization of an export directory: by file, the errors that make an import fail on an entity file or
  load it otherwise than the file says, found without loading anything, and the files an export writes for the
  entities once this instance imports them, without keeping the import."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.task.core :as task]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mr/def ::rule-id
  "The rule an entity file breaks: an error type of [[serialization/lint-all]] or [[serialization/normalize-all]]."
  [:enum :unreadable-entity :invalid-entity :missing-entity-id :duplicate-entity :unloadable-entity])

(mr/def ::error
  "The error of one entity file, at its `/`-separated `file` path relative to the export directory."
  [:map {:closed true}
   [:rule_id ::rule-id]
   [:file    :string]
   [:message :string]
   [:detail  [:maybe :string]]])

(mr/def ::lint
  "The number of entity `files` of an export directory, and their `errors`."
  [:map {:closed true}
   [:files  nat-int?]
   [:errors [:sequential ::error]]])

(mu/defn- file-error :- ::error
  "The error of the entity file at the path `k` from its error of [[serialization/lint-all]] or
  [[serialization/normalize-all]]."
  [{k :key, :keys [type error]}]
  {:rule_id type
   :file    k
   :message (cond-> (or (ex-message error) (.getName (class error)))
              ;; A load error names its entity; its cause says why the entity failed to load.
              (and (= type :unloadable-entity) (ex-message (ex-cause error)))
              (str ": " (ex-message (ex-cause error))))
   :detail  (some-> (:error (ex-data error)) json/encode)})

(defn- entity-files
  "The sorted map from the `/`-separated path of each entity file under `root-dir` to the file."
  [^File root-dir]
  (into (sorted-map) (v2.ingest/entity-files root-dir)))

(defn- lint-files
  "The errors [[serialization/lint-all]] finds in `files`, a map from path to entity file sorted by path, in its order."
  [files]
  (mapv file-error
        (serialization/lint-all (keys files) (fn [batch] (mapv (comp v2.ingest/read-entity files) batch)))))

(mu/defn lint-dir :- ::lint
  "The number of entity `:files` under the export directory `root-dir`, and their `:errors` by
  [[serialization/lint-all]], at most one per file, sorted by file."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [files (entity-files root-dir)]
    {:files  (count files)
     :errors (lint-files files)}))

(mr/def ::normalized-file
  "A file an export writes at `path`, with its `content`, for the entity of the entity file at `source`."
  [:map {:closed true}
   [:source  :string]
   [:path    :string]
   [:content :string]])

(mr/def ::normalize
  "The [[::lint]] of an export directory, and the files an export writes for its entities."
  [:merge ::lint [:map [:normalized [:sequential ::normalized-file]]]])

(mu/defn normalize-dir :- ::normalize
  "The number of entity `:files` under the export directory `root-dir` with the errors [[lint-dir]] finds, and no
  files, when it finds any. Otherwise the files an export writes for their entities once this instance imports them
  (see [[serialization/normalize-all]]), each with the entity file of its entity, and the error of each entity file
  whose entity fails to load or that the import skips, sorted by file. The import runs with no Quartz scheduler, as its
  rollback would not undo what it schedules or unschedules: an alert or a sync schedule it changes keeps its trigger."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [files  (entity-files root-dir)
        errors (lint-files files)]
    (if (seq errors)
      {:files (count files) :errors errors :normalized []}
      (let [ks      (mapv (comp serialization/key-of v2.ingest/read-entity) (vals files))
            path-of (zipmap ks (keys files))
            read    (fn [batch] (mapv (comp v2.ingest/read-entity files path-of) batch))
            result  (task/do-without-scheduler #(serialization/normalize-all ks read))]
        {:files      (count files)
         :errors     (mapv #(file-error (update % :key path-of)) (:errors result))
         :normalized (mapv (fn [{k :key, :keys [path content]}] {:source (path-of k) :path path :content content})
                           (:files result))}))))
