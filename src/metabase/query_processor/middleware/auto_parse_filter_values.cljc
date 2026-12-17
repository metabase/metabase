(ns metabase.query-processor.middleware.auto-parse-filter-values
  "Middleware that parses filter clause values that come in as strings (e.g. from the API) to the appropriate type. E.g.
  a String value in a filter clause against a `:type/Integer` Field should get parsed into an integer.

  Note that logic for automatically parsing temporal values lives in
  the [[metabase.query-processor.middleware.wrap-value-literals]] middleware for historic reasons. When time permits
  it should be moved into this middleware since it's really a separate transformation from wrapping the value literals
  themselves."
  (:require
   #?@(:cljs
       ([metabase.util.honey-sql-2 :as h2x]))
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.walk :as lib.walk]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]))

#?(:clj (set! *warn-on-reflection* true))

;;; ClojureScript has one type of number, a double. These give what the JVM parsers give, as a value that is written
;;; into SQL the way the JVM writes it: an integer that a double cannot hold exactly is a JavaScript BigInt, a decimal
;;; keeps the digits that it is written with, and a float is written with a decimal point. A string that the JVM
;;; parser rejects is rejected here too.
#?(:cljs
   (defn- parse-integer [v long?]
     (or (h2x/parse-integer v long?)
         (throw (ex-info (str "Not an integer: " (pr-str v)) {})))))

#?(:cljs
   (defn- parse-decimal [v]
     (or (h2x/parse-decimal v)
         (throw (ex-info (str "Not a decimal number: " (pr-str v)) {})))))

#?(:cljs
   (defn- parse-float [v]
     (h2x/inline-float (or (parse-double v)
                           (throw (ex-info (str "Not a number: " (pr-str v)) {}))))))

(mu/defn- parse-value-for-base-type
  [v              :- :string
   effective-type :- ::lib.schema.common/base-type]
  {:pre [(string? v)]}
  (try
    (condp #(isa? %2 %1) effective-type
      :type/BigInteger #?(:clj (bigint v)                :cljs (parse-integer v false))
      :type/Integer    #?(:clj (Long/parseLong v)        :cljs (parse-integer v true))
      :type/Decimal    #?(:clj (bigdec v)                :cljs (parse-decimal v))
      :type/Float      #?(:clj (Double/parseDouble v)    :cljs (parse-float v))
      :type/Boolean    #?(:clj (Boolean/parseBoolean v)  :cljs (some? (re-matches #"(?i)true" v)))
      v)
    (catch #?(:clj Throwable :cljs :default) e
      (throw (ex-info (tru "Error filtering against {0} Field: unable to parse String {1} to a {2}"
                           effective-type
                           (pr-str v)
                           effective-type)
                      {:type qp.error-type/invalid-query}
                      e)))))

;;; I guess we probably want this to work on join conditions as well as normal stage filters.
(defn- auto-parse-filter-values-in-clause
  [_query _path-type _path clause]
  (match/match-one clause
    [:value
     (:and opts {:effective-type (et :guard (and et (not (isa? et :type/Text))))})
     (v :guard string?)]
    [:value opts (parse-value-for-base-type v (:effective-type opts))]

    _ nil))

(mu/defn auto-parse-filter-values :- ::lib.schema/query
  "Automatically parse String filter clause values to the appropriate type."
  [query :- ::lib.schema/query]
  (lib.walk/walk-clauses query auto-parse-filter-values-in-clause))
