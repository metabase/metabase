(ns metabase.driver-api.core
  "A ClojureScript shim of the JVM namespace `metabase.driver-api.core`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that [[metabase.driver.sql.query-processor]] and
  the SQL of the drivers use to compile a query to SQL. The JVM never loads this file.

  It has no macros: the macros of a ClojureScript namespace come from the Clojure namespace of the same name, and
  loading the JVM `driver-api` in the ClojureScript compiler would load most of Metabase. Code that both platforms
  compile uses [[metabase.util.match/match-one]] directly, and leaves `debug>` and `cached` to the JVM.

  It also has none of the vars with a dot in their name, such as `qp.add.source-table` and
  `qp.error-type.invalid-query`: ClojureScript cannot define a var with such a name. Code that both platforms compile
  uses the keyword or the var that they stand for."
  (:require
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.temporal-bucketing :as lib.schema.temporal-bucketing]
   [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.util.add-alias-info :as add]
   [metabase.query-processor.util.nest-query :as nest-query]
   [metabase.query-processor.util.transformations.nest-breakouts :as qp.util.transformations.nest-breakouts]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.namespaces :as shared.ns]))

(shared.ns/import-fns
 [add
  add-alias-info]
 [lib
  json-field?]
 [lib.metadata
  database
  field
  table]
 [lib.schema.temporal-bucketing
  datetime-interval-units]
 [nest-query
  nest-expressions]
 [qp.store
  initialized?
  metadata-provider]
 [qp.util.transformations.nest-breakouts
  finest-temporal-breakout-index
  nest-breakouts-in-stages-with-window-aggregation
  nest-pivot-joins
  nest-single-row-aggregation])

(defn mbql-clause?
  "True if `x` is an MBQL clause (a sequence with a keyword as its first arg)."
  [x]
  (and (sequential? x)
       (not (map-entry? x))
       (keyword? (first x))))

(defn is-clause?
  "If `x` is an MBQL clause, and an instance of clauses defined by keyword(s) `k-or-ks`?"
  [k-or-ks x]
  (and
   (mbql-clause? x)
   (if (coll? k-or-ks)
     ((set k-or-ks) (first x))
     (= k-or-ks (first x)))))

(defn dispatch-by-clause-name-or-class
  "The dispatch function of multimethods that take an element of an MBQL query, as on the JVM: the name of an MBQL
  clause, or the `:lib/type` of a map that has one, or else the type of `x`.

  The JVM dispatches on the Java class of `x`, and a method for `Number` or `Object` serves every subclass.
  ClojureScript types have no such hierarchy, so this names the three kinds of value that methods are written for:
  `js/Number` for a number, `PersistentArrayMap` for any map, and `js/Object` for any other value. A number is also
  an `InlineFloat`, an `InlineDecimal` or a BigInt: see [[metabase.util.honey-sql-2/inline-number?]]."
  ([x]
   (cond
     (mbql-clause? x)                         (first x)
     (and (map? x) (:lib/type x))             (:lib/type x)
     (nil? x)                                 nil
     (h2x/inline-number? x)                   js/Number
     (map? x)                                 PersistentArrayMap
     :else                                    js/Object))
  ([x _]
   (dispatch-by-clause-name-or-class x)))
