(ns metabase-enterprise.http-actions.generate
  "The YAML files of HTTP actions and services as Metabase writes them, from their definitions, checked as a save checks
  them, so that remote sync finds the files unchanged once a pull reads them."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.actions.core :as actions]
   [metabase.api.common :as api]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn refusal
  "A 400 with `errors`, messages by key, and `message` followed by them."
  [message errors]
  (ex-info (str message " " (actions/errors-summary errors)) {:status-code 400 :errors errors}))

(defn check-entity
  "Throws a 400 unless a pull takes `entity`, an entity of `model`, as it is: with no key it would drop, and as the spec
  of `model` accepts it."
  [model entity]
  (let [external (serialization/external-entity model entity)
        dropped  (remove (set (keys external)) (keys entity))]
    (api/check-400 (empty? dropped)
                   (tru "A pull would drop {0}." (str/join ", " (sort (map u/qualified-name dropped)))))
    (try
      (serialization/check-entity model external)
      (catch ExceptionInfo e
        (throw (ex-info (ex-message e) {:status-code 400} e))))))

(defn as-exported
  "The entities an export writes once a pull reads `entities`, entities of `model`: the import and export transforms of
  a pull and the export after it, without saving the rows in between."
  [model entities]
  (let [exported (serialization/export-batch model (serialization/import model entities))]
    (when-let [e (some #(when (instance? Throwable %) %) exported)]
      (throw e))
    exported))

(defn- unresolved-entity
  "The entity of the HTTP action that `definition` defines, as a pull reads its file, checked but against its service.
  Throws a 400 for a definition [[http-actions.schema/http-action.definition]] refuses, one of another type of action,
  one without an entity id, and one a pull would change."
  [definition]
  (let [entity (assoc definition :serdes/meta [{:model "Action"}])]
    (when-let [problems (seq (definition/schema-problems ::http-actions.schema/http-action.definition definition []))]
      (throw (refusal (tru "The HTTP action definition is invalid:") (definition/errors problems))))
    (api/check-400 (actions/http-type? entity)
                   (tru "The definition isn''t an HTTP action: its type isn''t http_action."))
    ;; a pull would give an action without one a new entity id each time, so its file would never match git
    (api/check-400 (some? (:entity_id entity)) (tru "An HTTP action definition needs an entity_id."))
    (check-entity :model/Action entity)
    entity))

(defn definition-entity
  "The entity of the HTTP action that `definition` defines, as a pull reads its file. Throws a 400 for a definition
  [[http-actions.schema/http-action.definition]] refuses, one of another type of action, one without an entity id, and
  one a save refuses."
  [definition]
  (let [entity (unresolved-entity definition)]
    (resolve/validate! [entity] false)
    entity))
