(ns metabase-enterprise.serialization.v2.normalize
  "Normalization of an export directory: the files an export writes for its entities once this instance imports them,
  without keeping the import."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.lint :as v2.lint]
   [metabase.serialization.core :as serialization]
   [metabase.task.core :as task]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mr/def ::file
  "A file an export writes at `path`, with its `content`, for the entity of the entity file at `source`."
  [:map {:closed true}
   [:source  :string]
   [:path    :string]
   [:content :string]])

(mr/def ::normalize
  "The `::v2.lint/lint` of an export directory, and the `normalized` files an export writes for its entities."
  [:map {:closed true}
   [:files      nat-int?]
   [:errors     [:sequential ::v2.lint/error]]
   [:normalized [:sequential ::file]]])

(defn- entity-files
  "The YAML file of each of `entities`, the `[resolved entity]` of exported entities, and the resource files beside
  it, each with the entity file of `ingestion` that its entity comes from."
  [ingestion entities]
  (vec (for [[resolved entity] entities
             [path content]    (cons [(serialization/yaml-file-path resolved) (serialization/entity-yaml entity)]
                                     (for [[segments content] (serialization/resource-files resolved entity)]
                                       [(str/join "/" segments) content]))]
         {:source  (v2.ingest/ingest-path ingestion (serialization/key-of entity))
          :path    path
          :content content})))

(mu/defn normalize-dir :- ::normalize
  "The [[v2.lint/lint-dir]] of the export directory `root-dir`, with no `:normalized` files when it finds errors.
  Otherwise the files an export writes for its entities once this instance imports them (see
  [[serialization/normalize-all]]), and the errors of the entity files whose entities fail to load. The import runs
  with no Quartz scheduler, since its rollback does not undo what a model schedules or unschedules."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [lint (v2.lint/lint-dir root-dir)]
    (if (seq (:errors lint))
      (assoc lint :normalized [])
      (let [ingestion                 (v2.ingest/ingest-yaml root-dir)
            ks                        (v2.lint/entity-keys ingestion)
            {:keys [entities errors]} (task/do-without-scheduler
                                       #(serialization/normalize-all ks (fn [batch] (v2.ingest/ingest-many ingestion batch))))]
        {:files      (:files lint)
         :errors     (v2.lint/file-errors ingestion errors)
         :normalized (entity-files ingestion entities)}))))
