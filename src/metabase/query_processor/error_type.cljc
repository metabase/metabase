(ns metabase.query-processor.error-type
  "A hierarchy of all QP error types. Ideally all QP exceptions should be `ex-data` maps with an `:type` key whose value
  is one of the types here. If you see an Exception in QP code that doesn't return an `:type`, add it!

    (throw (ex-info (tru \"Don''t know how to parse {0} {1}\" (class x) x)
                    {:type qp.error-type/invalid-parameter}))"
  #?(:cljs (:require-macros [metabase.query-processor.error-type :refer [deferror]]))
  (:require
   #?(:clj [metabase.util :as u])
   [metabase.util.performance :as perf]))

(def ^:private hierarchy
  (make-hierarchy))

(defn known-error-type?
  "Is `error-type` a known QP error type (i.e., one defined with `deferror` above)?"
  [error-type]
  (isa? hierarchy error-type :error))

(defn show-in-embeds?
  "Should errors of this type be shown to users of Metabase in embedded Cards or Dashboards? Normally, we return a
  generic 'Query Failed' error message for embedded queries, so as not to leak information. Some errors (like missing
  parameter errors), however, should be shown even in these situations."
  [error-type]
  (isa? hierarchy error-type :show-in-embeds?))

#?(:clj
   (defmacro ^:private deferror
     {:style/indent 1}
     [error-name docstring & {:keys [parent show-in-embeds?]}]
     {:pre [(some? parent)]}
     (if (:ns &env)
       ;; ClojureScript has no `alter-var-root`
       `(do
          (def ~error-name ~docstring ~(keyword error-name))
          (set! hierarchy (derive hierarchy ~(keyword error-name) ~(keyword parent)))
          ~(when show-in-embeds?
             `(set! hierarchy (derive hierarchy ~(keyword error-name) :show-in-embeds?))))
       `(do
          (def ~error-name ~docstring ~(keyword error-name))
          (alter-var-root #'hierarchy derive ~(keyword error-name) ~(keyword parent))
          ~(when show-in-embeds?
             `(alter-var-root #'hierarchy derive ~(keyword error-name) :show-in-embeds?))))))

;;;; ### Client Errors

(deferror client
  "Generic ancestor type for all errors with the query map itself. Equivalent of a HTTP 4xx status code."
  :parent :error)

(defn client-error?
  "Is `error-type` a client error type, the equivalent of an HTTP 4xx status code?"
  [error-type]
  (isa? hierarchy error-type :client))

(deferror missing-required-permissions
  "The current user does not have required permissions to run the current query."
  :parent client)

(defn permission-error?
  "Is `error-type` a permissions error"
  [error-type]
  (= missing-required-permissions error-type))

(deferror bad-configuration
  "Something related to configuration (e.g. of a sandbox/GTAP) is preventing us from being able to run the query."
  :parent client)

(deferror invalid-query
  "Generic ancestor type for errors with the query map itself."
  :parent client)

(deferror missing-required-parameter
  "The query is parameterized, and a required parameter was not supplied."
  :parent invalid-query
  :show-in-embeds? true)

(defn missing-required-parameter?
  "Does `e`, or any exception in its cause chain, have `:type` [[missing-required-parameter]]? Middleware wraps the
  original exception, so the type is usually not on the outermost one."
  [e]
  (boolean (perf/some #(= (:type (ex-data %)) missing-required-parameter)
                      #?(:clj  (u/full-exception-chain e)
                         :cljs (take-while some? (iterate ex-cause e))))))

(deferror multiple-conflicting-parameter-values
  "The query is parameterized, and multiple filters provided conflicting values."
  :parent invalid-query
  :show-in-embeds? true)

(deferror multiple-conflicting-default-values
  "The query is parameterized, no value was supplied, and multiple filters have conflicting default values."
  :parent invalid-query
  :show-in-embeds? true)

(deferror invalid-parameter
  "The query is parameterized, and a supplied parameter has an invalid value."
  :parent invalid-query
  :show-in-embeds? true)

(deferror unsupported-feature
  "The query is using a feature that is not supported by the database/driver."
  :parent invalid-query
  :show-in-embeds? true)

(deferror disabled-feature
  "The query is using a feature that is disabled globally."
  :parent invalid-query
  :show-in-embeds? true)

(deferror missing-measure
  "The query references a measure that does not exist or belongs to a different database."
  :parent invalid-query
  :show-in-embeds? true)

(deferror invalid-measure
  "The query references a measure that has an invalid definition (e.g., no aggregation, contains metric references,
  has cycles, etc.)."
  :parent invalid-query
  :show-in-embeds? true)

(deferror dangling-lhs-ref-in-join-condition
  "The query contains a join condition which refers to a field on the LHS of the join which is no longer available."
  :parent invalid-query
  :show-in-embeds? true)

(deferror circular-reference
  "The query has circular referencing sub-queries."
  :parent invalid-query
  :show-in-embeds? true)

(deferror unable-to-acquire-connection
  "The query references a database that we are unable to acquire a connection to."
  :parent client
  :show-in-embeds? true)

;;;; #### Connection-Pool Saturation Errors
;;;;
;;;; A database's connection pool is momentarily overloaded. These are transient and retriable — the query itself is
;;;; fine — so the query processor maps them to an HTTP 503 (Service Unavailable), not a 4xx. Contrast with
;;;; `unable-to-acquire-connection`, a `client` error meaning we cannot connect to the database at all.

(deferror connection-pool-saturated
  "Ancestor type for the transient errors raised when a database's connection pool is saturated — every connection is
  in use and the pool has hit `jdbc-data-warehouse-max-connection-pool-size`. Equivalent of an HTTP 503 (Service
  Unavailable); the client may retry. Not thrown directly; see the children [[connection-pool-checkout-timeout]] and
  [[connection-pool-checkout-queue-full]]."
  :parent :error
  :show-in-embeds? true)

(deferror connection-pool-checkout-timeout
  "A query waited for a free connection to its database but gave up once the wait exceeded
  `jdbc-data-warehouse-connection-pool-checkout-timeout-ms`."
  :parent connection-pool-saturated)

(deferror connection-pool-checkout-queue-full
  "A query was rejected immediately, without waiting, because the number of queries already waiting for a free
  connection to its database had reached `jdbc-data-warehouse-connection-pool-max-pending-checkouts`."
  :parent connection-pool-saturated)

(defn connection-pool-saturated?
  "Is `error-type` a connection-pool-saturation error, the equivalent of an HTTP 503 status code? True for both a
  checkout timeout ([[connection-pool-checkout-timeout]]) and a full checkout queue
  ([[connection-pool-checkout-queue-full]])."
  [error-type]
  (isa? hierarchy error-type connection-pool-saturated))

;;;; ### Server-Side Errors

(deferror server
  "Generic ancestor type for all *unexpected* server-side errors. Equivalent of a HTTP 5xx status code."
  :parent :error)

(deferror timed-out
  "Error type if query fails to return the first row of results after some timeout."
  :parent server
  :show-in-embeds? true)

;;;; #### QP Errors

(deferror qp
  "Generic ancestor type for all unexpected errors (e.g., uncaught Exceptions) in Query Processor code."
  :parent server)

(deferror driver
  "Generic ancestor type for all unexpected errors related to bad drivers and uncaught Exceptions in driver code."
  :parent qp)

;;;; #### Data Warehouse (DB) Errors

(deferror db
  "Generic ancestor type for all unexpected errors returned or thrown by a data warehouse when running a query."
  :parent server)
