(ns metabase-enterprise.serialization.v2.lint
  "Lint of an export directory: the errors an import raises reading each entity file and checking its entity against
  the schema of its model, by file, without loading anything."
  (:require
   [clojure.java.io :as io]
   [metabase-enterprise.serialization.v2.ingest :as v2.ingest]
   [metabase.serialization.core :as serialization]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io File)))

(set! *warn-on-reflection* true)

(mr/def ::error
  "The error of one entity file, at its `/`-separated `file` path relative to the export directory."
  [:map {:closed true}
   [:file    :string]
   [:type    [:enum :unreadable-entity :invalid-entity]]
   [:message :string]
   [:detail  [:maybe :string]]])

(mu/defn- file-error :- ::error
  [{path :key, :keys [type error]} :- [:map {:closed true}
                                       [:key   :string]
                                       [:type  [:enum :unreadable-entity :invalid-entity]]
                                       [:error (ms/InstanceOfClass Throwable)]]]
  {:file    path
   :type    type
   :message (or (ex-message error) (.getName (class error)))
   :detail  (some-> (:error (ex-data error)) json/encode)})

(mu/defn lint-dir :- [:map {:closed true}
                      [:files  nat-int?]
                      [:errors [:sequential ::error]]]
  "The number of entity `:files` under the export directory `root-dir`, and their `:errors` by
  [[serialization/lint-all]], at most one a file, sorted by file."
  [root-dir :- (ms/InstanceOfClass File)]
  (let [paths (sort (map first (v2.ingest/entity-files root-dir)))]
    {:files  (count paths)
     :errors (mapv file-error
                   (serialization/lint-all paths (fn [batch]
                                                   (mapv #(v2.ingest/read-entity (io/file root-dir %)) batch))))}))
