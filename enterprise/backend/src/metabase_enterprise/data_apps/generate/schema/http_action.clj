(ns metabase-enterprise.data-apps.generate.schema.http-action
  "The schema of HTTP actions: what types a data app's calls of one, its parameters and its result, and nothing of the
  request it sends, which stays on the server."
  (:require
   [flatland.ordered.map :as ordered-map]
   [metabase-enterprise.http-actions.core :as http-actions]
   [metabase.actions.core :as actions]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(def ^:private js-types
  "The `jsType` of a value of each type of a parameter or a result field: dates are ISO 8601 strings, and a `json` field
  holds any JSON value."
  {"string"   "string"
   "enum"     "string"
   "integer"  "number"
   "number"   "number"
   "boolean"  "boolean"
   "date"     "string"
   "datetime" "string"
   "json"     "unknown"})

(defn- value-schema
  [value-type]
  (let [value-type (u/qualified-name value-type)]
    (array-map :type value-type :jsType (js-types value-type))))

(defn- parameter-schema
  "The schema of a parameter. A list's is `{type: \"list\", items}`, `items` being its items' schema without limits."
  [{:keys [type required values items]}]
  (if (= (u/qualified-name type) "list")
    (cond-> (array-map :type "list" :items (cond-> (value-schema (:type items))
                                             (:values items) (assoc :values (:values items))))
      required (assoc :required true))
    (cond-> (value-schema type)
      required (assoc :required true)
      values   (assoc :values values))))

(defn- result-field-schema
  "The schema of a `result` field, written as its type alone or as `{type, path?, values?}`."
  [field]
  (let [{:keys [type values]} (if (map? field) field {:type field})]
    (cond-> (value-schema type)
      values (assoc :values values))))

(defn http-action-schema
  "The schema of the HTTP `action`: its entity id and name, which is its key, and, by name, the parameters a caller can
  set, those that aren't hidden, and the fields of its result; and, when its result is kept, for how many seconds, as
  `:cache {:ttlSeconds n}`. Throws what [[metabase-enterprise.http-actions.core/resolve-definition]] throws."
  [{:keys [id entity_id] action-name :name :as action}]
  (let [{:keys [parameters response] :as definition} (http-actions/resolve-definition action)
        ttl-seconds                                  (http-actions/cache-ttl-seconds definition)]
    (cond-> {:type       "http-action"
             :key        action-name
             :id         id
             :entityId   entity_id
             :name       action-name
             :parameters (into (ordered-map/ordered-map)
                               (comp (remove :hidden)
                                     (map (juxt :slug parameter-schema)))
                               parameters)
             :result     (into (ordered-map/ordered-map)
                               (map (fn [[field-name field]]
                                      [(u/qualified-name field-name) (result-field-schema field)]))
                               (:result response))}
      ttl-seconds (assoc :cache {:ttlSeconds ttl-seconds}))))

(defn- resolved-http-action-schema
  "The [[http-action-schema]] of `action`, or nil with a warning when its definition can't be resolved."
  [action]
  (try
    (http-action-schema action)
    (catch ExceptionInfo e
      (log/warnf "Leaving the HTTP action %s (%s) out of the data app schema: %s"
                 (:name action) (:entity_id action) (ex-message e))
      nil)))

(defn http-action-schemas
  "The schemas of the unarchived HTTP actions with `entity-ids`. An id that names none is skipped, and an action whose
  definition can't be resolved is left out with a warning."
  [entity-ids]
  (keep resolved-http-action-schema (actions/unarchived-http-actions (vec entity-ids))))
