(ns metabase-enterprise.http-actions.events
  "Keep a secret or variable for every name that HTTP actions use as they are created, updated and deleted."
  (:require
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.actions.core :as actions]
   [metabase.events.core :as events]
   [metabase.util.events :as u.events]
   [methodical.core :as methodical]))

(set! *warn-on-reflection* true)

(events/derive! ::event :metabase/event)
(doseq [topic [:event/action-create :event/action-update :event/action-delete]]
  (events/derive! topic ::event))

(methodical/defmethod events/publish-event! ::event
  "Keep a row for every name that HTTP actions use once HTTP actions change. A delete event comes before the delete, so
  the HTTP actions it deletes are left out."
  [topic event]
  (when-let [http-actions (not-empty (filterv #(actions/http-type? (or (:object %) (:previous-object %)))
                                              (u.events/row-events topic event)))]
    (http-request/sync-used-names! (if (= topic :event/action-delete)
                                     {:actions (into #{} (map :id) http-actions)}
                                     {}))))
