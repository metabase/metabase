(ns metabase.notification.test-util
  "Define the `metabase-test` channel and notification test utilities."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.test-util]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.channel.core :as channel]
   [metabase.channel.email :as email]
   [metabase.channel.email-test :as email-test]
   [metabase.channel.render.js.svg :as js.svg]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.events.core :as events]
   [metabase.notification.core :as notification]
   [metabase.notification.events.notification :as events.notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.send :as notification.send]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.task.send :as notification.task.send]
   [metabase.notification.task.send-trigger :as notification.task.send-trigger]
   [metabase.notification.write :as notification.write]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rek]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.write NotificationWrite)))

(set! *warn-on-reflection* true)

(def test-channel-type
  "The channel type for the test channel."
  "channel/metabase-test")

(defmethod channel/can-connect? (keyword test-channel-type)
  [_channel-type {:keys [return-type return-value] :as _details}]
  (case return-type
    "throw"
    (throw (ex-info "Test error" (assoc return-value :response/keys (set (keys return-value)))))

    "return-value"
    return-value))

(defmethod channel/send! (keyword test-channel-type)
  [_channel message]
  message)

(defmethod channel/render-notification [:channel/metabase-test :notification/testing]
  [_channel-type notification-info _handler]
  [notification-info])

(defmethod notification.payload/payload :notification/testing
  [_notification]
  {::payload? true})

(defmacro with-send-notification-sync
  "Notifications are sent async by default, wrap the body in this macro to send them synchronously."
  [& body]
  `(binding [notification.send/*default-options* {:notification/sync? true}]
     ~@body))

(defn do-with-after-commit-now
  "Calls `thunk` with the work that waits for a commit run at once, for notifications sent after a commit that a
  test's transaction never makes."
  [thunk]
  (mt/with-dynamic-fn-redefs [mdb/do-after-commit (fn [after-commit] (after-commit))]
    (thunk)))

(defmacro with-javascript-visualization-stub
  "Rebind `metabase.channel.render.js.svg/*javascript-visualization*` to a stub function. Used to speed up tests that don't require the correct visualization for cards."
  [& body]
  `(binding [js.svg/*javascript-visualization*
             (fn [~'& ~'_]
               {:type :svg
                :content "<svg width=\"300\" height=\"130\" xmlns=\"http://www.w3.org/2000/svg\">\n  <rect width=\"200\" height=\"100\" x=\"10\" y=\"10\" rx=\"20\" ry=\"20\" fill=\"blue\" />\n</svg>"})]
     ~@body))

(defn do-with-captured-channel-send!
  [thunk]
  (with-javascript-visualization-stub
    (with-send-notification-sync
      (let [channel-messages (atom {})]
        (with-redefs [channel/send! (fn [channel message]
                                      (swap! channel-messages update (:type channel) u/conjv
                                             (email-test/keep-attachment-files message)))]
          (thunk)
          @channel-messages)))))

(defmacro with-captured-channel-send!
  "Macro that captures all messages sent to channels in the body of the macro.
  Returns a map of channel-type -> messages sent to that channel.

  (with-captured-channel-send!
  (channel/send! {:type :channel/email} {:say :hi})
  (channel/send! {:type :channel/email} {:say :xin-chao}))

  @captured-messages
  ;; => {:channel/email [{:say :hi} {:say :xin-chao}]}"
  [& body]
  `(do-with-captured-channel-send!
    (fn []
      ~@body)))

(defmacro with-temporary-event-topics!
  "Temporarily make `topics` valid event topics."
  [topics & body]
  `(let [topics# ~topics]
     (try
       (doseq [topic# topics#]
         (events/derive! topic# :metabase/event))
       (with-redefs [events.notification/supported-topics (set/union @#'events.notification/supported-topics topics#)]
         ~@body)
       (finally
         (doseq [topic# topics#]
           (events/underive! topic# :metabase/event))))))

(defmacro with-notification-cleanup!
  "Macro that clean ups notification related models"
  [& body]
  `(mt/with-model-cleanup [:model/Notification
                           :model/NotificationCard
                           :model/NotificationDashboard
                           :model/NotificationHandler
                           :model/NotificationSubscription
                           :model/NotificationRecipient]
     ~@body))

(defmacro with-notification-testing-setup!
  "Macro that sets up the notification testing environment."
  [& body]
  `(with-notification-cleanup!
     (with-send-notification-sync
       ~@body)))

(def default-card-name "Card notification test card")

(def goal-card
  "Card attributes for a chart with a goal line, which a goal alert needs."
  {:display                :line
   :visualization_settings {:graph.show_goal true :graph.goal_value 10}})

(defmacro without-proof
  "Run `body` with the notification models open to writes that no sealed value proves, and with no schema enforced on
  an argument: for a fixture, whose write has no actor and so does not seal, and for a test of a write function beneath
  the sealed types."
  [& body]
  `(mu/disable-enforcement
     (u.rec/with-unproven-write [:model/Notification :model/NotificationSubscription :model/NotificationHandler
                                 :model/NotificationRecipient :model/NotificationCard :model/NotificationDashboard
                                 :model/NotificationDashboardCard]
       "a test fixture, or a test of a write function beneath the sealed types"
       ~@body)))

(defn- write-without-actor!
  "A draft of the [[NotificationWrite]] that stores `notification`, a notification map in the API's shape, over
  `existing`, the hydrated existing notification (nil on create). The checks of the stored notification run, and throw
  when one fails; the draft has no actor, so it does not seal, and a write function takes it only inside
  [[without-proof]]."
  [notification existing]
  (assoc (rek/draft NotificationWrite)
         ::notification.write/stored   (u.rec/seal! (notification.stored/stored-notification-draft notification existing)
                                                    notification.stored/messages)
         ::notification.write/existing existing))

(defn create-notifications!
  "Create `notifications`, notification maps in the API's shape, each with its `:subscriptions` and `:handlers`, in one
  write with no actor, and return the new Notifications in order. The checks of each stored notification run; the
  checks of a user's write do not."
  [notifications]
  (let [writes (mapv #(write-without-actor! % nil) notifications)]
    (without-proof (models.notification/create-notifications! writes))))

(defn update-notification!
  "Make `existing`, a hydrated notification, the notification `notification`, in the API's shape, with no actor."
  [existing notification]
  (let [write (write-without-actor! notification existing)]
    (without-proof (models.notification/update-notification! write))))

(defn set-active!
  "Make the Notifications with `notification-ids` active or not."
  [active? notification-ids]
  (models.notification/update-notifications! (notification.write/status-changes active? notification-ids)))

;; the `!` calls only create and delete this helper's own temp notification, so parallel use is safe
#_{:clj-kondo/ignore [:metabase/test-helpers-use-non-thread-safe-functions]}
(defn do-with-temp-notification
  "Create a temporary notification for testing."
  [{:keys [notification handlers subscriptions]} thunk]
  (let [[notification] (create-notifications! [(assoc notification :subscriptions subscriptions :handlers handlers)])]
    (try
      (thunk (models.notification/hydrate-notification notification))
      (finally
        (models.notification/delete-notifications! [(:id notification)])))))

(defmacro with-temp-notification
  "Macro that sets up a temporary notification for testing.
    (with-temp-notification
      [notification {:notification  {:creator_id 1}
                     :subscriptions []
                     :handlers      []}]
      (do-something))"
  [[bindings props] & body]
  `(do-with-temp-notification ~props (fn [~bindings] ~@body)))

(defn do-with-card-notification
  [{:keys [card notification-card notification subscriptions handlers]} thunk]
  (mt/with-temp
    [:model/Card {card-id :id} (merge
                                {:name          default-card-name
                                 :dataset_query (mt/mbql-query products {:aggregation [[:count]]
                                                                         :breakout    [$category]})}
                                card)]
    (do-with-temp-notification
     {:notification  (merge {:payload      (assoc notification-card
                                                  :card_id card-id)
                             :payload_type :notification/card
                             :creator_id   (mt/user->id :crowberto)}
                            notification)
      :subscriptions subscriptions
      :handlers      handlers}
     thunk)))

(defmacro with-card-notification
  "Macro that sets up a card notification for testing.
    (with-card-notification
      [notification {:card              {:name \"My Card\"}
                     :notification      {:creator_id 1}
                     :notification-card {:send_condition :rows}
                     :subscriptions     []
                     :handlers          []}]"
  [[bindings props] & body]
  `(do-with-card-notification ~props (fn [~bindings] ~@body)))

(def default-dashboard-name "Dashboard notification test dashboard")

(def default-cron-subscription
  "A daily subscription. A dashboard notification needs exactly one schedule, of a kind that the schedule picker shows."
  {:type          :notification-subscription/cron
   :cron_schedule "0 0 8 * * ? *"})

(def ^:private notification-dashcard-option-keys
  [:include_csv :include_xls :format_rows :pivot_results])

(defn- do-with-dashcards
  "Create a Card and a DashboardCard on `dashboard-id` for each of `dashcards`, then call `thunk` with the
  `:dashboard_subscription_dashcards` of the payload that sends them."
  [dashboard-id dashcards thunk]
  (if-let [[{:keys [card dashcard] :as spec} & more] (seq dashcards)]
    (mt/with-temp
      [:model/Card          {card-id :id}     (merge {:name          default-card-name
                                                      :dataset_query (mt/mbql-query products {:aggregation [[:count]]
                                                                                              :breakout    [$category]})}
                                                     card)
       :model/DashboardCard {dashcard-id :id} (merge {:dashboard_id dashboard-id
                                                      :card_id      card-id}
                                                     dashcard)]
      (do-with-dashcards dashboard-id more
                         (fn [more-dashcards]
                           (thunk (into [(merge {:card_id           card-id
                                                 :dashboard_card_id dashcard-id}
                                                (select-keys spec notification-dashcard-option-keys))]
                                        more-dashcards)))))
    (thunk [])))

(defn- do-with-dashboard
  [dashboard-id dashboard thunk]
  (if dashboard-id
    (thunk dashboard-id)
    (mt/with-temp [:model/Dashboard {dashboard-id :id} (merge {:name default-dashboard-name} dashboard)]
      (thunk dashboard-id))))

(defn do-with-dashboard-notification
  [{:keys [dashboard-id dashboard card dashcard dashcards notification-dashboard notification subscriptions handlers]}
   thunk]
  (do-with-dashboard
   dashboard-id dashboard
   (fn [dashboard-id']
     (do-with-dashcards
      dashboard-id'
      (or dashcards
          (when-not dashboard-id [{:card card :dashcard dashcard}]))
      (fn [subscription-dashcards]
        (do-with-temp-notification
         {:notification  (merge {:payload      (merge {:dashboard_id                     dashboard-id'
                                                       :dashboard_subscription_dashcards subscription-dashcards}
                                                      notification-dashboard)
                                 :payload_type :notification/dashboard
                                 :creator_id   (mt/user->id :crowberto)}
                                notification)
          :subscriptions (or (not-empty subscriptions) [default-cron-subscription])
          :handlers      handlers}
         thunk))))))

(defmacro with-dashboard-notification
  "Macro that sets up a dashboard notification for testing. By default it creates a Dashboard holding a Card, and a
  payload that sends that Card.
    (with-dashboard-notification
      [notification {:dashboard              {:name \"My Dashboard\"}
                     :card                   {:name \"My Card\"}
                     :dashcard               {:size_x 4}
                     :notification-dashboard {:skip_if_empty true}
                     :notification           {:creator_id 1}
                     :subscriptions          [{:type          :notification-subscription/cron
                                               :cron_schedule \"0 0 8 * * ? *\"}]
                     :handlers               []}]

  `:dashcards`, in place of `:card` and `:dashcard`, creates one Card and DashboardCard for each of its entries, each
  `{:card {...} :dashcard {...}}` plus the options `:include_csv`, `:include_xls`, `:format_rows` and
  `:pivot_results` of its NotificationDashboardCard; `[]` creates none. `:dashboard-id` sends an existing Dashboard
  instead of creating one, with no dashcards unless `:dashcards` has some."
  [[bindings props] & body]
  `(do-with-dashboard-notification ~props (fn [~bindings] ~@body)))

(defn email-handler
  "An email handler sending to `recipients`, each a User id or a raw email address, with the handler `details`
  (`:subject`, `:attachment_only`, `:include_pdf`) when given."
  [recipients & [details]]
  (cond-> {:channel_type :channel/email
           :recipients   (mapv (fn [recipient]
                                 (if (string? recipient)
                                   {:type :notification-recipient/raw-value :details {:value recipient}}
                                   {:type :notification-recipient/user :user_id recipient}))
                               recipients)}
    details (assoc :details details)))

(defn slack-handler
  "A Slack handler sending to #general, with the handler `details` (`:include_pdf`) when given."
  [& [details]]
  (cond-> {:channel_type :channel/slack
           :recipients   [{:type    :notification-recipient/raw-value
                           :details {:value "#general"}}]}
    details (assoc :details details)))

(defn send-dashboard-notification!
  "Send the stored `notification` as the SendNotification job does for its first subscription, and return a map of
  channel type -> messages sent to that channel."
  [notification]
  (let [subscription-id (-> notification :subscriptions first :id)]
    (assert subscription-id "the notification needs a subscription, such as default-cron-subscription")
    (with-captured-channel-send!
      (#'notification.task.send/send-notification* subscription-id))))

(defn do-with-system-event-notification!
  [{:keys [event notification subscriptions handlers]} thunk]
  (with-temporary-event-topics! [event]
    (do-with-temp-notification
     {:notification  (merge {:payload_type :notification/system-event
                             :creator_id   (mt/user->id :crowberto)}
                            notification)
      :subscriptions subscriptions
      :handlers      handlers}
     thunk)))

(defmacro with-system-event-notification!
  "Macro that sets up a system event notification for testing.
    (with-system-event-notification!
      [notification {:event         :metabase/big-event
                     :notification  {:creator_id 1}
                     :subscriptions []
                     :handlers      []}]"
  [[notification-binding props] & body]
  `(do-with-system-event-notification! ~props (fn [~notification-binding] ~@body)))

(def channel-type->fixture
  {:channel/email (fn [thunk] (mt/with-temporary-setting-values [email-smtp-host "fake_smtp_host"
                                                                 email-smtp-port 587
                                                                 site-url        "https://testmb.com/"
                                                                 site-name       "Metabase Test"]
                                (thunk)))
   :channel/slack (fn [thunk] (mt/with-temporary-setting-values [site-url  "https://testmb.com/"
                                                                 site-name "Metabase Test"]
                                (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly true)
                                                            slack/upload-file! (fn [_file fname]
                                                                                 {:url (format "https://uploaded.com/%s" fname)
                                                                                  :id  fname})]
                                  (thunk))))})

(defn apply-channel-fixtures
  [channel-types thunk]
  ((reduce (fn [handler fixture] #(fixture handler))
           thunk
           (keep channel-type->fixture channel-types))))

(defmacro with-channel-fixtures
  "Macro that applies the given channel fixtures to the body of the macro."
  [channel-types & body]
  `(with-send-notification-sync
     (apply-channel-fixtures ~channel-types (fn [] ~@body))))

(defn test-send-notification!
  "Test sending a notification with the given channel-type->assert-fn map."
  [notification channel-type->assert-fn]
  (with-channel-fixtures (keys channel-type->assert-fn)
    (let [channel-type->captured-message (with-captured-channel-send!
                                           (notification/send-notification! notification))]
      (doseq [[channel-type assert-fn] channel-type->assert-fn]
        (testing (format "chanel-type = %s" channel-type)
          (assert-fn (get channel-type->captured-message channel-type)))))))

(defn- tmp-dir-path
  []
  (.getCanonicalPath (io/file (System/getProperty "java.io.tmpdir"))))

(defn- attached-files
  "The files in the temp directory that the parts of `email`, as postal gets it, attach, each with whether it exists."
  [email]
  (vec (for [{:keys [content]} (:body email)
             :when (and (instance? java.net.URL content)
                        (= "file" (.getProtocol ^java.net.URL content)))
             :let  [^java.io.File file (io/file content)]
             :when (str/starts-with? (.getCanonicalPath file) (tmp-dir-path))]
         {:file file :exists? (.exists file)})))

(defn do-with-recorded-email-attachments
  "Call `thunk` with emails recorded instead of sent, and return the [[attached-files]] of each attempt to send an
  email, where attempt number `n` throws after it is recorded when `(fail? n)` is true."
  [fail? thunk]
  (let [attempts (atom [])]
    (with-javascript-visualization-stub
      (with-channel-fixtures [:channel/email]
        (mt/with-dynamic-fn-redefs [email/send-email! (fn [_ email]
                                                        (when (fail? (count (swap! attempts conj (attached-files email))))
                                                          (throw (ex-info "Test SMTP failure" {}))))]
          (thunk))))
    @attempts))

(defn attachment-extensions
  "The extensions of the files of `attempt`, one of the results of [[do-with-recorded-email-attachments]]."
  [attempt]
  (into #{} (map #(re-find #"[a-z]+$" (.getName ^java.io.File (:file %)))) attempt))

(defn left-attachment-files
  "The files of `attempts`, as [[do-with-recorded-email-attachments]] returns them, and their directories other than
  the temp directory, that exist."
  [attempts]
  (let [files (into #{} (comp cat (map :file)) attempts)
        dirs  (remove #(= (tmp-dir-path) (.getCanonicalPath ^java.io.File %)) (map #(.getParentFile ^java.io.File %) files))]
    (filter #(.exists ^java.io.File %) (into files dirs))))

(defn slack-message->boolean [{:keys [attachments] :as result}]
  (assoc result :attachments (for [attachment-info attachments]
                               (if (:rendered-info attachment-info)
                                 (update attachment-info
                                         :rendered-info
                                         (fn [ri] (m/map-vals some? ri)))
                                 attachment-info))))

(defn do-with-mock-inbox-email!
  "Helper function that mocks email/send-email! to capture emails in a vector and returns them."
  [thunk]
  (let [emails (atom [])]
    (mt/with-dynamic-fn-redefs [email/send-email! (fn [_ email]
                                                    (swap! emails conj (email-test/keep-attachment-files email)))]
      (thunk)
      @emails)))

(defmacro with-mock-inbox-email!
  "Macro that mocks email/send-email! to capture emails in a vector and returns them.
   Example:
   (with-mock-inbox-email
     (email/send-email! {:to \"test@test.com\"})
     (email/send-email! {:to \"test2@test.com\"}))
   ;; => [{:to \"test@test.com\"} {:to \"test2@test.com\"}]"
  [& body]
  `(do-with-mock-inbox-email! (fn [] ~@body)))

(defn send-notification-triggers
  "Return the quartz triggers for a subscription."
  [subscription-id]
  (map
   #(select-keys % [:key :schedule :data :timezone])
   (task/existing-triggers notification.task.send-trigger/send-notification-job-key
                           (#'notification.task.send-trigger/send-notification-trigger-key subscription-id))))

(defn notification-triggers
  "Return the quartz triggers for a notification."
  [notification-id]
  (let [subscription-ids (t2/select-pks-set :model/NotificationSubscription :notification_id notification-id)]
    (mapcat send-notification-triggers subscription-ids)))

(defn subscription->trigger-info
  "Return the quartz trigger info for a subscription."
  ([subscription-id cron-schedule]
   (subscription->trigger-info subscription-id cron-schedule "UTC"))
  ([subscription-id cron-schedule timezone]
   {:key      (.getName ^org.quartz.TriggerKey (#'notification.task.send-trigger/send-notification-trigger-key subscription-id))
    :schedule cron-schedule
    :data     {"subscription-id" subscription-id}
    :timezone timezone}))

;; ------------------------------------------------------------------------------------------------;;
;;                                         Dummy Data                                              ;;
;; ------------------------------------------------------------------------------------------------;;

;; :model/Channel
(def default-can-connect-channel
  "A :model/Channel that can connect."
  {:name        "Test channel"
   :description "Test channel description"
   :type        test-channel-type
   :details     {:return-type  "return-value"
                 :return-value true}
   :active      true})

(def channel-template-email-with-handlebars-body
  "A :model/ChannelTemplate for email channels that has a :event/handlebars-text template."
  {:name         "Email default test template"
   :channel_type :channel/email
   :details      {:type    :email/handlebars-text
                  :subject "Welcome {{payload.event_info.object.first_name}} to {{context.site_name}}"
                  :body    "Hello {{payload.event_info.object.first_name}}! Welcome to {{context.site_name}}!"}})

(def default-email-handler
  (delay {:channel_type :channel/email
          :recipients   [{:type    :notification-recipient/user
                          :user_id (mt/user->id :rasta)}]}))

(def default-slack-handler
  {:channel_type :channel/slack
   :recipients   [{:type    :notification-recipient/raw-value
                   :details {:value "#general"}}]})

(def png-attachment
  {:type         :inline
   :content-id   true
   :content-type "image/png"
   :content      java.net.URL})

(def csv-attachment
  {:type         :attachment
   :content-type "text/csv"
   :file-name    (format "%s.csv" default-card-name)
   :content      java.net.URL
   :description  (format "More results for '%s'" default-card-name)
   :content-id   false})
