(ns metabase.util.recognitum.toucan
  "The guard of proven models: an insert or update of a model that [[u.rec/proven-model!]] made a proven model fails
  unless the thread opened the model, through [[u.rec/write!]] or [[u.rec/with-unproven-write]]. It runs before
  Toucan builds the statement, whatever spelling named the model, and runs no statement. A delete is not guarded."
  (:require
   [clojure.string :as str]
   [metabase.util.recognitum :as u.rec]
   [methodical.core :as methodical]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

(defn- check-open!
  [query-type model]
  (when-not (u.rec/open? model)
    (throw (ex-info (format "%s is a proven model: write it with u.rec/write! of a %s, or name the exception with u.rec/with-unproven-write"
                            model (or (some->> (seq (u.rec/proving-types model)) (str/join " or ")) "proving type"))
                    {:status-code 500
                     :model       model
                     :query-type  query-type}))))

(methodical/defmethod t2.pipeline/build :before [:toucan.query-type/insert.* ::u.rec/proven-model :default]
  [query-type model _parsed-args resolved-query]
  (check-open! query-type model)
  resolved-query)

(methodical/defmethod t2.pipeline/build :before [:toucan.query-type/update.* ::u.rec/proven-model :default]
  [query-type model _parsed-args resolved-query]
  (check-open! query-type model)
  resolved-query)
