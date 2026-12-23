(ns metabase.query-processor.interface
  "Dynamic variables, constants, and other things used across the query builder namespaces.")
;; TODO - Not 100% sure we really need this namespace since it's almost completely empty these days. Seems like the
;; things here could be moved elsewhere

;; TODO - maybe we should do this more generally with the help of a macro like `do-with-suppressed-output` from the
;; test utils, perhaps implemented as separate middleware (and using a `:middleware` option). Or perhaps even make QP
;; log level an option so you could do debug individual queries
;;
;; TODO - I think we should just remove this entirely, it's not used consistently and it's more trouble than it's
;; worth. Just dial down the log level a bit where we're currently using this
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^Boolean *disable-qp-logging*
  "Should we disable logging for the QP? (e.g., during sync we probably want to turn it off to keep logs less
  cluttered)."
  false)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *skip-middleware-because-app-db-access*
  "Dynamic variable that skips middleware (when bound to true) because it accesses the app-db. Will be replaced in
  QUE2-488"
  false)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *check-required-filter*
  "Whether to check a query for its Table's required filter. Only the queries of an entry point that binds it to true
  are checked."
  false)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *skip-required-filter-check*
  "True while Metabase runs a query that the user did not write: one it builds itself to read the values of a Table,
  a measure that a dynamic goal runs as saved, or a measure created before the rule was set. Such a query is not
  checked for the Table's required filter. It is a binding and not a key of the query, because `POST /api/dataset`
  takes `:middleware` from the client."
  false)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *edited-question-id*
  "The id of the saved question that a dataset endpoint request names as the one being edited. Only the required filter
  check reads it."
  nil)
