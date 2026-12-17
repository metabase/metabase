(ns metabase.query-processor.store
  "A ClojureScript shim of the JVM namespace `metabase.query-processor.store`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file.

  The JVM binds the store with the macro `with-metadata-provider`. A shim cannot have a macro of its own, because the
  macros of a ClojureScript namespace come from the Clojure namespace of the same name, which is the JVM one. Use
  [[do-with-metadata-provider]]."
  (:require
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util.malli :as mu]))

(def ^:private ^:dynamic *store*
  "An atom with the values of the current run, or nil outside of one."
  nil)

(mu/defn initialized? :- :boolean
  "Whether the store is bound: whether this is inside [[do-with-metadata-provider]]."
  []
  (some? *store*))

(mu/defn store-miscellaneous-value!
  "Keep `v` under the key path `ks` for the rest of this run."
  [ks :- [:sequential [:or :keyword :string :symbol :int]]
   v  :- [:maybe [:or :keyword :string number? :boolean map? sequential? set? fn?]]]
  (swap! *store* assoc-in ks v))

(mu/defn miscellaneous-value
  "The value under the key path `ks`, or `not-found`."
  ([ks :- [:sequential [:or :keyword :string :symbol :int]]]
   (miscellaneous-value ks nil))

  ([ks        :- [:sequential [:or :keyword :string :symbol :int]]
    not-found :- [:maybe [:or :keyword :string number? :boolean map? sequential? set? fn?]]]
   (get-in (some-> *store* deref) ks not-found)))

(mu/defn metadata-provider :- ::lib.schema.metadata/metadata-provider
  "The metadata provider of the query that is being compiled."
  []
  (or (miscellaneous-value [::metadata-provider])
      (throw (ex-info "QP Store Metadata Provider is not initialized yet; initialize it with `qp.store/do-with-metadata-provider`."
                      {}))))

(mu/defn do-with-metadata-provider
  "Call `thunk` with `metadata-provider` as the metadata provider of the store."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider
   thunk             :- fn?]
  (binding [*store* (atom {::metadata-provider metadata-provider})]
    (thunk)))
