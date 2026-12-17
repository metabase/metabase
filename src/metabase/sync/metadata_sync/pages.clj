(ns metabase.sync.metadata-sync.pages
  "Table keys, and the size of the batches of Tables that the metadata sync works on. Nothing here reads the app DB.")

(set! *warn-on-reflection* true)

(defn table-key
  "The key of a Table row, an entry or a link target with `:schema` and `:name`: `[schema name]`."
  [{table-schema :schema table-name :name}]
  [table-schema table-name])

(def query-batch-size
  "The most Tables that the metadata sync builds or stores the hashes of at a time, so that it holds a bounded part
  of a Database in memory."
  1000)
