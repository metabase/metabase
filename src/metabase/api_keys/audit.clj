(ns metabase.api-keys.audit
  "What the audit spec of an API Key needs beyond its columns."
  (:require
   [metabase.util.events :as u.events]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn hydrate
  "The API Key `rows` with the Permissions Group each belongs to as `:group`, loaded together."
  [rows]
  (vec (t2/hydrate (vec rows) :group)))

(defn details
  "The details to store for the API Key `row` beside its columns: the Permissions Group it belongs to, as the writer saw
  it before the write when the `event` is of the key before it, and its scope when it has one."
  [row {:keys [context previous-object]}]
  (let [previous-group (get-in context [:details :previous-group])]
    (cond-> {:group (if (and previous-group (identical? row previous-object))
                      previous-group
                      (:group row))}
      (:scope row) (assoc :scope (:scope row)))))

(defn update-topic
  "The topic to store for the update `event` of an API Key: none for a pause or a resume, which record their own rows,
  and its regeneration when the update changes its prefix."
  [event]
  (cond
    (u.events/changed? event :paused_at)  nil
    (u.events/changed? event :key_prefix) :api-key-regenerate
    :else                                 :api-key-update))

(defn- pause-changed?
  [{:keys [previous-object] :as event}]
  (and (some? previous-object)
       (u.events/changed? event :paused_at)))

(defn paused?
  "Whether `event` pauses an API Key."
  [{:keys [object] :as event}]
  (and (pause-changed? event)
       (some? (:paused_at object))))

(defn resumed?
  "Whether `event` resumes an API Key."
  [{:keys [object] :as event}]
  (and (pause-changed? event)
       (nil? (:paused_at object))))

(defn moment-details
  "Audit details for pause or resume `events`: each key's name."
  [events]
  (mapv (fn [{:keys [object]}] {:name (:name object)}) events))
