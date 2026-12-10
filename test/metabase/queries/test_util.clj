(ns metabase.queries.test-util
  "Queries and Cards for tests of sandbox questions."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.test :as mt]))

(defn table-query
  "A query of every row of the test Table `table-key`."
  [table-key]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-key)))))

(defn venues-query
  "A query of every Venue."
  []
  (table-query :venues))
