(ns metabase.lib-be.required-filter
  "Which saved questions a Table's required filter does not apply to."
  (:require
   [java-time.api :as t]
   [metabase.lib-be.models.transforms :as lib-be.models.transforms]
   [metabase.util.date-2 :as u.date])
  (:import
   (java.time Instant LocalDateTime ZoneOffset)))

(set! *warn-on-reflection* true)

(defn- ->instant
  "`timestamp`, an ISO-8601 string or a `java.time` value, as an `Instant`. A value with no offset is read as UTC."
  ^Instant [timestamp]
  (let [timestamp (cond-> timestamp (string? timestamp) u.date/parse)]
    (if (instance? LocalDateTime timestamp)
      (.toInstant ^LocalDateTime timestamp ZoneOffset/UTC)
      (t/instant timestamp))))

(defn pre-existing-question?
  "Whether a saved question created at `created-at`, with the stored query `stored-query`, is pre-existing for `table`,
  the Lib metadata of a Table: the Table has a `:required-filter-set-at`, the question was created before it, and the
  first stage of `stored-query`, legacy or MBQL 5, reads from the Table. A query that only joins the Table does not
  count."
  [table created-at stored-query]
  (let [set-at (:required-filter-set-at table)]
    (boolean
     (and set-at
          created-at
          (.isBefore (->instant created-at) (->instant set-at))
          (= (:id table) (:source-table (lib-be.models.transforms/query-first-stage stored-query)))))))
