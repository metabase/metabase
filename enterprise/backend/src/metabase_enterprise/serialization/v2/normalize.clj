(ns metabase-enterprise.serialization.v2.normalize
  "Normalization of an export directory: the files an export writes for its entities once this instance imports them,
  without keeping the import."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase-enterprise.serialization.v2.lint :as v2.lint]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.task.core :as task]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(defn- normalized-files
  "The YAML file of each of `entities`, the `[resolved entity]` of exported entities, with its `:source`, the entity
  file that `source` gives for the key of its entity, and the resource files beside it, each with the file at the same
  place beside the entity file as its `:source`."
  [source entities]
  (vec (for [[resolved entity] entities
             :let              [entity-source (source (serialization/key-of entity))
                                beside        #(str/join "/" (conj (pop (str/split entity-source #"/")) %))]
             file              (cons {:source  entity-source
                                      :path    (serialization/yaml-file-path resolved)
                                      :content (serialization/entity-yaml entity)}
                                     (map (fn [resource [segments content]]
                                            {:source  (beside resource)
                                             :path    (str/join "/" segments)
                                             :content content})
                                          (sort (keys (:serdes/resources entity)))
                                          (serialization/resource-files resolved entity)))]
         file)))

(mu/defn normalize-dir :- ::serialization.schema/normalize-report
  "The [[v2.lint/lint-dir]] report of the export directory `root-dir`, with no `:files` when it has errors. Otherwise
  the [[serialization/lint-report]] of the entities that fail to load, and the `:files` an export writes for the others
  once this instance imports them (see [[serialization/normalize-all]]). The import runs with no Quartz scheduler,
  since its rollback does not undo what a model schedules or unschedules."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [report (v2.lint/lint-dir root-dir)]
    (if (= :failed (:status report))
      (assoc report :files [])
      (let [ingestion                 (v2.ingest/ingest-yaml root-dir)
            path                      #(v2.ingest/ingest-path ingestion %)
            ks                        (filterv path (v2.ingest/ingest-list ingestion))
            read-batch                #(v2.ingest/ingest-many ingestion %)
            {:keys [entities errors]} (task/do-without-scheduler #(serialization/normalize-all ks read-batch))]
        (assoc (serialization/lint-report (count ks)
                                          (map (juxt (comp path (juxt :model :id) ex-data) identity) errors))
               :files (normalized-files path entities))))))
