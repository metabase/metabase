(ns metabase.notification.permissions
  "What the current user may do with the content that a notification sends."
  (:require
   [medley.core :as m]
   [metabase.models.interface :as mi]
   [metabase.notification.db :as notification.db]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]))

(set! *warn-on-reflection* true)

(defn may-subscribe?
  "Whether the current user holds the subscription permission, where advanced permissions ask for it."
  []
  (or (not (premium-features/enable-advanced-permissions?))
      (perms/current-user-has-application-permissions? :subscription)))

(defn payload-readable-fn
  "A function of a notification, whether the current user can read its payload, with the Cards of the payloads of
  `notifications` read together."
  [notifications]
  (let [card-ids            (into #{}
                                  (comp (filter #(= :notification/card (:payload_type %)))
                                        (keep #(-> % :payload :card_id)))
                                  notifications)
        readable-cards      (into #{} (map :id) (when (seq card-ids) (mi/readable (notification.db/cards card-ids))))
        dashboard-ids       (into #{}
                                  (comp (filter #(= :notification/dashboard (:payload_type %)))
                                        (keep #(-> % :payload :dashboard_id)))
                                  notifications)
        readable-dashboards (into #{} (map :id)
                                  (when (and (seq dashboard-ids) (not (mi/superuser?)))
                                    (mi/readable (notification.db/dashboards dashboard-ids))))]
    (fn [notification]
      (case (:payload_type notification)
        :notification/card
        (contains? readable-cards (-> notification :payload :card_id))

        ;; a payload that is missing (no notification_dashboard row) is readable by a superuser only
        :notification/dashboard
        (or (mi/superuser?)
            (contains? readable-dashboards (-> notification :payload :dashboard_id)))

        :notification/system-event
        (mi/superuser?)

        :notification/testing
        true))))

(defn dashcards-permitted?
  "Whether the current user can read the Card of each of `dashcards`, and download the results of those that attach
  a CSV or XLSX, the Cards read together."
  [dashcards]
  (let [card-ids (into #{} (keep :card_id) dashcards)]
    (or (empty? card-ids)
        (let [cards    (notification.db/cards card-ids)
              readable (mi/readable cards)
              id->card (m/index-by :id cards)
              queries  (into [] (comp (filter #(or (:include_csv %) (:include_xls %)))
                                      (map #(:dataset_query (id->card (:card_id %)))))
                             dashcards)]
          (and (= (count readable) (count card-ids))
               (every? #(and % (not= % :no))
                       (perms/download-perms-levels queries (mi/current-user-id))))))))
