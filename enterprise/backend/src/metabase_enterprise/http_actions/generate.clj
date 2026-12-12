(ns metabase-enterprise.http-actions.generate
  "The YAML files of HTTP actions and services as Metabase writes them, from their definitions, checked as a save checks
  them, so that remote sync finds the files unchanged once a pull reads them."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.http-actions.definition :as definition]
   [metabase-enterprise.http-actions.resolve :as resolve]
   [metabase-enterprise.http-actions.schema :as http-actions.schema]
   [metabase.actions.core :as actions]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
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

(defn- checked-entity
  "`{:entity e}`, `e` being what [[unresolved-entity]] gives for `definition`, or `{:refusal e}`, `e` being the 400 it
  throws. Any other exception passes through."
  [definition]
  (try
    {:entity (unresolved-entity definition)}
    (catch ExceptionInfo e
      (if (= 400 (:status-code (ex-data e)))
        {:refusal e}
        (throw e)))))

(defn- file-name
  "The name of the file an export writes `exported`, an exported HTTP action, to in its collection's directory."
  [exported]
  ;; a namer of its own, as one namer keeps the names it gives out unique, where two that are the same are refused
  (last (str/split (first (serialization/entity-file-paths (serialization/file-namer) [exported])) #"/")))

(defn- shared-value-errors
  "The message `message` gives of each export name in `export-name->value` whose value another one has too, by export
  name."
  [export-name->value message]
  (into (sorted-map)
        (for [[value export-names] (group-by export-name->value (keys export-name->value))
              :when (next export-names)
              export-name export-names]
          [export-name (message value)])))

(mu/defn files :- [:sequential [:map {:closed true}
                                [:path     ms/NonBlankString]
                                [:contents :string]
                                [:status   ::actions.schema/http-action.status]]]
  "The YAML file of each HTTP action in `definitions`, its definition by its export name, in the data app's collection
  with the entity id `collection-entity-id`, sorted by `:path`: its name in the collection's directory, its text as an
  export writes it once a pull reads it, and whether it can run on this instance (see [[resolve/statuses]]). Throws a
  400 whose `:errors` name each export a save refuses, or whose entity id or file another export's has too. Reads the
  services of all of them at once."
  [collection-entity-id :- ms/NanoIdString
   definitions          :- [:map-of [:or :string :keyword] :map]]
  (let [export-names (mapv u/qualified-name (keys definitions))
        checked      (mapv checked-entity (vals definitions))
        resolvable   (into [] (keep-indexed (fn [i {:keys [entity]}] (when entity [i entity]))) checked)
        unresolved   (zipmap (map first resolvable) (resolve/refusals (mapv second resolvable) false))
        errors       (into (sorted-map)
                           (keep-indexed (fn [i {:keys [refusal]}]
                                           (when-let [e (or refusal (unresolved i))]
                                             [(export-names i) (ex-message e)])))
                           checked)]
    (when (seq errors)
      (throw (refusal (tru "These HTTP action definitions are invalid:") errors)))
    (let [entities (mapv :entity checked)
          ;; an import keeps one entity per entity id, so it would drop all but one of them without a word
          _        (when-let [shared (not-empty (shared-value-errors (zipmap export-names (map :entity_id entities))
                                                                     #(tru "Its entity id, {0}, is another action''s too." %)))]
                     (throw (refusal (tru "These HTTP actions would share an entity id:") shared)))
          ;; the collection is written as it is, and the file's name doesn't depend on it
          exported (mapv #(assoc % :collection_id collection-entity-id) (as-exported :model/Action entities))
          paths    (mapv file-name exported)]
      (when-let [shared (not-empty (shared-value-errors (zipmap export-names paths)
                                                        #(tru "Its file, {0}, is another action''s too." %)))]
        (throw (refusal (tru "These HTTP actions would share a file:") shared)))
      (sort-by :path (map (fn [path exported status]
                            {:path path :contents (serialization/entity-yaml exported) :status status})
                          paths exported (resolve/statuses entities))))))
