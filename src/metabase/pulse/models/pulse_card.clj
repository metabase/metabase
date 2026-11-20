(ns metabase.pulse.models.pulse-card
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.audit-app.core :as audit]
   [metabase.change-log.core :as change-log]
   [metabase.eid-translation.spec :as eid-translation]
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

;;; ------------------------------------------------- Persistence Functions -------------------------------------------------

(defn next-position-for
  "Return the next available `pulse_card.position` for the given `pulse`"
  [pulse-id]
  {:pre [(integer? pulse-id)]}
  (-> (pulse.db/max-pulse-card-position pulse-id)
      :max
      (some-> inc)
      (or 0)))

;;; ------------------------------------------------------- Specs --------------------------------------------------------

(defmethod events/spec :model/PulseCard
  [_model]
  {:create :event/pulse-card-create
   :update :event/pulse-card-update
   :delete :event/pulse-card-delete})

(defmethod app-db-copy/spec :model/PulseCard [_model]
  {:skip? false})

(defmethod change-log/spec :model/PulseCard [_model]
  {:track [:pulse_id :card_id :position :include_csv :include_xls :dashboard_card_id :entity_id :format_rows
           :pivot_results]
   :skip  []})

(defmethod audit/spec :model/PulseCard [_model]
  {:track          []
   :track-redacted [:card_id :dashboard_card_id :format_rows :include_csv :include_xls :pivot_results :position
                    :pulse_id]
   :skip           [:entity_id]
   :parent         {:model :model/Pulse, :key :pulse_id}})

(defmethod eid-translation/spec :model/PulseCard [_model]
  {:names [:pulse-card]})
