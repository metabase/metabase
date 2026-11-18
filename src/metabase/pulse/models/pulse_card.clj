(ns metabase.pulse.models.pulse-card
  (:require
   [metabase.events.core :as events]
   [metabase.pulse.db :as pulse.db]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; ------------------------------------------------------- Setup --------------------------------------------------------

(methodical/defmethod t2/table-name :model/PulseCard [_model] :pulse_card)

(doto :model/PulseCard
  (derive :metabase/model)
  (derive :hook/entity-id)
  (derive :hook/events))

(defmethod events/spec :model/PulseCard
  [_model]
  {:create :event/pulse-card-create
   :update :event/pulse-card-update
   :delete :event/pulse-card-delete})

;;; ------------------------------------------------- Persistence Functions -------------------------------------------------

(defn next-position-for
  "Return the next available `pulse_card.position` for the given `pulse`"
  [pulse-id]
  {:pre [(integer? pulse-id)]}
  (-> (pulse.db/max-pulse-card-position pulse-id)
      :max
      (some-> inc)
      (or 0)))
