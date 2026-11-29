(ns metabase.serialization.error-type
  "Constructors and predicates for serialization errors.")

(defn query-schema-error
  "An exception refusing to import a query rejected by the local schema, with the humanized `schema-errors`."
  [schema-errors]
  (ex-info (str "Refusing to import a query that does not match this Metabase's query schema. It was "
                "either exported by a newer Metabase whose query shape this version cannot represent, "
                "or stored by an instance that never validated it.")
           {:type          :serialization/query-schema-error
            :schema-errors schema-errors}))

(defn query-schema-error?
  "Whether `e` or one of its causes refused to import a query rejected by the local schema."
  [e]
  (boolean
   (some #(= :serialization/query-schema-error (:type (ex-data %)))
         (take-while some? (iterate ex-cause e)))))
