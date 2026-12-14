(ns metabase.serialization.error
  "The errors serialization throws or returns, each an `ex-info` whose ex-data has a `:type`, one of
  `:metabase.serialization.schema/error-type`."
  (:require
   [metabase.serialization.schema :as serialization.schema]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn error-type
  "The type of `e` when it is an error of this namespace, or nil."
  [e]
  (let [{error-type :type} (ex-data e)]
    (when (mr/validate ::serialization.schema/error-type error-type)
      error-type)))

(defn- error
  "The error of type `error-type` with `message`, `data` and `cause`."
  ([error-type message data]
   (error error-type message data nil))
  ([error-type message data cause]
   (ex-info message (assoc data :type error-type) cause)))

(defn target-not-found
  "The error of the database id or reference `x` of a row of `model` that does not exist."
  [model x]
  (error ::serialization.schema/target-not-found-error-type
         (format "%s %s was not found" (name model) (pr-str x))
         {:model model :id x}))

(defn target-not-found?
  "Whether `e` is a [[target-not-found]] error."
  [e]
  (= ::serialization.schema/target-not-found-error-type (error-type e)))

(defn unreadable-entity
  "The error of the entity file at `path` failing to read with `e`."
  [path e]
  (error ::serialization.schema/unreadable-entity-error-type
         (format "Failed to read file: %s" path)
         {:file path}
         e))

(defn unreadable-entity?
  "Whether `e` is an [[unreadable-entity]] error."
  [e]
  (= ::serialization.schema/unreadable-entity-error-type (error-type e)))

(defn invalid-entity
  "The error of the entity of `model` with the ref `id` not matching the schema of its spec, with `schema-errors`, the
  humanized errors of the schema, or nil when checking it failed with `e` otherwise."
  [model id schema-errors e]
  (error ::serialization.schema/invalid-entity-error-type
         (format "Invalid %s %s: %s" (name model) (pr-str id) (pr-str (or schema-errors (ex-message e))))
         {:model model :id id :error schema-errors}
         e))

(defn invalid-entity?
  "Whether `e` is an [[invalid-entity]] error."
  [e]
  (= ::serialization.schema/invalid-entity-error-type (error-type e)))

(defn invalid-query
  "The error of an imported query this instance's query schema rejects with `schema-errors`. The message names two
  causes, since `mu/defn` is not instrumented in prod and an app DB can hold MBQL that the QP tolerates but this
  schema rejects."
  [schema-errors]
  (error ::serialization.schema/invalid-query-error-type
         (str "Refusing to import a query that does not match this Metabase's query schema. It was "
              "either exported by a newer Metabase whose query shape this version cannot represent, "
              "or stored by an instance that never validated it.")
         {:schema-errors schema-errors}))

(defn invalid-query?
  "Whether `e` is an [[invalid-query]] error."
  [e]
  (= ::serialization.schema/invalid-query-error-type (error-type e)))

(defn load-error
  "The error of the entity of `model` with the ref `id` failing to load with `e`, with its `entity-name` and the
  `stripped` keys it loaded without, if any."
  [model id {:keys [entity-name stripped]} e]
  (error ::serialization.schema/load-error-type
         (format "Failed to load %s %s" (name model) (pr-str id))
         (cond-> {:model model :id id :name entity-name}
           stripped (assoc :stripped stripped))
         e))

(defn load-error?
  "Whether `e` is a [[load-error]]."
  [e]
  (= ::serialization.schema/load-error-type (error-type e)))

(defn extract-error
  "The error of the row of `model` with the database id `id` failing to export with `e`."
  [model id e]
  (error ::serialization.schema/extract-error-type
         (format "Error extracting %s %s" (name model) id)
         {:model model :id id}
         e))

(defn circular-dependency
  "The error of the entities with the `[model ref]` keys `ks` depending on each other in a cycle that an import cannot
  break."
  [ks]
  (error ::serialization.schema/circular-dependency-error-type
         "Circular dependency that no stripped keys break"
         {:keys ks}))

(defn invalid-resource-path
  "The error of the `path` of a resource file that leaves the directory of its entity."
  [path]
  (error ::serialization.schema/invalid-resource-path-error-type
         (format "Invalid resource file path: %s" path)
         {:path path}))
