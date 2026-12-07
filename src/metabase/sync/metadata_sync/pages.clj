(ns metabase.sync.metadata-sync.pages
  "Table keys, and the size of the batches in which the metadata sync reads the app DB. Nothing here reads the app DB
  itself: [[in-batches]] calls the query it is given."
  (:require
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(mr/def ::key
  "A Table's place in the order of a Database's Tables: its schema, nil first, then its name."
  [:tuple [:maybe :string] :string])

(defn table-key
  "The key of a Table row, an entry or a link target with `:schema` and `:name`: `[schema name]`."
  [{table-schema :schema table-name :name}]
  [table-schema table-name])

(def query-batch-size
  "The most ids or names one app DB query takes, well below the 65,535 parameters that Postgres allows in a
  statement."
  1000)

(defn in-batches
  "The rows that `query` returns for `ids`, queried [[query-batch-size]] ids at a time."
  [query ids]
  (into [] (mapcat (comp query vec)) (partition-all query-batch-size ids)))
