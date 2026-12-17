(ns ^{:instrument/args true} metabase.bug-reporting.db
  "Application database queries for the bug reporting module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mu/defn database-engines
  "The set of engines of all Databases."
  []
  (t2/select-fn-set :engine :model/Database))

(mu/defn application-database-details :- [:map
                                          [:database    [:map [:name :string] [:version :string]]]
                                          [:jdbc-driver [:map [:name :string] [:version :string]]]]
  "The product and the JDBC driver of the application database, with their versions, from the JDBC metadata of a
  connection to it."
  []
  (t2/with-connection [^java.sql.Connection conn]
    (let [metadata (.getMetaData conn)]
      {:database    {:name    (.getDatabaseProductName metadata)
                     :version (.getDatabaseProductVersion metadata)}
       :jdbc-driver {:name    (.getDriverName metadata)
                     :version (.getDriverVersion metadata)}})))
