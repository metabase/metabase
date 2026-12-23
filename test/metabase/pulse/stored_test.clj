(ns metabase.pulse.stored-test
  (:require
   [clojure.test :refer :all]
   [metabase.pulse.stored :as stored]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rek]))

(def ^:private schedule-message
  (str "The schedule doesn't fit its type. A daily schedule needs an hour. A weekly schedule needs an hour and a day. "
       "A monthly schedule needs an hour and a frame, and takes no day when the frame is \"mid\"."))

(defn- passes? [draft]
  (true? (rek/check draft rek/every)))

(deftest ^:parallel not-null-columns-refuse-nil-test
  (testing "a column the app DB declares NOT NULL refuses nil"
    (let [card    {:pulse_id 1 :card_id 1 :dashboard_card_id 2 :position 0}
          channel {:channel_type "email" :schedule_type "hourly" :enabled true :recipients []}
          pulse   {:creator_id 1 :name "A subscription" :cards [{:id 1}] :channels [channel]}]
      (testing "control: a card the dashboard-update event adds, and a subscription"
        (is (passes? (stored/synced-cards-draft [card])))
        (is (passes? (stored/stored-pulse-draft pulse))))
      (testing "a card the dashboard-update event adds without a card id"
        (is (not (passes? (stored/synced-cards-draft [(assoc card :card_id nil)])))))
      (testing "a subscription card without a card id"
        (is (not (passes? (stored/stored-pulse-draft (assoc pulse :cards [{:id nil}]))))))
      (testing "a subscription without a creator"
        (is (not (passes? (stored/stored-pulse-draft (assoc pulse :creator_id nil))))))
      (testing "a channel whose enabled flag is nil"
        (is (not (passes? (stored/stored-pulse-draft (assoc pulse :channels [(assoc channel :enabled nil)]))))))
      (testing "a recipient without a user id"
        (is (not (passes? (assoc-in (stored/stored-pulse-draft pulse)
                                    [::stored/pulse :channels 0 :recipients]
                                    [{:user_id nil}]))))))))

(defn- refusal
  "The status code and message of the refusal of `pulse`, a subscription in the API's shape, or nil when it seals."
  [pulse]
  (try (let [draft (stored/stored-pulse-draft pulse)]
         (u.rec/seal-or-throw draft #(u.rec/report->ex-info draft % stored/messages)))
       nil
       (catch clojure.lang.ExceptionInfo e
         [(:status-code (ex-data e)) (ex-message e)])))

(deftest ^:parallel stored-pulse-rules-test
  (let [channel {:channel_type "email" :schedule_type "daily" :schedule_hour 9 :enabled true :recipients [{:id 1}]}
        pulse   {:creator_id 1 :name "A subscription" :cards [{:id 1}] :channels [channel]}
        with    (fn [k v] (assoc pulse :channels [(assoc channel k v)]))]
    (testing "control: a subscription that fits every rule"
      (is (nil? (refusal pulse))))
    (testing "each column fits its entry in the table schema"
      (is (= [400 "Invalid subscription: cards 0: include_csv: should be a boolean"]
             (refusal (assoc pulse :cards [{:id 1 :include_csv "yes"}])))))
    (testing "the required columns are present"
      (is (= [400 "Invalid subscription: name: missing required key"]
             (refusal (dissoc pulse :name)))))
    (testing "a key that is not a column is dropped from the draft, and refused in the stored value"
      (is (nil? (refusal (assoc pulse :created_at "x" :cards [{:id 1 :name "a card"}]))))
      (is (not (passes? (assoc-in (stored/stored-pulse-draft pulse) [::stored/pulse :cards 0 :name] "a card")))))
    (testing "the name is not blank"
      (is (= [400 "The subscription needs a name."] (refusal (assoc pulse :name " ")))))
    (testing "the channel type is known"
      (let [[status message] (refusal (with :channel_type "pigeon"))]
        (is (= 400 status))
        (is (re-find #"channel_type" message))))
    (testing "the schedule type is known"
      (let [[status message] (refusal (with :schedule_type "yearly"))]
        (is (= 400 status))
        (is (re-find #"schedule_type" message))))
    (testing "the schedule has the fields its type needs"
      (is (= [400 schedule-message] (refusal (with :schedule_type "weekly"))))
      (is (nil? (refusal (assoc pulse :channels [(assoc channel :schedule_type "weekly" :schedule_day "mon")])))))))

(deftest ^:parallel only-a-channel-that-allows-recipients-holds-them-test
  (testing "A stored channel holds recipient rows exactly when its type allows recipients"
    (let [email  {:channel_type "email" :schedule_type "daily" :schedule_hour 9 :enabled true :recipients [{:id 1}]}
          slack  {:channel_type "slack" :schedule_type "daily" :schedule_hour 9 :enabled true
                  :details {:channel "#general"} :recipients [{:id 1} {:email "a@example.com"}]}
          pulse  {:creator_id 1 :name "A subscription" :cards [{:id 1}] :channels [email slack]}
          stored (::stored/pulse (stored/stored-pulse-draft pulse))]
      (testing "the email channel holds its user, and the Slack channel holds no recipients and no addresses"
        (is (= [[{:user_id 1}] false nil]
               [(get-in stored [:channels 0 :recipients])
                (contains? (get-in stored [:channels 1]) :recipients)
                (get-in stored [:channels 1 :details :emails])])))
      (testing "control: the draft seals"
        (is (nil? (refusal pulse))))
      (testing "a stored Slack channel with recipients is refused"
        (is (not (passes? (assoc-in (stored/stored-pulse-draft pulse) [::stored/pulse :channels 1 :recipients] [])))))
      (testing "a stored email channel without recipients is refused"
        (is (not (passes? (update-in (stored/stored-pulse-draft pulse) [::stored/pulse :channels 0]
                                     dissoc :recipients))))))))

(deftest ^:parallel schedule-fits-its-type-test
  (let [pulse (fn [schedule]
                {:creator_id 1 :name "A subscription" :cards [{:id 1}]
                 :channels   [(merge {:channel_type "email" :enabled true :recipients [{:id 1}]} schedule)]})]
    (testing "a schedule without a field its type needs, or a mid-month schedule with a day"
      (doseq [schedule [{:schedule_type "daily"}
                        {:schedule_type "weekly" :schedule_hour 8}
                        {:schedule_type "monthly" :schedule_hour 8}
                        {:schedule_type "monthly" :schedule_hour 8 :schedule_frame "mid" :schedule_day "mon"}]]
        (testing (pr-str schedule)
          (is (= [400 schedule-message] (refusal (pulse schedule)))))))
    (testing "an hour past the end of the day"
      (let [[status message] (refusal (pulse {:schedule_type "daily" :schedule_hour 24}))]
        (is (= 400 status))
        (is (re-find #"schedule_hour" message))))
    (testing "control: schedules that fit their type"
      (doseq [schedule [{:schedule_type "hourly"}
                        {:schedule_type "daily" :schedule_hour 0}
                        {:schedule_type "weekly" :schedule_hour 8 :schedule_day "mon"}
                        {:schedule_type "monthly" :schedule_hour 8 :schedule_frame "mid"}
                        {:schedule_type "monthly" :schedule_hour 8 :schedule_frame "last" :schedule_day "fri"}]]
        (testing (pr-str schedule)
          (is (nil? (refusal (pulse schedule)))))))))
