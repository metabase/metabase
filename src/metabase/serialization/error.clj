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

(defn read-error
  "The error of the file at `path` not reading, with `message` and the `cause`, if any."
  ([message path]
   (read-error message path nil))
  ([message path cause]
   (ex-info message {:type ::serialization.schema/read-error-type :file path} cause)))

(defn read-error?
  "Whether `e` is a [[read-error]]."
  [e]
  (= ::serialization.schema/read-error-type (error-type e)))

(defn schema-error
  "The error of a value not matching its schema, with `message`, the humanized `errors` of the schema, more `data` and
  the `cause`, if any."
  ([message errors]
   (schema-error message errors nil nil))
  ([message errors data cause]
   (ex-info message (assoc data :type ::serialization.schema/schema-error-type :error errors) cause)))

(defn schema-error?
  "Whether `e` is a [[schema-error]]."
  [e]
  (= ::serialization.schema/schema-error-type (error-type e)))

(defn load-error
  "The error of entities not loading, with `message`, `data` that names them and the `cause`, if any."
  ([message data]
   (load-error message data nil))
  ([message data cause]
   (ex-info message (assoc data :type ::serialization.schema/load-error-type) cause)))

(defn load-error?
  "Whether `e` is a [[load-error]]."
  [e]
  (= ::serialization.schema/load-error-type (error-type e)))

(defn extract-error
  "The error of the row of `model` with the database id `id` failing to export with `cause`."
  [model id cause]
  (ex-info (format "Error extracting %s %s" (name model) id)
           {:type ::serialization.schema/extract-error-type :model model :id id}
           cause))

(defn extract-error?
  "Whether `e` is an [[extract-error]]."
  [e]
  (= ::serialization.schema/extract-error-type (error-type e)))

(defn target-not-found-error
  "The error of the database id or reference `x` of a row of `model` that does not exist."
  [model x]
  (ex-info (format "%s %s was not found" (name model) (pr-str x))
           {:type ::serialization.schema/target-not-found-error-type :model model :id x}))

(defn target-not-found-error?
  "Whether `e` is a [[target-not-found-error]]."
  [e]
  (= ::serialization.schema/target-not-found-error-type (error-type e)))
