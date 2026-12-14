(ns metabase-enterprise.serialization.v2.lint
  "Lint of an export directory: by file, the errors that make an import fail on an entity file or load it otherwise
  than the file says, found without loading anything."
  (:require
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mr/def ::rule-id
  "The rule an entity file breaks: an error type of [[serialization/lint-all]]."
  [:enum :unreadable-entity :invalid-entity :missing-entity-id :duplicate-entity])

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
  "The error of the entity file at the path `k` from its error of [[serialization/lint-all]]."
  [{k :key, :keys [type error]}]
  {:rule_id type
   :file    k
   :message (or (ex-message error) (.getName (class error)))
   :detail  (some-> (:error (ex-data error)) json/encode)})

(mu/defn lint-dir :- ::lint
  "The number of entity `:files` under the export directory `root-dir`, and their `:errors` by
  [[serialization/lint-all]], at most one per file, sorted by file."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [files (into (sorted-map) (v2.ingest/entity-files root-dir))]
    {:files  (count files)
     :errors (mapv file-error
                   (serialization/lint-all (keys files) (fn [batch] (mapv (comp v2.ingest/read-entity files) batch))))}))
