(ns metabase.pulse.events-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.pulse.events :as pulse.events]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.recognitum :as u.rec]
   [toucan2.core :as t2]))

(deftest dashboard-writes-sync-subscriptions-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Before"}
                 :model/Card      {card-id :id}      {}
                 :model/Pulse     {pulse-id :id}     {:dashboard_id dashboard-id}]
    (testing "renaming the dashboard renames its subscriptions"
      (dashboard/update-dashboards! [{:id dashboard-id :name "After"}])
      (is (= "After" (t2/select-one-fn :name :model/Pulse :id pulse-id))))
    (testing "adding a dashcard adds its card to the subscriptions"
      (dashboard/update-dashboard! dashboard-id {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]})
      (is (= [card-id] (t2/select-fn-vec :card_id :model/PulseCard :pulse_id pulse-id))))))

(defn- sync-statement-count!
  "The number of statements that the subscription sync makes after `dashboard-count` Dashboards, each with a
  subscription, are renamed."
  [dashboard-count]
  (let [dashboards (t2/insert-returning-instances! :model/Dashboard
                                                   (vec (for [i (range dashboard-count)]
                                                          (assoc (mt/with-temp-defaults :model/Dashboard)
                                                                 :name (str "Before " i)))))]
    (try
      (u.rec/with-unproven-write [:model/Pulse]
        "test setup: one subscription of each dashboard, written as rows"
        (t2/insert! :model/Pulse
                    (vec (for [{:keys [id name]} dashboards]
                           (assoc (mt/with-temp-defaults :model/Pulse) :dashboard_id id :name name)))))
      (let [changes (vec (for [{:keys [id] :as before} dashboards]
                           (do
                             (t2/update! :model/Dashboard :id id {:name (str "After " id)})
                             {:previous-object before
                              :object          (t2/select-one :model/Dashboard :id id)})))]
        (u/prog1 (t2/with-call-count [call-count]
                   (#'pulse.events/sync-subscriptions! {:changes changes :user-id nil})
                   (call-count))
          (is (= (sort (map #(str "After " (:id %)) dashboards))
                 (sort (t2/select-fn-vec :name :model/Pulse :dashboard_id [:in (map :id dashboards)]))))))
      (finally
        (t2/delete! :model/Pulse :dashboard_id [:in (map :id dashboards)])
        (t2/delete! :model/Dashboard :id [:in (map :id dashboards)])))))

(deftest renaming-dashboards-syncs-subscriptions-in-fixed-statements-test
  (testing "the subscription sync makes the same number of statements for 2 and for 6 renamed Dashboards"
    (sync-statement-count! 1)
    (is (= (sync-statement-count! 2) (sync-statement-count! 6)))))

(deftest sync-handles-events-with-more-rows-than-one-batch-test
  (testing "every Dashboard of an event larger than one batch gets its subscriptions renamed"
    (let [unbatched (sync-statement-count! 5)]
      (mt/with-partition-size 2
        (is (< unbatched (sync-statement-count! 5)))))))

(defn- save-blank-named-dashboard!
  "Save a new description of a dashboard whose stored name is blank, through the API. When `subscription-name` is not nil,
  the dashboard has a subscription of that name. Returns the response's `:status` and its `:message` when it is an error,
  the stored `:description`, and the `:subscription` name stored after the save."
  [subscription-name]
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                 :model/Pulse     {pulse-id :id}     {:dashboard_id (when subscription-name dashboard-id)
                                                      :name         (or subscription-name "Not of this dashboard")}]
    ;; the API refuses a blank name
    (t2/query-one {:update :report_dashboard :set {:name " "} :where [:= :id dashboard-id]})
    ;; no function schema is enforced in production
    (let [{:keys [status body]} (mu/disable-enforcement
                                  (mt/user-http-request-full-response
                                   :crowberto :put (str "dashboard/" dashboard-id) {:description "Saved"}))]
      (cond-> {:status       status
               :description  (t2/select-one-fn :description :model/Dashboard :id dashboard-id)
               :subscription (t2/select-one-fn :name :model/Pulse :id pulse-id)}
        (not= 200 status) (assoc :message (:message body))))))

(deftest dashboard-with-blank-stored-name-can-be-saved-test
  (testing "control: a dashboard with a blank stored name and no subscription can be saved"
    (is (= {:status 200 :description "Saved" :subscription "Not of this dashboard"}
           (save-blank-named-dashboard! nil))))
  (testing "a dashboard with a blank stored name can be saved when its subscription has another name, which stays"
    (is (= {:status 200 :description "Saved" :subscription "Weekly report"}
           (save-blank-named-dashboard! "Weekly report")))))

(deftest failed-dashboard-sync-does-not-fail-the-dashboard-save-test
  (testing "a question added to a dashboard with a blank stored name is saved, and is added to its subscription, whose
            name stays"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name " "}
                   :model/Card      {card-id :id}      {}
                   :model/Pulse     {pulse-id :id}     {:dashboard_id dashboard-id :name "Weekly report"}]
      ;; no function schema is enforced in production
      (is (= 200 (:status (mu/disable-enforcement
                            (mt/user-http-request-full-response
                             :crowberto :put (str "dashboard/" dashboard-id)
                             {:dashcards [{:id -1 :card_id card-id :row 0 :col 0 :size_x 4 :size_y 4}]})))))
      (is (= "Weekly report" (t2/select-one-fn :name :model/Pulse :id pulse-id)))
      (is (= [card-id] (t2/select-fn-vec :card_id :model/PulseCard :pulse_id pulse-id))))))
