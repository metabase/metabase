(ns metabase.lib-be.required-filter
  "Which saved questions a Table's required filter does not apply to."
  (:require
   [metabase.lib-be.models.transforms :as lib-be.models.transforms]
   [metabase.lib.core :as lib]))

(defn pre-existing-question?
  "Whether a saved question created at `created-at`, with the stored query `stored-query`, is pre-existing for `table`,
  the Lib metadata of a Table. The first stage of `stored-query` may be legacy or MBQL 5. See
  [[lib/pre-existing-for-table?]]."
  [table created-at stored-query]
  (lib/pre-existing-for-table? table
                               created-at
                               (:source-table (lib-be.models.transforms/query-first-stage stored-query))))
