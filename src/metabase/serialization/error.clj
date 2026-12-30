(ns metabase.serialization.error
  "The errors of serialization, each with a `:metabase.serialization.schema/error-type` as the `:type` of its ex-data."
  (:require
   [clojure.string :as str]
   [metabase.serialization.schema :as serialization.schema]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn error-type
  "The type of `e` when it is an error of this namespace, or nil."
  [e]
  (let [{error-type :type} (ex-data e)]
    (when (mr/validate ::serialization.schema/error-type error-type)
      error-type)))

(defn read-error
  "The error of the file at `path` not reading, with `message` and the `cause`, if any."
  ([message path]
   (read-error message path nil))
  ([message path cause]
   (ex-info message {:type ::serialization.schema/read-error :file path} cause)))

(defn read-error?
  "Whether `e` is a [[read-error]]."
  [e]
  (= ::serialization.schema/read-error (error-type e)))

(defn duplicate-entity-error
  "The error of the file at `path` holding the same entity, with the `[model ref]` key `k`, as another file, with
  `message` and the `cause`."
  [message path k cause]
  (ex-info message {:type ::serialization.schema/duplicate-entity :file path :key k} cause))

(defn duplicate-entity-error?
  "Whether `e` is a [[duplicate-entity-error]]."
  [e]
  (= ::serialization.schema/duplicate-entity (error-type e)))

(defn schema-error
  "The error of a value not matching its schema, with the humanized `errors` of the schema."
  ([message errors]
   (schema-error message errors nil nil))
  ([message errors data cause]
   (ex-info message (assoc data :type ::serialization.schema/schema-error :error errors) cause)))

(defn schema-error?
  "Whether `e` is a [[schema-error]]."
  [e]
  (= ::serialization.schema/schema-error (error-type e)))

(defn load-error
  "The error of entities not loading, with `message`, `data` that names them and the `cause`, if any."
  ([message data]
   (load-error message data nil))
  ([message data cause]
   (ex-info message (assoc data :type ::serialization.schema/load-error) cause)))

(defn load-error?
  "Whether `e` is a [[load-error]]."
  [e]
  (= ::serialization.schema/load-error (error-type e)))

(defn circular-dependency-error
  "The error of the entities with the `[model ref]` keys `ks` being in a dependency cycle that an import cannot break."
  [ks]
  (ex-info (format "Circular dependency that an import cannot break: %s"
                   (str/join ", " (for [[model ref] ks] (str (name model) " " (pr-str ref)))))
           {:type ::serialization.schema/circular-dependency :keys ks}))

(defn circular-dependency-error?
  "Whether `e` is a [[circular-dependency-error]]."
  [e]
  (= ::serialization.schema/circular-dependency (error-type e)))

(defn extract-error
  "The error of the row of `model` with the database id `id` failing to export with `cause`."
  [model id cause]
  (ex-info (format "Error extracting %s %s" (name model) id)
           {:type ::serialization.schema/extract-error :model model :id id}
           cause))

(defn missing-entity-error
  "The error of the database id or reference `x` of a row of `model` that does not exist."
  [model x]
  (ex-info (format "%s %s was not found" (name model) (pr-str x))
           {:type ::serialization.schema/missing-entity :model model :id x}))

(defn missing-entity-error?
  "Whether `e` is a [[missing-entity-error]]."
  [e]
  (= ::serialization.schema/missing-entity (error-type e)))
