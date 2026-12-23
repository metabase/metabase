(ns metabase.pulse.models.pulse-channel-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.events.test-util :as events.tu]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.pulse.task.send-pulses :as task.send-pulses]
   [metabase.pulse.task.send-pulses-trigger :as task.send-pulses-trigger]
   [metabase.pulse.test-util :as pulse.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.util.cron :as u.cron]
   [metabase.util.malli.registry :as mr]
   [metabase.util.recognitum :as u.rec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest schedule-fits-type?-test
  (doseq [[group args->expected] {"nil"
                                  {[nil nil nil nil]  false
                                   [:foo nil nil nil] false}

                                  "hourly"
                                  {[:hourly nil nil nil] true
                                   [:hourly 12 "abc" nil] true}

                                  "daily"
                                  {[:daily nil nil nil] false
                                   [:daily 35 nil nil] false
                                   [:daily 12 nil nil] true}

                                  "weekly"
                                  {[:weekly nil nil nil] false
                                   [:weekly 12 nil nil] false
                                   [:weekly 12 "blah" nil] false
                                   [:weekly 12 "wed" nil] true}

                                  "monthly"
                                  {[:monthly nil nil nil]     false
                                   [:monthly 12 nil nil]      false
                                   [:monthly 12 "wed" nil]    false
                                   [:monthly 12 nil "abc"]    false
                                   [:monthly 12 nil 123]      false
                                   [:monthly 12 nil :mid]     true
                                   [:monthly 12 nil :first]   true
                                   [:monthly 12 nil :last]    true
                                   [:monthly 12 "mon" :first] true
                                   [:monthly 12 "fri" :last]  true}}
          [args expected]        args->expected]
    (testing group
      (testing (cons 'schedule-fits-type? args)
        (is (= expected
               (pulse.schema/schedule-fits-type? (zipmap [:schedule_type :schedule_hour :schedule_day :schedule_frame] args))))))))

;; helper functions

;; format user details like they would come back for a channel recipient
(defn user-details
  [username]
  (-> (mt/fetch-user username)
      (dissoc :date_joined :last_login :is_superuser :is_qbnewb :locale :tenant_id :is_data_analyst)
      mt/derecordize))

;; create a channel then select its details
(defn- create-channel-then-select!
  [channel]
  (let [pulse (pulse.tu/create-pulse! {:name "pulse" :cards [] :channels [(dissoc channel :pulse_id)]})]
    (-> (t2/select-one :model/PulseChannel :pulse_id (:id pulse))
        (t2/hydrate :recipients)
        (update :recipients #(sort-by :email %))
        (dissoc :id :pulse_id :created_at :updated_at)
        (update :entity_id boolean)
        (m/dissoc-in [:details :emails]))))

(defn- update-channel-then-select!
  [{:keys [id] :as channel}]
  (pulse.tu/update-pulse! {:id       (t2/select-one-fn :pulse_id :model/PulseChannel :id id)
                           :channels [channel]})
  (-> (t2/select-one :model/PulseChannel :id id)
      (t2/hydrate :recipients)
      (dissoc :id :pulse_id :created_at :updated_at)
      (update :entity_id boolean)
      (m/dissoc-in [:details :emails])))

(def default-pulse-channel
  {:enabled        true
   :entity_id      true
   :channel_type   :email
   :schedule_type  :daily
   :schedule_hour  18
   :schedule_day   nil
   :schedule_frame nil
   :recipients     []
   :channel_id     nil})

(deftest create-pulse-channels!-test
  (mt/with-premium-features #{}
    (mt/with-temp [:model/Pulse {:keys [id]}]
      (mt/with-model-cleanup [:model/Pulse]
        (testing "disabled"
          (is (= (merge default-pulse-channel
                        {:enabled false
                         :recipients [(user-details :crowberto)
                                      {:email "foo@bar.com"}
                                      (user-details :rasta)]})
                 (create-channel-then-select!
                  {:pulse_id      id
                   :enabled       false
                   :channel_type  :email
                   :schedule_type :daily
                   :schedule_hour 18
                   :recipients    [{:email "foo@bar.com"}
                                   {:id (mt/user->id :rasta)}
                                   {:id (mt/user->id :crowberto)}]}))))
        (testing "email"
          (is (= (merge default-pulse-channel
                        {:recipients [(user-details :crowberto)
                                      {:email "foo@bar.com"}
                                      (user-details :rasta)]})
                 (create-channel-then-select!
                  {:pulse_id      id
                   :enabled       true
                   :channel_type  :email
                   :schedule_type :daily
                   :schedule_hour 18
                   :recipients    [{:email "foo@bar.com"}
                                   {:id (mt/user->id :rasta)}
                                   {:id (mt/user->id :crowberto)}]}))))
        (testing "slack"
          (is (= (merge default-pulse-channel
                        {:channel_type :slack
                         :schedule_type :hourly :schedule_hour nil
                         :details {:channel "#general"}})
                 (create-channel-then-select!
                  {:pulse_id      id
                   :enabled       true
                   :channel_type  :slack
                   :schedule_type :hourly
                   :details       {:channel "#general"}
                   :recipients    []}))))))))

(deftest update-pulse-channels!-test
  (mt/with-premium-features #{}
    (mt/with-temp [:model/Pulse {pulse-id :id}]
      (testing "simple starting case where we modify the schedule hour and add a recipient"
        (mt/with-temp [:model/PulseChannel {channel-id :id} {:pulse_id pulse-id}]
          (is (= (merge default-pulse-channel
                        {:recipients [{:email "foo@bar.com"}]})
                 (update-channel-then-select!
                  {:id            channel-id
                   :enabled       true
                   :channel_type  :email
                   :schedule_type :daily
                   :schedule_hour 18
                   :recipients    [{:email "foo@bar.com"}]})))))
      (testing "monthly schedules require a schedule_frame and can optionally omit they schedule_day"
        (mt/with-temp [:model/PulseChannel {channel-id :id} {:pulse_id pulse-id}]
          (is (= (merge default-pulse-channel
                        {:recipients     [{:email "foo@bar.com"} (user-details :rasta)]
                         :channel_type   :email
                         :schedule_type  :monthly
                         :schedule_frame :mid
                         :schedule_hour  8})
                 (update-channel-then-select!
                  {:id             channel-id
                   :enabled        true
                   :channel_type   :email
                   :schedule_type  :monthly
                   :schedule_hour  8
                   :schedule_day   nil
                   :schedule_frame :mid
                   :recipients     [{:email "foo@bar.com"} {:id (mt/user->id :rasta)}]})))))
      (testing "weekly schedule should have a day in it, show that we can get full users"
        (mt/with-temp [:model/PulseChannel {channel-id :id} {:pulse_id pulse-id}]
          (is (= (merge default-pulse-channel
                        {:recipients    [{:email "foo@bar.com"} (user-details :rasta)]
                         :channel_type  :email
                         :schedule_type :weekly
                         :schedule_hour 8
                         :schedule_day  "mon"})
                 (update-channel-then-select!
                  {:id            channel-id
                   :enabled       true
                   :channel_type  :email
                   :schedule_type :weekly
                   :schedule_hour 8
                   :schedule_day  "mon"
                   :recipients    [{:email "foo@bar.com"} {:id (mt/user->id :rasta)}]})))))
      (testing "hourly schedules don't require day/hour settings (should be nil), fully change recipients"
        (mt/with-temp [:model/PulseChannel {channel-id :id} {:pulse_id pulse-id, :details {:emails ["foo@bar.com"]}}]
          (u.rec/with-unproven-write [:model/PulseChannelRecipient]
            "test setup: a recipient of the channel"
            (t2/insert! :model/PulseChannelRecipient {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}))
          (is (= (merge default-pulse-channel
                        {:recipients    [(user-details :crowberto)]
                         :channel_type  :email
                         :schedule_type :hourly
                         :schedule_hour nil
                         :schedule_day  nil})
                 (update-channel-then-select!
                  {:id            channel-id
                   :enabled       true
                   :channel_type  :email
                   :schedule_type :hourly
                   :schedule_hour 12
                   :schedule_day  "tue"
                   :recipients    [{:id (mt/user->id :crowberto)}]})))))
      (testing "custom details for channels that need it"
        (mt/with-temp [:model/PulseChannel {channel-id :id} {:pulse_id pulse-id}]
          (is (= (merge default-pulse-channel
                        {:recipients    [{:email "foo@bar.com"} {:email "blah@bar.com"}]
                         :details       {:channel "#metabaserocks"}
                         :channel_type  :email
                         :schedule_type :daily
                         :schedule_hour 12
                         :schedule_day  nil})
                 (update-channel-then-select!
                  {:id            channel-id
                   :enabled       true
                   :channel_type  :email
                   :schedule_type :daily
                   :schedule_hour 12
                   :schedule_day  "tue"
                   :recipients    [{:email "foo@bar.com"} {:email "blah@bar.com"}]
                   :details       {:channel "#metabaserocks"}}))))))))

(deftest update-recipients-test
  (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                 :model/PulseChannel {channel-id :id} {:pulse_id pulse-id}]
    (letfn [(upd-recipients! [recipients]
              (pulse.tu/update-pulse! {:id       pulse-id
                                       :channels [{:id            channel-id
                                                   :enabled       true
                                                   :channel_type  :email
                                                   :schedule_type :daily
                                                   :schedule_hour 9
                                                   :recipients    (map (fn [user-id] {:id user-id}) recipients)}]})
              (t2/select-fn-set :user_id :model/PulseChannelRecipient, :pulse_channel_id channel-id))]
      (doseq [[new-recipients expected] {[]                  nil
                                         [:rasta]            [:rasta]
                                         [:crowberto]        [:crowberto]
                                         [:crowberto :rasta] [:crowberto :rasta]
                                         [:rasta :trashbird] [:rasta :trashbird]}]
        (testing new-recipients
          (is (= (not-empty (set (map mt/user->id expected)))
                 (upd-recipients! (map mt/user->id new-recipients)))))))))

(deftest inactive-users-test
  (testing "Inactive users shouldn't get Pulses"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Pulse                  {pulse-id :id} {}
                     :model/PulseChannel           {channel-id :id :as channel} {:pulse_id pulse-id
                                                                                 :details  {:emails ["cam@test.com"]}}
                     :model/User                  {inactive-user-id :id} {:is_active false}
                     :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id inactive-user-id}
                     :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}
                     :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :lucky)}]
        (is (= (cons
                {:email "cam@test.com"}
                (sort-by
                 :id
                 [{:id          (mt/user->id :lucky)
                   :email       "lucky@metabase.com"
                   :first_name  "Lucky"
                   :last_name   "Pigeon"
                   :common_name "Lucky Pigeon"}
                  {:id          (mt/user->id :rasta)
                   :email       "rasta@metabase.com"
                   :first_name  "Rasta"
                   :last_name   "Toucan"
                   :common_name "Rasta Toucan"}]))
               (:recipients (t2/hydrate channel :recipients))))))))

(defn pulse->trigger-info
  [pulse-id schedule-map pc-ids]
  {:key      (.getName ^org.quartz.TriggerKey (#'task.send-pulses-trigger/send-pulse-trigger-key pulse-id schedule-map))
   :schedule (u.cron/schedule-map->cron-string schedule-map)
   :priority 6
   :data     {"pulse-id"    pulse-id
              "channel-ids" (set pc-ids)}})

(def daily-at-6pm
  {:schedule_type  "daily"
   :schedule_hour  18
   :schedule_day   nil
   :schedule_frame nil})

(def daily-at-7pm
  {:schedule_type  "daily"
   :schedule_hour  19
   :schedule_day   nil
   :schedule_frame nil})

(defn send-pulse-triggers
  [pulse-id & {:keys [additional-keys]}]
  (->> (task/job-info task.send-pulses-trigger/send-pulse-job-key)
       :triggers
       (map #(select-keys % (concat [:key :schedule :data :priority] additional-keys)))
       (filter #(or (nil? pulse-id) (= pulse-id (get-in % [:data "pulse-id"]))))
       set))

(defmacro with-send-pulse-setup!
  [& body]
  `(mt/with-temp-scheduler!
     (task/init! ::task.send-pulses/SendPulses)
     ~@body))

(defn- channels-of
  "The channels of the Pulse with `pulse-id`, hydrated as a read of the Pulse gives them."
  [pulse-id]
  (vec (:channels (models.pulse/retrieve-pulse pulse-id))))

(defn- create-pulse-channels!
  "Add each of the PulseChannels `rows` to the Pulse its `:pulse_id` names, through a write of that Pulse, and return
  the new channels in order."
  [rows]
  (vec (for [{:keys [pulse_id] :as row} rows
             :let [before (into #{} (map :id) (channels-of pulse_id))]]
         (do (pulse.tu/update-pulse! {:id pulse_id :channels (conj (channels-of pulse_id) (dissoc row :pulse_id))})
             (first (remove (comp before :id) (t2/select :model/PulseChannel :pulse_id pulse_id {:order-by [[:id :asc]]})))))))

(defn- update-channel-schedule!
  "Update the PulseChannel `pc-id` of `channel-type` to `schedule`, enabled or not, through a write of its Pulse."
  [pc-id channel-type schedule enabled?]
  (let [pulse-id (t2/select-one-fn :pulse_id :model/PulseChannel :id pc-id)]
    (pulse.tu/update-pulse! {:id       pulse-id
                             :channels (mapv (fn [channel]
                                               (if (= pc-id (:id channel))
                                                 (merge channel
                                                        {:channel_type   channel-type
                                                         :enabled        enabled?
                                                         :schedule_day   nil
                                                         :schedule_frame nil}
                                                        (update schedule :schedule_type keyword))
                                                 channel))
                                             (channels-of pulse-id))})))

(deftest e2e-single-pc-trigger-test
  (with-send-pulse-setup!
    (mt/with-temp [:model/Pulse {pulse-id :id} {}]
      (mt/with-model-cleanup [:model/PulseChannel]
        (let [pc-id (:id (first (create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                                 :channel_type :email
                                                                 :enabled      true}
                                                                daily-at-6pm)])))]
          (testing "Creating a PulseChannel will creates a trigger"
            (is (= #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id])}
                   (send-pulse-triggers pulse-id))))
          (testing "updating the schedule of a trigger will remove it from the existing trigger and create a new one"
            (update-channel-schedule! pc-id :email daily-at-7pm true)
            (is (=? #{(pulse->trigger-info pulse-id daily-at-7pm [pc-id])}
                    (send-pulse-triggers pulse-id))))
          (testing "disable PC will delete its trigger"
            (update-channel-schedule! pc-id :email daily-at-7pm false)
            (is (empty? (send-pulse-triggers pulse-id))))
          (testing "reenable PC will add its trigger"
            (update-channel-schedule! pc-id :email daily-at-7pm true)
            (is (=? #{(pulse->trigger-info pulse-id daily-at-7pm [pc-id])}
                    (send-pulse-triggers pulse-id))))
          (testing "remove the trigger if PC is deleted"
            (pulse-channel/delete-pulse-channels! [pc-id])
            (is (empty? (send-pulse-triggers pulse-id)))))))))

(deftest e2e-multiple-pcs-test
  (with-send-pulse-setup!
    (mt/with-temp [:model/Pulse {pulse-id :id} {}]
      (mt/with-model-cleanup [:model/PulseChannel]
        (let [pc-id-1 (:id (first (create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                                   :channel_type :email
                                                                   :enabled      true}
                                                                  daily-at-6pm)])))]
          (testing "pc 1 will have its own channel to start with"
            (is (=? #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id-1])}
                    (send-pulse-triggers pulse-id))))
          (testing "add a new pc with the same time will update the existing trigger"
            (let [pc-id-2 (:id (first (create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                                       :channel_type :slack
                                                                       :enabled      true}
                                                                      daily-at-6pm)])))]
              (is (=? #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id-1 pc-id-2])}
                      (send-pulse-triggers pulse-id)))
              (pulse-channel/delete-pulse-channels! [pc-id-2])
              (testing "deleting channel-2 should remove the id, but keep the existing trigger"
                (is (=? #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id-1])}
                        (send-pulse-triggers pulse-id))))))
          (testing "add a new pc then change its schedule"
            (let [pc-id-2 (:id (first (create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                                       :channel_type :slack
                                                                       :enabled      true}
                                                                      daily-at-6pm)])))]
              (is (=? #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id-1 pc-id-2])}
                      (send-pulse-triggers pulse-id)))
              (testing "change schedule of a trigger will remove it from the existing trigger and create a new one"
                (update-channel-schedule! pc-id-2 :slack daily-at-7pm true)
                (is (=? #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id-1])
                          (pulse->trigger-info pulse-id daily-at-7pm [pc-id-2])}
                        (send-pulse-triggers pulse-id))))
              (testing "change it back to the original schedule will remove the trigger and update channel-ids of the existing one"
                (update-channel-schedule! pc-id-2 :slack daily-at-6pm true)
                (is (=? #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id-1 pc-id-2])}
                        (send-pulse-triggers pulse-id)))))))))))

(defn- channel-row
  "A PulseChannel row with every schedule column, nil unless `overrides` sets it."
  [overrides]
  (merge {:id 1 :channel_type :email :schedule_type :daily :schedule_hour 8 :schedule_day nil :schedule_frame nil} overrides))

(deftest ^:parallel channel-schema-test
  (doseq [[testing-name overrides] {"channel type that does not exist"       {:channel_type :sms}
                                    "schedule type that does not exist"      {:schedule_type :yearly}
                                    "hour past end of day"                   {:schedule_type :daily, :schedule_hour 24}
                                    "details with key no channel has"        {:details {:bogus true}}
                                    "details with emails that is not a list" {:details {:emails "a@example.com"}}}]
    (testing testing-name
      (is (not (mr/validate ::pulse.schema/pulse-channel.update (channel-row overrides)))))))

(deftest refused-schedule-changes-no-channel-and-no-trigger-test
  (with-send-pulse-setup!
    (mt/with-temp [:model/Pulse {pulse-id :id} {}]
      (let [pc-id    (:id (first (create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                                  :channel_type :email
                                                                  :enabled      true
                                                                  :recipients   [{:id (mt/user->id :rasta)}]}
                                                                 daily-at-6pm)])))
            channel  (fn [schedule]
                       (merge {:id pc-id :enabled true :channel_type :email :recipients [{:id (mt/user->id :rasta)}]}
                              schedule))
            row      #(mt/derecordize (t2/select-one [:model/PulseChannel :schedule_type :schedule_hour :schedule_day
                                                      :schedule_frame]
                                                     :id pc-id))
            before   (row)
            triggers (send-pulse-triggers pulse-id)]
        (testing "premise: the channel has its trigger"
          (is (= #{(pulse->trigger-info pulse-id daily-at-6pm [pc-id])} triggers)))
        (testing "an update to a monthly schedule without a frame is refused"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The schedule doesn't fit its type\."
                                (pulse.tu/update-pulse! {:id       pulse-id
                                                         :channels [(channel {:schedule_type :monthly :schedule_hour 8})]})))
          (testing "and changes neither the channel nor its trigger"
            (is (= before (row)))
            (is (= triggers (send-pulse-triggers pulse-id)))))
        (testing "control: an update to a schedule that fits its type moves the trigger"
          (pulse.tu/update-pulse! {:id pulse-id :channels [(channel daily-at-7pm)]})
          (is (= #{(pulse->trigger-info pulse-id daily-at-7pm [pc-id])} (send-pulse-triggers pulse-id))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (with-send-pulse-setup!
    (mt/with-model-cleanup [:model/Pulse :model/PulseChannel :model/PulseChannelRecipient]
      (let [row      (fn [i]
                       {:channel_type  (if (even? i) :email :slack)
                        :schedule_type :daily
                        :schedule_hour 18
                        :enabled       true
                        :details       (if (even? i) {} {:channel "#general"})
                        :recipients    (if (even? i) [{:id (mt/user->id :rasta)} {:email "foo@bar.com"}] [])})
            pulses!  (fn [n] (pulse.tu/create-pulses! (for [i (range n)]
                                                        {:name (mt/random-name) :cards [] :channels [(row i)]})))]
        (testing "creating PulseChannels, one for each Pulse"
          (let [counted (fn [n]
                          (let [ids  (mapv :id (pulse.tu/create-pulses! (for [_ (range n)]
                                                                          {:name (mt/random-name) :cards [] :channels []})))
                                rows (vec (map-indexed (fn [i id] (assoc (row i) :pulse_id id)) ids))]
                            (events.tu/statement-count!
                             #(pulse.tu/without-proof (pulse-channel/create-pulse-channels! rows)))))]
            (counted 2)
            (is (= (counted 2) (counted 6)))))
        (testing "updating PulseChannels, some of them with other recipients and some left as they are"
          (let [counted (fn [n]
                          (let [pulse   (pulse.tu/create-pulse! {:name     (mt/random-name)
                                                                 :cards    []
                                                                 :channels (mapv (fn [_] (row 0)) (range n))})
                                updates (vec (map-indexed (fn [i {:keys [id channel_type]}]
                                                            {:id            id
                                                             :channel_type  channel_type
                                                             :schedule_type :daily
                                                             :schedule_hour (if (even? i) 18 7)
                                                             :enabled       true
                                                             :details       {}
                                                             :recipients    (if (even? i)
                                                                              [{:id (mt/user->id :rasta)} {:email "foo@bar.com"}]
                                                                              [{:id (mt/user->id :lucky)}])})
                                                          (:channels pulse)))]
                            (events.tu/statement-count!
                             #(pulse.tu/without-proof (pulse-channel/update-pulse-channels! updates)))))]
            (counted 2)
            (is (= (counted 2) (counted 6)))))
        (testing "enabling and disabling the PulseChannels of Pulses, some of them already in that state"
          (let [enable!  (fn [ids enabled?]
                           (pulse.tu/without-proof (pulse-channel/set-pulse-channels-enabled! ids enabled?)))
                counted  (fn [n enabled?]
                           (let [ids (mapv :id (pulses! n))]
                             (enable! (vec (take-nth 2 ids)) (not enabled?))
                             (events.tu/statement-count! #(enable! ids enabled?))))]
            (counted 2 true)
            (is (= (counted 2 true) (counted 6 true)))
            (is (= (counted 2 false) (counted 6 false)))))
        (testing "deleting PulseChannels"
          (let [counted (fn [n]
                          (let [ids (t2/select-pks-vec :model/PulseChannel :pulse_id [:in (mapv :id (pulses! n))])]
                            (events.tu/statement-count! #(pulse-channel/delete-pulse-channels! ids))))]
            (counted 2)
            (is (= (counted 2) (counted 6)))))))))

(defn do-with-dashboard-subscription!
  "Rasta subscribes, through the API, to a new Dashboard with one Card, by email at 9:00 each day to `recipients`, in a
  scheduler. Calls `f` with the `:pulse-id` of the subscription, its `:channel`, as an update takes it, and
  `:subscribe!`, which makes another subscription like it and returns the response. Every row is committed, so that
  another connection sees it."
  [recipients f]
  (mt/test-helpers-set-global-values!
    (with-send-pulse-setup!
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Card          {card-id :id}      {}
                       :model/Dashboard     {dashboard-id :id} {}
                       :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id :card_id card-id}]
          (let [channel    {:channel_type "email" :enabled true :schedule_type "daily" :schedule_hour 9 :recipients recipients}
                subscribe! (fn []
                             (mt/user-http-request-full-response
                              :rasta :post "pulse"
                              {:name         "Subscription"
                               :dashboard_id dashboard-id
                               :cards        [{:id                card-id
                                               :include_csv       false
                                               :include_xls       false
                                               :dashboard_card_id dashcard-id}]
                               :channels     [channel]}))
                pulse-id   (get-in (subscribe!) [:body :id])
                channel-id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)]
            (f {:pulse-id pulse-id :channel (assoc channel :id channel-id) :subscribe! subscribe!})))))))

(defn- trigger-schedules
  "The cron schedules of the send triggers of the Pulse with `pulse-id`."
  [pulse-id]
  (mapv :schedule (send-pulse-triggers pulse-id)))

(defn- update-status!
  "The status of Rasta's update of the subscription `pulse-id` with `body`."
  [pulse-id body]
  (:status (mt/user-http-request-full-response :rasta :put (str "pulse/" pulse-id) body)))

(deftest new-schedule-of-disabled-channel-adds-no-trigger-test
  (let [at-15    (fn [channel] (assoc channel :schedule_hour 15))
        disabled (fn [channel] (assoc channel :enabled false))
        after!   (fn [& bodies]
                   (do-with-dashboard-subscription!
                    [{:id (mt/user->id :rasta)}]
                    (fn [{:keys [pulse-id channel]}]
                      (doseq [body bodies]
                        (is (= 200 (update-status! pulse-id (body channel)))))
                      (assoc (into {} (t2/select-one [:model/PulseChannel :enabled :schedule_hour] :pulse_id pulse-id))
                             :triggers (trigger-schedules pulse-id)))))]
    (testing "control: a new schedule of an enabled channel moves its trigger"
      (is (= {:enabled true :schedule_hour 15 :triggers ["0 0 15 * * ? *"]}
             (after! (fn [channel] {:channels [(at-15 channel)]})))))
    (testing "control: a channel that is disabled at its old schedule has no trigger"
      (is (= {:enabled false :schedule_hour 9 :triggers []}
             (after! (fn [channel] {:channels [(disabled channel)]})))))
    (testing "a disabled channel that gets a new schedule has no trigger"
      (is (= {:enabled false :schedule_hour 15 :triggers []}
             (after! (fn [channel] {:channels [(disabled channel)]})
                     (fn [channel] {:channels [(at-15 (disabled channel))]})))))
    (testing "an archive that also gives a new schedule leaves no trigger"
      (is (= {:enabled false :schedule_hour 15 :triggers []}
             (after! (fn [channel] {:archived true :channels [(at-15 channel)]})))))))

(deftest archive-that-names-the-channels-switches-them-test
  (testing "an update that archives or restores a subscription and also names its channels stores them off or on to match"
    (do-with-dashboard-subscription!
     [{:id (mt/user->id :rasta)}]
     (fn [{:keys [pulse-id channel]}]
       (doseq [[archived? triggers] [[true []] [false ["0 0 9 * * ? *"]]]]
         (testing (str "archived " archived?)
           (is (= 200 (update-status! pulse-id {:archived archived? :channels [(assoc channel :enabled archived?)]})))
           (is (= {:enabled (not archived?) :triggers triggers}
                  {:enabled  (t2/select-one-fn :enabled :model/PulseChannel :pulse_id pulse-id)
                   :triggers (trigger-schedules pulse-id)}))))))))
