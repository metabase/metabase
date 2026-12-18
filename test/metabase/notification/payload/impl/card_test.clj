(ns metabase.notification.payload.impl.card-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.payload.impl.card-test]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.channel.core :as channel]
   [metabase.channel.render.core :as channel.render]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.util :as u]
   [ring.util.codec :as codec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures
  :each
  (fn [thunk]
    (binding [notification.send/*default-options* {:notification/sync? true}]
      (thunk))))

(defn- construct-email
  [& [data]]
  (merge {:subject        (format "Alert: %s has results" notification.tu/default-card-name)
          :recipients     #{"rasta@metabase.com"}
          :message-type   :attachments
          :recipient-type nil
          :message        [{notification.tu/default-card-name true}
                           ;; icon
                           notification.tu/png-attachment
                           notification.tu/csv-attachment]}
         data))

(def card-name-regex (re-pattern notification.tu/default-card-name))

(defn- default-slack-blocks
  [card-id include-image?]
  (cond-> [{:type "header" :text {:type "plain_text" :text "🔔 Card notification test card" :emoji true}}
           {:type "section"
            :text
            {:type "mrkdwn" :text (format "<https://testmb.com/question/%d|Card notification test card>" card-id) :verbatim true}}]
    include-image?
    (conj {:type "image"
           :slack_file {:id (mt/malli=? :string)}
           :alt_text "Card notification test card"})))

(deftest basic-table-notification-test
  (testing "card notification of a simple table"
    (notification.tu/with-notification-testing-setup!
      (let [card-content "Hello world!!!"]
        (mt/with-temp [:model/Channel {http-channel-id :id} {:type    :channel/http
                                                             :details {:url         "https://metabase.com/testhttp"
                                                                       :auth-method "none"}}]
          (notification.tu/with-card-notification
            [notification {:card     {:name notification.tu/default-card-name
                                      :dataset_query (mt/native-query {:query (format "SELECT '%s' as message" card-content)})}
                           :handlers [@notification.tu/default-email-handler
                                      notification.tu/default-slack-handler
                                      {:channel_type :channel/http
                                       :channel_id   http-channel-id}]}]
            (let [card-id (-> notification :payload :card_id)]
              (notification.tu/test-send-notification!
               notification
               {:channel/email
                (fn [[email]]
                  (is (= (construct-email
                          {:message [{notification.tu/default-card-name true
                                      "Manage your subscriptions"       true
                                      card-content                      true}
                                     ;; icon
                                     notification.tu/png-attachment
                                     notification.tu/csv-attachment]})
                         (mt/summarize-multipart-single-email
                          email
                          card-name-regex
                          #"Manage your subscriptions"
                          (re-pattern card-content)))))

                :channel/slack
                (fn [[message]]
                  (is (=? {:blocks
                           (conj (default-slack-blocks card-id false)
                                 {:type "section" :text {:type "plain_text" :text "Hello world!!!"}})
                           :channel "#general"}
                          (notification.tu/slack-message->boolean message))))

                :channel/http
                (fn [[req]]
                  (is (=? {:body {:type               "alert"
                                  :alert_id           (-> notification :payload :id)
                                  :alert_creator_id   (-> notification :creator_id)
                                  :alert_creator_name (t2/select-one-fn :common_name :model/User :id (:creator_id notification))
                                  :data               {:type          "question"
                                                       :question_id   card-id
                                                       :question_name notification.tu/default-card-name
                                                       :question_url  (mt/malli=? [:fn #(str/ends-with? % (str card-id))])
                                                       :visualization (mt/malli=? [:fn #(str/starts-with? % "data:image/png;base64")])
                                                       :raw_data      {:cols ["MESSAGE"], :rows [["Hello world!!!"]]}}
                                  :sent_at            (mt/malli=? :any)}}
                          req)))}))))))))

(deftest alert-table-follows-table-columns-test
  (testing "an alert's table shows the question's column order and hides its hidden column in Slack, email and CSV (#63392)"
    (let [mp       (mt/metadata-provider)
          query    (lib/limit (lib/query mp (lib.metadata/table mp (mt/id :people))) 2)
          cols     (vec (reverse (lib/returned-columns query)))
          hidden   (second cols)
          expected (mapv :display-name (remove #{hidden} cols))
          rendered (atom [])]
      (notification.tu/with-card-notification
        [notification {:card     {:dataset_query          query
                                  :visualization_settings {:table.columns (for [col cols]
                                                                            {:name    (:name col)
                                                                             :enabled (not= col hidden)})}}
                       :handlers [@notification.tu/default-email-handler
                                  notification.tu/default-slack-handler]}]
        (mt/with-dynamic-fn-redefs [channel.render/png-from-render-info (fn [rendered-info _width]
                                                                          (swap! rendered conj rendered-info)
                                                                          (byte-array 1))]
          (notification.tu/test-send-notification!
           notification
           {:channel/slack
            (fn [_]
              (is (= [expected]
                     (for [{:keys [content]} @rendered]
                       (->> (tree-seq coll? seq content)
                            (filter #(and (vector? %) (= :th (first %))))
                            (map (comp :title second)))))))
            :channel/email
            (fn [[email]]
              (let [html (:content (first (:message email)))
                    csv  (m/find-first #(= "text/csv" (:content-type %)) (:message email))]
                (is (= expected (map second (re-seq #"<th[^>]*title=\"([^\"]*)\"" html))))
                (is (= expected (with-open [rdr (io/reader (:content csv))]
                                  (-> (first (line-seq rdr))
                                      (str/replace #"^\uFEFF" "")
                                      (str/split #",")))))))}))))))

(deftest basic-line-graph-test
  (testing "card notification of a simple line graph"
    (notification.tu/with-card-notification
      [notification {:card     {:dataset_query (mt/mbql-query orders {:aggregation [["count"]]
                                                                      :breakout    [!day.created_at]})
                                :display       :line}
                     :handlers [@notification.tu/default-email-handler
                                notification.tu/default-slack-handler]}]
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [[email]]
          (is (= (construct-email
                  {:message [{notification.tu/default-card-name true
                              "Manage your subscriptions"       true}
                             ;; static viz
                             notification.tu/png-attachment
                             ;; icon
                             notification.tu/png-attachment
                             notification.tu/csv-attachment]})
                 (mt/summarize-multipart-single-email
                  email
                  card-name-regex
                  #"Manage your subscriptions"))))
        :channel/slack
        (fn [[message]]
          (is (=? {:channel "#general"
                   :blocks (default-slack-blocks (-> notification :payload :card_id) true)}
                  (notification.tu/slack-message->boolean message))))}))))

(deftest line-graph-with-unresolved-dynamic-goal-test
  (testing "a has_result alert on a chart whose dynamic goal can't resolve still sends the email (GDGT-3346)"
    (mt/with-temp [:model/Card {goal-card-id :id} {:dataset_query (mt/native-query {:query "SELECT * FROM NONEXISTENT_TABLE"})}]
      (notification.tu/with-card-notification
        [notification {:card              {:dataset_query          (mt/mbql-query orders {:aggregation [["count"]]
                                                                                          :breakout    [!day.created_at]})
                                           :display                :line
                                           :visualization_settings {:graph.show_goal  true
                                                                    :graph.goal_value {:id     goal-card-id
                                                                                       :type   "card"
                                                                                       :column "count"}}}
                       :notification-card {:send_condition :has_result}
                       :handlers          [@notification.tu/default-email-handler]}]
        (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
          (notification.tu/test-send-notification!
           notification
           {:channel/email
            (fn [[email :as emails]]
              (is (= 1 (count emails)))
              (is (= {notification.tu/default-card-name true
                      "its goal of"                     false}
                     (-> (mt/summarize-multipart-single-email email card-name-regex #"its goal of")
                         :message
                         first))))})
          (testing "and warns once that the goal can't be resolved"
            (is (=? [(re-pattern (str "Dynamic goal graph\\.goal_value can't be resolved \\(query-failed\\): "
                                      "card \\d+, column count\\. Chart card \\d+, display line"))]
                    (mapv :message (messages))))))))))

(deftest goal-alert-with-unresolved-dynamic-goal-test
  (testing "a goal alert whose dynamic goal can't resolve fails before rendering, so it leaves no render warning"
    (mt/with-temp [:model/Card {goal-card-id :id}
                   {:dataset_query (mt/native-query {:query "SELECT * FROM NONEXISTENT_TABLE"})}]
      (notification.tu/with-card-notification
        [notification {:card              {:dataset_query          (mt/mbql-query orders
                                                                     {:aggregation [["count"]]
                                                                      :breakout    [!day.created_at]})
                                           :display                :line
                                           :visualization_settings {:graph.show_goal  true
                                                                    :graph.goal_value {:id     goal-card-id
                                                                                       :type   "card"
                                                                                       :column "count"}}}
                       :notification-card {:send_condition :goal_above}
                       :handlers          [@notification.tu/default-email-handler]}]
        (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unresolved dynamic goal"
                                (notification.tu/test-send-notification! notification {:channel/email (fn [_])})))
          (is (empty? (messages))))))))

(deftest send-once-goal-alert-with-unresolved-dynamic-goal-test
  (mt/with-temp [:model/Card {goal-card-id :id}
                 {:dataset_query (mt/native-query {:query "SELECT * FROM NONEXISTENT_TABLE"})}]
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query          (mt/mbql-query orders
                                                                   {:aggregation [["count"]]
                                                                    :breakout    [!day.created_at]})
                                         :display                :line
                                         :visualization_settings {:graph.show_goal  true
                                                                  :graph.goal_value {:id     goal-card-id
                                                                                     :type   "card"
                                                                                     :column "count"}}}
                     :notification-card {:send_condition :goal_above
                                         :send_once      true}
                     :handlers          [@notification.tu/default-email-handler]}]
      (letfn [(stored-notification []
                (t2/select-one :model/Notification :id (:id notification)))]
        (testing "a send-once goal alert whose dynamic goal can't resolve isn't sent, so it stays active"
          (let [messages (notification.tu/with-captured-channel-send!
                           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unresolved dynamic goal"
                                                 (notification/send-notification! (stored-notification)))))]
            (is (empty? (:channel/email messages)))
            (is (true? (:active (stored-notification))))))
        (testing "once the goal resolves, the alert is sent and archived"
          (t2/update! :model/Card :id goal-card-id {:dataset_query (mt/native-query {:query "SELECT 0 AS \"count\""})})
          (notification.tu/test-send-notification!
           (stored-notification)
           {:channel/email (fn [emails]
                             (is (= 1 (count emails))))})
          (is (false? (:active (stored-notification)))))))))

(deftest card-with-rows-saved-to-disk-test
  (testing "whether the rows of a card saved to disk or in memory, all channels should work\n"
    (doseq [limit [1 10]]
      (with-redefs [notification.payload.execute/cells-to-disk-threshold 5]
        (testing (if (> limit @#'notification.payload.execute/cells-to-disk-threshold)
                   "card has rows saved to disk"
                   "card has rows saved in memory")
          (notification.tu/with-notification-testing-setup!
            (mt/with-temp [:model/Channel {http-channel-id :id} {:type    :channel/http
                                                                 :details {:url         "https://metabase.com/testhttp"
                                                                           :auth-method "none"}}]
              (notification.tu/with-card-notification
                [notification {:card     {:name notification.tu/default-card-name
                                          :dataset_query (mt/mbql-query orders {:limit limit})}
                               :handlers [@notification.tu/default-email-handler
                                          notification.tu/default-slack-handler
                                          {:channel_type :channel/http
                                           :channel_id   http-channel-id}]}]
                (notification.tu/test-send-notification!
                 notification
                 {:channel/email
                  (fn [[email]]
                    (is (= (construct-email
                            {:message [{notification.tu/default-card-name true
                                        "Manage your subscriptions"       true}
                                       ;; icon
                                       notification.tu/png-attachment
                                       notification.tu/csv-attachment]})
                           (mt/summarize-multipart-single-email
                            email
                            card-name-regex
                            #"Manage your subscriptions"))))
                  :channel/slack
                  (fn [[message]]
                    (is (=? {:blocks  (default-slack-blocks (-> notification :payload :card_id) true)
                             :channel "#general"}
                            (notification.tu/slack-message->boolean message))))
                  :channel/http
                  (fn [[req]]
                    (is (=? {:body {:type               "alert"
                                    :alert_id           (-> notification :payload :id)
                                    :alert_creator_id   (-> notification :creator_id)
                                    :alert_creator_name (t2/select-one-fn :common_name :model/User :id (:creator_id notification))
                                    :data               (mt/malli=? :map)
                                    :sent_at            (mt/malli=? :any)}}
                            req)))})))))))))

(deftest cards-with-rows-saved-to-disk-will-cleanup-the-files
  (let [f               (atom nil)
        orig-execute-fn @#'notification.payload.execute/execute-card]
    (with-redefs [notification.payload.execute/cells-to-disk-threshold 1
                  notification.payload.execute/execute-card
                  (fn [& args]
                    (let [result (apply orig-execute-fn args)]
                      (reset! f (-> result :result :data :rows))
                      result))]
      (notification.tu/with-notification-testing-setup!
        (notification.tu/with-card-notification
          [notification {:card     {:name notification.tu/default-card-name
                                    :dataset_query (mt/mbql-query orders {:limit 2})}
                         :handlers [@notification.tu/default-email-handler]}]
          (notification/send-notification! notification)
          (testing "sanity check that the file exists in the first place"
            (is (notification.payload/cleanable? @f)))
          (testing "the files are cleaned up"
            (is (not (.exists ^java.io.File (.file ^metabase.notification.payload.temp_storage.StreamingTempFileStorage @f))))))))))

(deftest ensure-constraints-test
  (testing "Validate card queries are limited by `default-query-constraints`"
    (mt/with-temporary-setting-values [attachment-row-limit 10]
      (notification.tu/with-card-notification [notification {:card     {:dataset_query (mt/mbql-query orders)}
                                                             :handlers [@notification.tu/default-email-handler]}]
        (notification.tu/test-send-notification!
         notification
         {:channel/email
          (fn [[email]]
            ;; this will fail if the query has a limit
            ;; follow up in https://metaboat.slack.com/archives/C064QMXEV9N/p1734522146075659
            (is (= 11
                   (some->> email :message (m/find-first #(= "text/csv" (:content-type %))) :content slurp str/split-lines count))))})))))

(deftest multiple-email-recipients-test
  (notification.tu/with-card-notification
    [notification {:handlers [{:channel_type :channel/email
                               :recipients   [{:type    :notification-recipient/user
                                               :user_id (mt/user->id :crowberto)}
                                              {:type    :notification-recipient/user
                                               :user_id (mt/user->id :rasta)}
                                              {:type    :notification-recipient/raw-value
                                               :details {:value "ngoc@metabase.com"}}]}]}]
    (notification.tu/test-send-notification!
     notification
     {:channel/email
      (fn [emails]
        (is (= #{#{"ngoc@metabase.com"} #{"crowberto@metabase.com" "rasta@metabase.com"}}
               (->> emails
                    (map (comp set :recipients))
                    set))))})))

(deftest deactivated-user-recipients-are-not-emailed-test
  (testing "card alert emails are not sent to deactivated user recipients (GDGT-1927)"
    (mt/with-temp [:model/User {deactivated-id :id} {:email "deactivated@metabase.com" :is_active false}
                   :model/User {active-id :id}      {:email "active@metabase.com"      :is_active true}]
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type :notification-recipient/user :user_id deactivated-id}
                                                  {:type :notification-recipient/user :user_id active-id}
                                                  {:type :notification-recipient/raw-value :details {:value "external@metabase.com"}}]}]}]
        (notification.tu/test-send-notification!
         notification
         {:channel/email
          (fn [emails]
            (let [all-recipients (into #{} (mapcat :recipients) emails)]
              (is (contains? all-recipients "active@metabase.com"))
              (is (contains? all-recipients "external@metabase.com"))
              (is (not (contains? all-recipients "deactivated@metabase.com"))
                  "deactivated user must not receive the alert")))})))))

(deftest send-condition-has-result-test
  (testing "no result should skip sending"
    (doseq [has-result [true false]]
      (testing (format "has-result = %s" has-result)
        (notification.tu/with-card-notification
          [notification {:card              {:dataset_query (mt/native-query {:query (if has-result "SELECT 1 as data" "SELECT NULL")})}
                         :notification-card {:send_condition :has_result}
                         :handlers          [@notification.tu/default-email-handler
                                             notification.tu/default-slack-handler]}]
          (notification.tu/test-send-notification!
           notification
           {:channel/email
            (fn [emails]
              (if has-result
                (is (= 1 (count emails)))
                (is (= 0 (count emails)))))
            :channel/slack
            (fn [messages]
              (if has-result
                (is (= 1 (count messages)))
                (is (= 0 (count messages)))))}))))))

(defn- progress-result [val]
  {:card   {:display                :progress
            :visualization_settings {:progress.goal    5}}
   :result {:data {:rows [[val]]}}})

(defn- timeseries-result [val]
  {:card   {:display                :bar
            :visualization_settings {:graph.goal_value 5}}
   :result {:data {:cols [{:source :breakout}
                          {:name           "avg"
                           :source         :aggregation
                           :base_type      :type/Integer
                           :effective-type :type/Integer
                           :semantic_type  :type/Quantity}]
                   :rows [["2021-01-01T00:00:00Z" val]]}}})

(defn- referenced-timeseries-result
  "Like [[timeseries-result]] but with the goal referencing another entity's value."
  [val goal-part]
  (-> (timeseries-result val)
      (assoc-in [:card :visualization_settings :graph.goal_value] {:id 42 :type "card" :column "target"})
      (assoc :goal-values {"card" {"42" goal-part}})))

(deftest ^:parallel goal-met-referenced-goal-test
  (testing "Timeseries whose goal is another card's value"
    (let [goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)
          goal-part {:status "completed"
                     :data   {:cols [{:name "target"}]
                              :rows [[5]]}}]
      (testing "alert above"
        (let [alert {:send_condition "goal_above"}]
          (testing "value below goal"  (is (false? (goal-met? alert (referenced-timeseries-result 4 goal-part)))))
          (testing "value equals goal" (is (true?  (goal-met? alert (referenced-timeseries-result 5 goal-part)))))
          (testing "value above goal"  (is (true?  (goal-met? alert (referenced-timeseries-result 6 goal-part)))))))
      (testing "alert below"
        (let [alert {:send_condition "goal_below"}]
          (testing "value below goal" (is (true?  (goal-met? alert (referenced-timeseries-result 4 goal-part)))))
          (testing "value above goal" (is (false? (goal-met? alert (referenced-timeseries-result 6 goal-part))))))))))

(deftest ^:parallel goal-met-referenced-goal-failed-test
  (testing "a failed goal source query makes the alert error instead of silently (not) firing"
    (let [goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unresolved dynamic goal"
                            (goal-met? {:send_condition "goal_above"}
                                       (referenced-timeseries-result 4 {:status "failed" :error "boom"})))))))

(deftest ^:parallel goal-met-progress-bar-alert-above-test
  (testing "Progress bar with alert above"
    (let [alert-above-pulse {:send_condition "goal_above"}
          goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
      (testing "value below goal"  (is (= false  (goal-met? alert-above-pulse (progress-result 4)))))
      (testing "value equals goal" (is (true?    (goal-met? alert-above-pulse (progress-result 5)))))
      (testing "value above goal"  (is (true?    (goal-met? alert-above-pulse (progress-result 6))))))))

(deftest ^:parallel goal-met-progress-bar-alert-below-test
  (testing "Progress bar with alert below"
    (let [alert-below-pulse {:send_condition "goal_below"}
          goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
      (testing "value below goal"  (is (true?    (goal-met? alert-below-pulse (progress-result 4)))))
      (testing "value equals goal (#10899)" (is (= false  (goal-met? alert-below-pulse (progress-result 5)))))
      (testing "value above goal"  (is (= false  (goal-met? alert-below-pulse (progress-result 6))))))))

(deftest ^:parallel goal-met-timeseries-alert-above-test
  (testing "Timeseries with alert above"
    (let [alert-above-pulse {:send_condition "goal_above"}
          goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
      (testing "value below goal"  (is (= false  (goal-met? alert-above-pulse (timeseries-result 4)))))
      (testing "value equals goal" (is (true?    (goal-met? alert-above-pulse (timeseries-result 5)))))
      (testing "value above goal"  (is (true?    (goal-met? alert-above-pulse (timeseries-result 6))))))))

(deftest ^:parallel goal-met-timeseries-alert-below-test
  (testing "Timeseries with alert below"
    (let [alert-below-pulse {:send_condition "goal_below"}
          goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
      (testing "value below goal"  (is (true?    (goal-met? alert-below-pulse (timeseries-result 4)))))
      (testing "value equals goal" (is (= false  (goal-met? alert-below-pulse (timeseries-result 5)))))
      (testing "value above goal"  (is (= false  (goal-met? alert-below-pulse (timeseries-result 6))))))))

(deftest send-condition-above-goal-test
  (testing "skip is the goal is not met"
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query          (mt/mbql-query
                                                                   checkins
                                                                   {:aggregation [["count"]]
                                                                    :filter      [:between $date "2014-04-01" "2014-06-01"]
                                                                    :breakout    [!day.date]})
                                         :display                :line
                                         :visualization_settings {:graph.show_goal  true
                                                                  :graph.goal_value 1000
                                                                  :graph.dimensions ["DATE"]
                                                                  :graph.metrics    ["count"]}}
                     :notification-card {:send_condition :goal_above}
                     :handlers          [@notification.tu/default-email-handler]}]
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [emails]
          (is (empty? emails)))})))
  (testing "send if goal is met"
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query          (mt/mbql-query
                                                                   checkins
                                                                   {:aggregation [["count"]]
                                                                    :filter      [:between $date "2014-04-01" "2014-06-01"]
                                                                    :breakout    [!day.date]})
                                         :display                :line
                                         :visualization_settings {:graph.show_goal  true
                                                                  :graph.goal_value 5.9
                                                                  :graph.dimensions ["DATE"]
                                                                  :graph.metrics    ["count"]}}
                     :notification-card {:send_condition :goal_above}
                     :handlers          [@notification.tu/default-email-handler]}]
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [[email]]
          (is (= (construct-email
                  {:subject "Alert: Card notification test card has reached its goal"
                   :message [{notification.tu/default-card-name true
                              "This question has reached its goal of 5\\.9\\." true}
                             notification.tu/png-attachment
                             notification.tu/png-attachment
                             notification.tu/csv-attachment]})
                 (mt/summarize-multipart-single-email
                  email
                  card-name-regex
                  #"This question has reached its goal of 5\.9\."))))}))))

(deftest send-condition-below-goal-test
  (testing "skip is the goal is not met"
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query          (mt/mbql-query
                                                                   checkins
                                                                   {:aggregation [["count"]]
                                                                    :filter      [:between $date "2014-04-01" "2014-06-01"]
                                                                    :breakout    [!day.date]})
                                         :display                :line
                                         :visualization_settings {:graph.show_goal  true
                                                                  :graph.goal_value 0
                                                                  :graph.dimensions ["DATE"]
                                                                  :graph.metrics    ["count"]}}
                     :notification-card {:send_condition :goal_below}
                     :handlers          [@notification.tu/default-email-handler]}]
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [emails]
          (is (empty? emails)))})))
  (testing "send if goal is met"
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query          (mt/mbql-query
                                                                   checkins
                                                                   {:aggregation [["count"]]
                                                                    :filter      [:between $date "2014-04-01" "2014-06-01"]
                                                                    :breakout    [!day.date]})
                                         :display                :line
                                         :visualization_settings {:graph.show_goal  true
                                                                  :graph.goal_value 1.1
                                                                  :graph.dimensions ["DATE"]
                                                                  :graph.metrics    ["count"]}}
                     :notification-card {:send_condition :goal_below}
                     :handlers          [@notification.tu/default-email-handler]}]
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [[email]]
          (is (= (construct-email
                  {:subject "Alert: Card notification test card has gone below its goal"
                   :message [{notification.tu/default-card-name true
                              "This question has gone below its goal of 1\\.1\\." true}
                             notification.tu/png-attachment
                             notification.tu/png-attachment
                             notification.tu/csv-attachment]})
                 (mt/summarize-multipart-single-email
                  email
                  card-name-regex
                  #"This question has gone below its goal of 1\.1\."))))}))))

(defn- send-goal-alert!
  "Send a `send-condition` alert on a card with `card` attributes, and return the emails it sent."
  [card send-condition]
  (let [emails (atom nil)]
    (notification.tu/with-card-notification
      [notification {:card              card
                     :notification-card {:send_condition send-condition}
                     :handlers          [@notification.tu/default-email-handler]}]
      (notification.tu/test-send-notification! notification {:channel/email #(reset! emails %)}))
    @emails))

(defn- goal-message
  "The first part of `email`'s message, summarized as whether its text matches `goal-regex`."
  [email goal-regex]
  (-> (mt/summarize-multipart-single-email email goal-regex) :message first))

(defn- daily-checkins-line
  "Attributes of a line chart counting checkins per day in spring 2014, whose goal line is `goal`."
  [goal]
  {:dataset_query          (mt/mbql-query checkins
                             {:aggregation [["count"]]
                              :filter      [:between $date "2014-04-01" "2014-06-01"]
                              :breakout    [!day.date]})
   :display                :line
   :visualization_settings {:graph.show_goal  true
                            :graph.goal_value goal
                            :graph.dimensions ["DATE"]
                            :graph.metrics    ["count"]}})

(defn- target-card
  "Attributes of a card whose only value is `target`."
  [target]
  {:dataset_query (mt/native-query {:query (str "SELECT " target " AS \"target\"")})})

(defn- target-ref [card-id]
  {:id card-id :type "card" :column "target"})

(deftest send-condition-dynamic-goal-test
  (testing "a goal alert compares the rows to the value its dynamic goal resolves to"
    (mt/with-temp [:model/Card {high-id :id}    (target-card 1000)
                   :model/Card {reached-id :id} (target-card 5.9)
                   :model/Card {zero-id :id}    (target-card 0)
                   :model/Card {low-id :id}     (target-card 1.1)]
      (testing "an above-goal alert skips a goal no day reaches"
        (is (empty? (send-goal-alert! (daily-checkins-line (target-ref high-id)) :goal_above))))
      (testing "an above-goal alert sends for a goal some day reaches, naming the resolved goal"
        (let [[email :as emails] (send-goal-alert! (daily-checkins-line (target-ref reached-id)) :goal_above)]
          (is (= 1 (count emails)))
          (is (= "Alert: Card notification test card has reached its goal" (:subject email)))
          (is (= {"This question has reached its goal of 5\\.9\\." true}
                 (goal-message email #"This question has reached its goal of 5\.9\.")))))
      (testing "a below-goal alert skips a goal no day goes below"
        (is (empty? (send-goal-alert! (daily-checkins-line (target-ref zero-id)) :goal_below))))
      (testing "a below-goal alert sends for a goal some day goes below, naming the resolved goal"
        (let [[email :as emails] (send-goal-alert! (daily-checkins-line (target-ref low-id)) :goal_below)]
          (is (= 1 (count emails)))
          (is (= "Alert: Card notification test card has gone below its goal" (:subject email)))
          (is (= {"This question has gone below its goal of 1\\.1\\." true}
                 (goal-message email #"This question has gone below its goal of 1\.1\."))))))))

(deftest send-condition-dynamic-progress-goal-test
  (testing "a progress chart's goal alert compares its value to a measure goal"
    (mt/with-temp [:model/Measure {measure-id :id} {:name       "Venue count"
                                                    :table_id   (mt/id :venues)
                                                    :definition (let [mp (mt/metadata-provider)]
                                                                  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                      (lib/aggregate (lib/count))))}]
      (let [progress (fn [query]
                       {:dataset_query          query
                        :display                :progress
                        :visualization_settings {:progress.goal {:id measure-id :type "measure" :column "count"}}})
            checkins (progress (mt/mbql-query checkins {:aggregation [[:count]]}))
            users    (progress (mt/mbql-query users {:aggregation [[:count]]}))]
        (testing "1000 checkins reach the goal of 100 venues"
          (let [[email :as emails] (send-goal-alert! checkins :goal_above)]
            (is (= 1 (count emails)))
            (is (= {"This question has reached its goal of 100\\." true}
                   (goal-message email #"This question has reached its goal of 100\.")))))
        (testing "15 users don't"
          (is (empty? (send-goal-alert! users :goal_above))))
        (testing "15 users go below it"
          (is (= 1 (count (send-goal-alert! users :goal_below)))))
        (testing "1000 checkins don't"
          (is (empty? (send-goal-alert! checkins :goal_below))))))))

(deftest send-condition-dynamic-metric-goal-test
  (testing "a goal alert compares the rows to a metric's value over everything, not its rows per group"
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :dataset_query (mt/mbql-query orders {:aggregation [[:sum $total]]
                                                                                      :breakout    [!month.created_at]})}]
      (let [line (daily-checkins-line {:id metric-id :type "card" :column "sum"})]
        (testing "no day of checkins reaches the total revenue"
          (is (empty? (send-goal-alert! line :goal_above))))
        (testing "a day of checkins goes below it"
          (is (= 1 (count (send-goal-alert! line :goal_below)))))))))

(deftest send-once-archive-on-first-successful-send
  (notification.tu/with-card-notification
    [notification {:notification-card {:send_once true}
                   :handlers          [@notification.tu/default-email-handler]}]
    (let [notification (t2/select-one :model/Notification :id (:id notification))]
      (testing "do not archive if the send fail for any reason"
        (mt/with-dynamic-fn-redefs [notification.payload/notification-payload (fn [& _args] (throw (ex-info "error" {})))]
          (u/ignore-exceptions (notification/send-notification! notification))
          (is (true? (t2/select-one-fn :active :model/Notification :id (:id notification))))))
      (testing "archive if the send is successful"
        (notification.tu/with-captured-channel-send!
          (notification/send-notification! notification))
        (is (false? (t2/select-one-fn :active :model/Notification :id (:id notification))))))))

(deftest send-once-with-goal-test
  (notification.tu/with-card-notification
    [notification {:card              {:dataset_query          (mt/mbql-query
                                                                 checkins
                                                                 {:aggregation [["count"]]
                                                                  :filter      [:between $date "2014-04-01" "2014-06-01"]
                                                                  :breakout    [!day.date]})
                                       :display                :line
                                       :visualization_settings {:graph.show_goal  true
                                                                :graph.goal_value 0
                                                                :graph.dimensions ["DATE"]
                                                                :graph.metrics    ["count"]}}
                   :notification-card {:send_condition :goal_below
                                       :send_once      true}
                   :handlers          [@notification.tu/default-email-handler]}]
    (testing "if the goal is not met, no email is sent and notification is active"
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [emails]
          (is (zero? (count emails)))
          (is (true? (t2/select-one-fn :active :model/Notification :id (:id notification)))))}))
    (testing "if the goal is met, notification is sent then archived"
      ;; flip the condition so the goal is met now
      (t2/update! :model/NotificationCard :id (get-in notification [:payload :id]) {:send_condition :goal_above})
      (notification.tu/test-send-notification!
       (t2/select-one :model/Notification :id (:id notification))
       {:channel/email
        (fn [emails]
          (is (= 1 (count emails)))
          (is (false? (t2/select-one-fn :active :model/Notification :id (:id notification)))))}))))

(deftest non-user-email-test
  (notification.tu/with-card-notification
    [notification {:handlers [{:channel_type :channel/email
                               :recipients   [{:type    :notification-recipient/raw-value
                                               :details {:value "ngoc@metabase.com"}}]}]}]
    (notification.tu/test-send-notification!
     notification
     {:channel/email
      (fn [[email]]
        (testing "email is sent correctly"
          (is (= (construct-email
                  {:recipients #{"ngoc@metabase.com"}
                   :message [{notification.tu/default-card-name true
                              "Manage your subscriptions"       false
                              "Unsubscribe"                     true}
                             notification.tu/png-attachment
                             notification.tu/csv-attachment]})
                 (mt/summarize-multipart-single-email
                  email
                  card-name-regex
                  #"Manage your subscriptions"
                  #"Unsubscribe"))))

        (testing "the unsubscribe url is correct"
          (let [url    (re-find #"https://[^/]+/unsubscribe[^\"]*" (-> email :message first :content))
                params (codec/form-decode (second (str/split url #"\?")))]
            (is (int? (parse-long (get params "notification-handler-id"))))
            (is (= "ngoc@metabase.com" (get params "email")))
            (is (string? (get params "hash"))))))})))

(deftest permission-test
  (mt/with-temp [:model/Collection coll {}]
    (letfn [(payload! [user-kw]
              (notification.tu/with-card-notification
                [notification {:card {:collection_id (:id coll)}
                               :notification {:creator_id (mt/user->id user-kw)}}]
                (perms/revoke-collection-permissions! (perms/all-users-group) coll)
                (get-in (notification/notification-payload notification)
                        [:payload :card_part :result])))]
      (testing "rasta has no permissions and will get error"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"You don't have permissions"
             (payload! :rasta))))
      (testing "crowberto can see the card"
        (is (pos-int? (:row_count (payload! :crowberto))))))))

;; TODO this should be a test for metabase.notification.send because it's generic for all notification types
(deftest partial-channel-failure-will-deliver-all-that-success-test
  (testing "if a pulse is set to send to multiple channels and one of them fail, the other channels should still receive the message"
    (notification.tu/with-send-notification-sync
      (notification.tu/with-card-notification
        [notification {:handlers [@notification.tu/default-email-handler
                                  notification.tu/default-slack-handler]}]
        (let [original-render-noti (mt/original-fn #'channel/render-notification)]
          (with-redefs [channel/render-notification (fn [& args]
                                                      (if (= :channel/slack (first args))
                                                        (throw (ex-info "Slack failed" {}))
                                                        (apply original-render-noti args)))]
            ;; slack failed but email should still be sent; the synchronous caller then learns that slack
            ;; failed (GDGT-3144)
            (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
              (let [messages (notification.tu/with-captured-channel-send!
                               (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                                     #"Failed to deliver to channel/slack$"
                                                     (notification/send-notification! notification))))]
                (is (pos-int? (count (:channel/email messages))))
                (is (nil? (:channel/slack messages)))))))))))

(defn- task-history-rows
  "The rows of `task` that the send of the notification `notification-id` wrote. A failed row keeps the details that
  the send gave it under `:original-info`."
  [task notification-id]
  (filter #(= notification-id (or (-> % :task_details :notification_id)
                                  (-> % :task_details :original-info :notification_id)))
          (t2/select :model/TaskHistory :task task)))

(deftest slack-send-with-no-slack-token-test
  (mt/with-temporary-setting-values [slack-app-token nil]
    (notification.tu/with-channel-fixtures [:channel/email]
      (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun]
        (testing "a chart for Slack fails the Slack handler with the reason, and the email of the alert still goes out"
          (notification.tu/with-card-notification
            [{id :id :as notification} {:card     {:dataset_query (mt/mbql-query orders {:aggregation [["count"]]
                                                                                         :breakout    [!month.created_at]})
                                                   :display       :line}
                                        :handlers [notification.tu/default-slack-handler
                                                   @notification.tu/default-email-handler]}]
            (let [emails (notification.tu/with-mock-inbox-email!
                           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver to channel/slack$"
                                                 (notification/send-notification! notification))))]
              (is (= 1 (count emails))))
            (is (=? [{:status       :failed
                      :task_details {:ex-data {:failed-handlers [{:channel_type "channel/slack"
                                                                  :error_type   "slack/not-configured"
                                                                  :message      (str "Slack is not connected: no Slack "
                                                                                     "app token is set")}]}}}]
                    (task-history-rows "notification-send" id)))))))))

(deftest skip-for-archived-cards-test
  (testing "should not send for archived cards"
    (notification.tu/with-card-notification
      [notification {:card     {:archived true}
                     :handlers [@notification.tu/default-email-handler]}]
      (notification.tu/test-send-notification!
       notification
       {:channel/email
        (fn [emails]
          (is (empty? emails)))}))))

(deftest notification-with-invalid-card-should-fail-test
  (testing "If the card is failed to execute, the notification should fail (#54495)"
    (notification.tu/with-card-notification
      [notification {:card     {:dataset_query (mt/native-query {:query "select 1/0"})}
                     :handlers [@notification.tu/default-email-handler]}]
      (t2/delete! :model/TaskHistory)
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Failed to execute card with error: Division by zero: "
           (#'notification.send/send-notification-sync! notification)))
      (is (=? [{:status :failed
                :task_details {:message (mt/malli=? [:fn #(str/includes? % "Division by zero")])}}]
              (t2/select [:model/TaskHistory :status :task_details] :task "notification-send"
                         {:order-by [[:started_at :asc]]}))))))

(deftest orphaned-notification-deactivates-on-send-test
  (testing "A notification whose card no longer exists should deactivate itself instead of crashing forever"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {card-id :id} {:name          notification.tu/default-card-name
                                                :dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
        (let [[notification] (models.notification/create-notifications! [{:payload_type :notification/card
                                                                          :payload      {:card_id card-id}
                                                                          :creator_id   (mt/user->id :crowberto)
                                                                          :subscriptions []
                                                                          :handlers [@notification.tu/default-email-handler]}])]
          (testing "sanity: notification is active"
            (is (true? (t2/select-one-fn :active :model/Notification :id (:id notification)))))
          ;; Simulate an orphaned notification: delete the NotificationCard directly.
          ;; This mirrors what happens in prod when there is no Malli validation and a card is deleted (FK cascade deletes NotificationCard)
          ;; but the Notification row itself survives.
          (t2/delete! :model/NotificationCard :id (:payload_id notification))
          (testing "sanity: notification still exists but its payload record is gone"
            (is (t2/exists? :model/Notification :id (:id notification)))
            (is (not (t2/exists? :model/NotificationCard :id (:payload_id notification)))))
          (testing "sending the orphaned notification should delete it rather than crash forever"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Card no longer exists"
                 (#'notification.send/send-notification-sync!
                  (t2/select-one :model/Notification :id (:id notification))))))
          (testing "the notification should be deleted"
            (is (not (t2/exists? :model/Notification :id (:id notification))))))))))

(defn- email->attachment-line-count
  [email]
  (let [attachment (m/find-first #(= "text/csv" (:content-type %)) (:message email))]
    (if attachment
      (with-open [rdr (io/reader (:content attachment))]
        (count (line-seq rdr)))
      nil)))

(deftest card-attachment-limit-test
  (testing "#55522"
    (testing "by default card attachment returns all rows"
      (notification.tu/with-card-notification
        [notification {:card     {:dataset_query (mt/mbql-query orders)}
                       :handlers [@notification.tu/default-email-handler]}]
        (notification.tu/test-send-notification!
         notification
         {:channel/email
          (fn [emails]
            (is (= 18761 (email->attachment-line-count (first emails)))))})))
    (testing "respect attachment limit env if set"
      (mt/with-temporary-setting-values [attachment-row-limit 10]
        (notification.tu/with-card-notification
          [notification {:card     {:dataset_query (mt/mbql-query orders)}
                         :handlers [@notification.tu/default-email-handler]}]
          (notification.tu/test-send-notification!
           notification
           {:channel/email
            (fn [emails]
              (is (= 11 (email->attachment-line-count (first emails)))))}))))
    (testing "respect query limit if set"
      (notification.tu/with-card-notification
        [notification {:card     {:dataset_query (mt/mbql-query orders {:limit 10})}
                       :handlers [@notification.tu/default-email-handler]}]
        (notification.tu/test-send-notification!
         notification
         {:channel/email
          (fn [emails]
            (is (= 11 (email->attachment-line-count (first emails)))))})))
    (testing "attachment limit env > query limit"
      (mt/with-temporary-setting-values [attachment-row-limit 10]
        (notification.tu/with-card-notification
          [notification {:card     {:dataset_query (mt/mbql-query orders {:limit 20})}
                         :handlers [@notification.tu/default-email-handler]}]
          (notification.tu/test-send-notification!
           notification
           {:channel/email
            (fn [emails]
              (is (= 11 (email->attachment-line-count (first emails)))))}))))))

(defn- latest-run-id
  [notification-id]
  (or (t2/select-one-pk :model/TaskRun :notification_id notification-id {:order-by [[:id :desc]]})
      (throw (ex-info "No task run found" {:notification-id notification-id}))))

(deftest audit-alert-send-event-test
  (testing "When we send an alert, we also log the event:"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:audit-app}
       (notification.tu/with-card-notification [notification {:handlers [{:channel_type :channel/email,
                                                                          :recipients [{:type :notification-recipient/user
                                                                                        :user_id (mt/user->id :rasta)}
                                                                                       {:type :notification-recipient/raw-value
                                                                                        :details {:value "ngoc@metabase.com"}}]}]}]
         (notification/send-notification! notification :notification/sync? true)
         (is (=? {:topic    :alert-send
                  :user_id  (mt/user->id :crowberto)
                  :model    "Notification"
                  :model_id (:id notification)
                  :details  {:recipients [{:id (mt/user->id :rasta)}
                                          "ngoc@metabase.com"]
                             :filters    nil
                             :status     "delivered"
                             :run_id     (latest-run-id (:id notification))}}
                 (mt/latest-audit-log-entry :alert-send (:id notification)))))))))

(deftest audit-alert-send-event-failed-test
  (testing "When no message of an alert went out, the alert-send event is logged with status failed"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:audit-app}
       (notification.tu/with-card-notification
         [notification {:handlers [{:channel_type :channel/email
                                    :recipients   [{:type    :notification-recipient/user
                                                    :user_id (mt/user->id :rasta)}]}]}]
         (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (fn [_ _ _ _]
                                                                                {:message "SMTP is down"})]
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                 (notification/send-notification! notification :notification/sync? true))))
         (let [entry (mt/latest-audit-log-entry :alert-send (:id notification))]
           (is (=? {:topic   :alert-send
                    :details {:recipients [{:id (mt/user->id :rasta)}]
                              :status     "failed"
                              :run_id     (latest-run-id (:id notification))}}
                   entry))
           (testing "the delivery errors stay out of the event"
             (is (= #{:recipients :filters :status :run_id}
                    (set (keys (:details entry))))))))))))

(deftest audit-alert-send-event-partial-test
  (testing "When one handler of an alert delivers and another fails, the alert-send event has status partial"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:audit-app}
       (notification.tu/with-card-notification
         [notification {:handlers [{:channel_type :channel/email
                                    :recipients   [{:type    :notification-recipient/user
                                                    :user_id (mt/user->id :rasta)}]}
                                   {:channel_type :channel/email
                                    :recipients   [{:type    :notification-recipient/user
                                                    :user_id (mt/user->id :lucky)}]}]}]
         (let [rasta?   (fn [handler] (some #(= (mt/user->id :rasta) (:user_id %)) (:recipients handler)))
               refusal  (fn [_ _ handler _] (when (rasta? handler) {:message "SMTP is down"}))]
           (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! refusal]
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                   (notification/send-notification! notification :notification/sync? true)))))
         (is (=? {:topic   :alert-send
                  :details {:recipients [{:id (mt/user->id :rasta)} {:id (mt/user->id :lucky)}]
                            :status     "partial"
                            :run_id     (latest-run-id (:id notification))}}
                 (mt/latest-audit-log-entry :alert-send (:id notification)))))))))

(deftest no-recipients-skips-the-send-test
  (testing "When an alert builds no message and nothing fails, the send is skipped with the reason No recipients"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:audit-app}
       (notification.tu/with-card-notification
         [notification {:notification-card {:send_once true}
                        :handlers          [{:channel_type :channel/email
                                             :recipients   []}]}]
         (let [calls (atom 0)]
           (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (fn [& _] (swap! calls inc) nil)]
             (is (= {:status :skipped :skip_reason "No recipients"}
                    (notification/send-notification! notification :notification/sync? true))))
           (testing "premise: no message was sent"
             (is (zero? @calls))))
         (testing "no alert-send event is logged"
           (is (nil? (mt/latest-audit-log-entry :alert-send (:id notification)))))
         (testing "a send-once alert stays active"
           (is (true? (t2/select-one-fn :active :model/Notification :id (:id notification))))))))))

(deftest one-handler-without-recipients-test
  (testing "When one handler builds no message and another delivers, the send counts as delivered"
    (mt/when-ee-evailable
     (mt/with-premium-features #{:audit-app}
       (notification.tu/with-card-notification
         [notification {:handlers [{:channel_type :channel/email
                                    :recipients   []}
                                   {:channel_type :channel/email
                                    :recipients   [{:type    :notification-recipient/user
                                                    :user_id (mt/user->id :rasta)}]}]}]
         (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (constantly nil)]
           (is (= {:status :sent}
                  (notification/send-notification! notification :notification/sync? true))))
         (is (=? {:topic   :alert-send
                  :details {:recipients [{:id (mt/user->id :rasta)}]
                            :status     "delivered"
                            :run_id     (latest-run-id (:id notification))}}
                 (mt/latest-audit-log-entry :alert-send (:id notification)))))))))

(deftest audit-alert-send-event-async-test
  (testing "An alert that is sent asynchronously logs the alert-send event with the run of its send"
    (mt/when-ee-evailable
     ;; the notification worker thread sees neither thread-local temp rows nor thread-local premium features
     (mt/test-helpers-set-global-values!
       (mt/with-premium-features #{:audit-app}
         (notification.tu/with-card-notification
           [notification {:handlers [{:channel_type :channel/email
                                      :recipients   [{:type    :notification-recipient/user
                                                      :user_id (mt/user->id :rasta)}]}]}]
           (notification/send-notification! notification :notification/sync? false)
           (let [entry (u/poll {:thunk       #(mt/latest-audit-log-entry :alert-send (:id notification))
                                :done?       some?
                                :timeout-ms  10000
                                :interval-ms 100})]
             (testing "premise: the worker thread logged the event"
               (is (some? entry)))
             (is (=? {:details {:status "delivered"
                                :run_id (latest-run-id (:id notification))}}
                     entry)))))))))

(deftest ^:parallel progress-value-column-test
  (testing "Progress charts should use progress.value column instead of first column"
    (let [goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)
          notification-card {:send_condition "goal_above"}
          card-part {:card {:display :progress
                            :visualization_settings {:progress.value "actual_value"
                                                     :progress.goal "Target"}}
                     :result {:data {:cols [{:name "ignore_me" :base_type :type/Integer}
                                            {:name "actual_value" :base_type :type/Integer}
                                            {:name "Target" :base_type :type/Integer}]
                                     :rows [[999 120 100]]}}}]
      (is (true? (goal-met? notification-card card-part))
          "Should return true when actual_value (120) >= Target (100)"))))

(deftest ^:parallel progress-value-fallback-test
  (testing "Progress charts should fall back to first numeric column when no progress.value is set"
    (let [goal-met? (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)
          notification-card {:send_condition "goal_above"}
          card-part {:card {:display :progress
                            :visualization_settings {:progress.goal "Target"}}
                     :result {:data {:cols [{:name "text_col" :base_type :type/Text}
                                            {:name "numeric_col" :base_type :type/Integer}
                                            {:name "Target" :base_type :type/Integer}]
                                     :rows [["text" 120 100]]}}}]
      (is (true? (goal-met? notification-card card-part))
          "Should return true when first numeric column (120) >= Target (100)"))))

(deftest ^:parallel goal-met-test
  (let [alert-above-pulse {:send_condition "goal_above"}
        alert-below-pulse {:send_condition "goal_below"}
        progress-result   (fn [val] {:card   {:display                :progress
                                              :visualization_settings {:progress.goal    5}}
                                     :result {:data {:rows [[val]]}}})
        timeseries-result (fn [val] {:card   {:display                :bar
                                              :visualization_settings {:graph.goal_value 5}}
                                     :result {:data {:cols [{:source :breakout}
                                                            {:name           "avg"
                                                             :source         :aggregation
                                                             :base_type      :type/Integer
                                                             :effective-type :type/Integer
                                                             :semantic_type  :type/Quantity}]
                                                     :rows [["2021-01-01T00:00:00Z" val]]}}})
        goal-met?           (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
    (testing "Progress bar"
      (testing "alert above"
        (testing "value below goal"  (is (false? (goal-met? alert-above-pulse (progress-result 4)))))
        (testing "value equals goal" (is (true? (goal-met? alert-above-pulse (progress-result 5)))))
        (testing "value above goal"  (is (true? (goal-met? alert-above-pulse (progress-result 6))))))
      (testing "alert below"
        (testing "value below goal"  (is (true? (goal-met? alert-below-pulse (progress-result 4)))))
        (testing "value equals goal (#10899)" (is (false? (goal-met? alert-below-pulse (progress-result 5)))))
        (testing "value above goal"  (is (false? (goal-met? alert-below-pulse (progress-result 6)))))))
    (testing "Timeseries"
      (testing "alert above"
        (testing "value below goal"  (is (false? (goal-met? alert-above-pulse (timeseries-result 4)))))
        (testing "value equals goal" (is (true? (goal-met? alert-above-pulse (timeseries-result 5)))))
        (testing "value above goal"  (is (true? (goal-met? alert-above-pulse (timeseries-result 6))))))
      (testing "alert below"
        (testing "value below goal"  (is (true? (goal-met? alert-below-pulse (timeseries-result 4)))))
        (testing "value equals goal" (is (false? (goal-met? alert-below-pulse (timeseries-result 5)))))
        (testing "value above goal"  (is (false? (goal-met? alert-below-pulse (timeseries-result 6)))))))))
