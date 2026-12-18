(ns metabase.query-processor.named-references
  "Compile MBQL with named references on the JVM. [[metabase.lib.named-references]] describes the format."
  (:refer-clojure :exclude [compile])
  (:require
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.interface :as qp.i]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.query-processor.setup :as qp.setup]
   [metabase.util.malli :as mu]))

(def ^:private database-id
  "The ID of the database that a query with named references gets. Some preprocessing middleware looks the database of
  a query up in the application database by ID, for example to remap its tables for a workspace. So this is an ID that
  no real database has: the largest value of the ID column."
  2147483647)

(mu/defn- database :- ::lib.schema.metadata/database
  "Metadata for a database of `driver`, with the features that the driver supports. The query names no database, so
  there are no connection details and no version to go on."
  [driver :- :keyword]
  (let [database {:lib/type :metadata/database, :id database-id, :engine driver}]
    (assoc database :features (driver.u/features driver database))))

(mu/defn compile :- ::qp.compile/compiled
  "Compile `named-query`, MBQL with named references, to a native query for `driver`. The query is the only required
  input: it takes no synced metadata and no connection to a data warehouse.

    (compile :postgres {:stages [{:source-table [\"public\" \"orders\"]
                                  :aggregation  [[:sum {} [:field {:base-type :type/Float} \"total\"]]]}]})
    ;; => {:query \"SELECT SUM(\\\"public\\\".\\\"orders\\\".\\\"total\\\") AS \\\"sum\\\" FROM \\\"public\\\".\\\"orders\\\"\", :params nil}

  `metadata` is optional barebones metadata, for what the query cannot carry, such as the columns of a table:

    (compile :postgres
             {:stages [{:source-table [\"public\" \"orders\"]}]}
             {:fields [{:table \"orders\", :name \"id\", :base-type :type/Integer}
                       {:table \"orders\", :name \"total\", :base-type :type/Float}]})

  The query goes through the regular preprocessing middleware and the regular compiler of the driver. Between the two,
  a stage that would need the list of columns of a table, when `metadata` does not have it, is made to select `*`.

  The start of the week and the report timezone are those of the settings of this instance, as for any other query.

  The database of the query is not in the application database, so the middleware that would look it up there for
  database routing and impersonation is skipped. Other enterprise middleware still reads the application database,
  so one has to be set up, as for any other use of the query processor."
  ([driver      :- :keyword
    named-query :- :metabase.lib.named-references/undecoded-query]
   (compile driver named-query nil))

  ([driver      :- :keyword
    named-query :- :metabase.lib.named-references/undecoded-query
    metadata    :- [:maybe :metabase.lib.named-references/undecoded-metadata]]
   ;; the query processor reads these two settings itself. Lib reads the start of the week from the metadata provider
   ;; of the query, which is a shim that knows only the settings that it is given
   (let [settings (m/assoc-some {:start-of-week (lib-be/start-of-week)} :report-timezone (driver/report-timezone))
         query    (lib/named-references->query named-query (database driver) metadata settings)]
     (binding [qp.i/*skip-middleware-because-app-db-access* true]
       (qp.setup/with-qp-setup [query query]
         (-> (qp.preprocess/preprocess query)
             lib/select-all-when-columns-unknown
             qp.compile/compile-preprocessed))))))
