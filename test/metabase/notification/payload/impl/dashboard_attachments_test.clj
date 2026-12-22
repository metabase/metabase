(ns metabase.notification.payload.impl.dashboard-attachments-test
  "Attachment, PDF and subject tests of stored dashboard notifications sent through the scheduled job's path."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.payload.impl.dashboard-attachments-test]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.channel.core :as channel]
   [metabase.channel.email.result-attachment :as email.result-attachment]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.shared :as channel.shared]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.dashboard-test-util :as dashboard.tu]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.payload.temp-storage :as notification.temp-storage]
   [metabase.notification.task.send :as notification.task.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.random :as random]))

(set! *warn-on-reflection* true)

(defn- send-through-job!
  "Send the stored `notification` as the SendNotification job does for its first subscription, without capturing the
  channel sends."
  [notification]
  (#'notification.task.send/send-notification* (-> notification :subscriptions first :id)))

(defn- dashcards
  "The `:dashboard_subscription_dashcards` of the stored `notification`."
  [notification]
  (-> notification :payload :dashboard_subscription_dashcards))

(defn- result-attachment!
  [part _download-level _providers _dir]
  (let [{{{:keys [rows]} :data, :as result} :result} (channel.shared/maybe-realize-data-rows part)]
    (when (seq rows)
      [(let [^java.io.ByteArrayOutputStream baos (java.io.ByteArrayOutputStream.)]
         (with-open [os baos]
           (#'email.result-attachment/stream-api-results-to-export-format! os {:export-format :csv :format-rows? true} result)
           (let [output-string (.toString baos "UTF-8")]
             {:type         :attachment
              :content-type :csv
              :content      output-string})))])))

(defn- metadata->field-ref
  [{:keys [name field_ref]} enabled?]
  {:name name :field_ref field_ref :enabled enabled?})

(deftest dashboard-subscription-attachments-test
  (testing "Dashboard subscription attachments respect dashcard viz settings."
    (mt/with-fake-inbox
      (notification.tu/with-notification-testing-setup!
        (let [card (mt/card-with-metadata (dashboard.tu/checkins-query-card {:breakout [!day.date]}))
              ;; with the helper `metadata->field-ref` we turn column metadata into column field refs
              ;; with an additional key `:enabled`. Here the 1st col is enabled, and the 2nd is disabled
              viz  {:table.columns (mapv metadata->field-ref (:result_metadata card) [true false])}]
          (notification.tu/with-dashboard-notification
            [notification {:dashboard     {:name "just dash"}
                           :dashcards     [{:card        card
                                            :dashcard    {:visualization_settings viz}
                                            :include_csv true}]
                           :subscriptions [notification.tu/default-cron-subscription]
                           :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
            (mt/with-dynamic-fn-redefs [email.result-attachment/result-attachment result-attachment!]
              (send-through-job! notification)
              (is (= 1
                     (-> @mt/inbox
                         (get (:email (mt/fetch-user :rasta)))
                         last
                         :body
                         last
                         :content
                         str/split-lines
                         (->> (mapv #(str/split % #",")))
                         first
                         count))))))))))

(deftest attachments-test
  (dashboard.tu/tests!
   {:card (dashboard.tu/checkins-query-card {})}
   "csv"
   {:notification-dashcard {:include_csv true}
    :assert
    {:email
     (fn [_ [email]]
       (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs" true}
                                                             dashboard.tu/png-attachment
                                                             dashboard.tu/csv-attachment]})
              (mt/summarize-multipart-single-email email #"Aviary KPIs"))))}}
   "xlsx"
   {:notification-dashcard {:include_xls true}
    :assert
    {:email
     (fn [_ [email]]
       (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs" true}
                                                             dashboard.tu/png-attachment
                                                             dashboard.tu/xls-attachment]})
              (mt/summarize-multipart-single-email email #"Aviary KPIs"))))}}
   "no result should not include csv"
   {:card                  {:dataset_query (mt/mbql-query venues {:filter [:= $id -1]})}
    :notification-dashcard {:include_csv true}
    :assert
    {:email
     (fn [_ [email]]
       (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs" true}
                                                             ;; no result
                                                             dashboard.tu/png-attachment
                                                             ;; icon
                                                             dashboard.tu/png-attachment]})
              (mt/summarize-multipart-single-email email
                                                   #"Aviary KPIs"))))}}))

(deftest dashboard-sub-pivot-csv-attachment-test
  (testing "NotificationDashboardCard.pivot_results true produces a pivoted (not flat) CSV attachment (#49525)"
    (let [{:keys [dataset_query visualization_settings]} (api.pivots/pivot-card)
          header-col-count (fn [pivot?]
                             (let [col-count (atom nil)]
                               (dashboard.tu/do-test!
                                {:card                  {:dataset_query          dataset_query
                                                         :display                :pivot
                                                         :visualization_settings visualization_settings}
                                 :dashcard              {:visualization_settings visualization_settings}
                                 :notification-dashcard {:include_csv   true
                                                         :pivot_results pivot?}
                                 :assert
                                 {:email
                                  (fn [_ [email]]
                                    (let [csv-part (m/find-first #(= "text/csv" (:content-type %)) (:message email))]
                                      (reset! col-count (-> csv-part :content slurp str/split-lines first (str/split #",") count))))}})
                               @col-count))]
      (is (not= (header-col-count true) (header-col-count false))
          "the pivoted CSV header shape must differ from the flat CSV header shape"))))

(deftest cleanup-all-temp-files-test
  (notification.tu/with-dashboard-notification
    [notification {:dashboard     {:name        "Aviary KPIs"
                                   :description "How are the birds doing today?"}
                   :dashcards     [{:card {:name          dashboard.tu/card-name
                                           :dataset_query (mt/mbql-query orders {:limit 2})}}]
                   :notification  {:creator_id (mt/user->id :rasta)}
                   :subscriptions [notification.tu/default-cron-subscription]
                   :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
    (with-redefs [notification.temp-storage/temp-dir (delay (let [dir (io/file (System/getProperty "java.io.tmpdir")
                                                                               (str "metabase-test" (random/random-name)))]
                                                              (.mkdirs dir)
                                                              dir))
                  notification.payload.execute/cells-to-disk-threshold 1
                  channel/send!                      (fn [& _args]
                                                       (testing "sanity check that there are files there to cleanup"
                                                         (is (not-empty (.listFiles ^java.io.File @@#'notification.temp-storage/temp-dir)))))]
      (notification.tu/with-send-notification-sync
        (send-through-job! notification))
      (is (empty? (.listFiles ^java.io.File @@#'notification.temp-storage/temp-dir))))))

(deftest cleanup-series-temp-files-test
  (testing "the rows of the series of a dashcard saved to disk are deleted once the send is done"
    (let [mp    (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/limit 2))]
      (mt/with-temp [:model/Card {series-card-id :id} {:name "Orders series" :display :line :dataset_query query}]
        (notification.tu/with-dashboard-notification
          [notification {:dashboard     {:name "Orders"}
                         :dashcards     [{:card {:name "Orders" :display :line :dataset_query query}}]
                         :notification  {:creator_id (mt/user->id :rasta)}
                         :subscriptions [notification.tu/default-cron-subscription]
                         :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
          (let [dashboard-id (-> notification :payload :dashboard_id)
                dashcard-id  (-> notification dashcards first :dashboard_card_id)]
            (mt/with-temp [:model/DashboardCardSeries _ {:dashboardcard_id dashcard-id :card_id series-card-id :position 0}]
              (let [temp-dir   (doto (io/file (System/getProperty "java.io.tmpdir") (str "metabase-test" (random/random-name)))
                                 .mkdirs)
                    sent-files (atom nil)]
                (with-redefs [notification.temp-storage/temp-dir                   (delay temp-dir)
                              notification.payload.execute/cells-to-disk-threshold 1
                              channel/send!                                        (fn [& _args]
                                                                                     (reset! sent-files (vec (.listFiles temp-dir))))]
                  (notification.tu/with-javascript-visualization-stub
                    (notification.tu/with-send-notification-sync
                      (send-through-job! notification))
                    (is (= 2 (count @sent-files)))
                    (is (empty? (.listFiles temp-dir)))
                    (testing "and so are those of a dashboard PDF download"
                      (channel.render/render-dashboard-to-pdf dashboard-id (mt/user->id :rasta) [])
                      (is (empty? (.listFiles temp-dir))))))))))))))

(deftest dashboard-sub-attachment-only-test
  (notification.tu/with-dashboard-notification
    [notification {:dashboard     {:name "Aviary KPIs"}
                   :dashcards     [{:card        {:name          dashboard.tu/card-name
                                                  :dataset_query (mt/mbql-query orders {:limit 1})}
                                    :include_csv true}]
                   :notification  {:creator_id (mt/user->id :rasta)}
                   :subscriptions [notification.tu/default-cron-subscription]
                   :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)] {:attachment_only true})]}]
    (let [results (notification.tu/send-dashboard-notification! notification)]
      (is (= (dashboard.tu/rasta-dashsub-message
              {:message [{"Aviary KPIs"                                   true
                          "Dashboard content available in attached files" true}
                         dashboard.tu/png-attachment
                         dashboard.tu/csv-attachment]})
             (mt/summarize-multipart-single-email
              (first (:channel/email results))
              #"Aviary KPIs"
              #"Dashboard content available in attached files"))))))

(defn- do-with-executed-card-ids
  "Run `f` while recording the :card_id of every dashcard that actually executes, returning the atom of ids."
  [f]
  (let [executed (atom [])
        orig     (mt/original-fn #'notification.payload.execute/execute-dashboard-subscription-card)]
    (mt/with-dynamic-fn-redefs [notification.payload.execute/execute-dashboard-subscription-card
                                (fn [dashcard parameters opts]
                                  (swap! executed conj (:card_id dashcard))
                                  (orig dashcard parameters opts))]
      (f))
    executed))

(defn- send-attached-and-other-card!
  "Send a stored dashboard notification of a Dashboard holding an \"Attached Card\", attached as CSV, and an \"Other
  Card\", through `handlers`, and return the ids of both cards, the ids of the cards that executed, and the messages
  sent."
  [handlers]
  (notification.tu/with-dashboard-notification
    [notification {:dashboard     {:name "Aviary KPIs"}
                   :dashcards     [{:card        {:name          "Attached Card"
                                                  :dataset_query (mt/mbql-query orders {:limit 1})}
                                    :include_csv true}
                                   {:card {:name          "Other Card"
                                           :dataset_query (mt/mbql-query venues {:limit 1})}}]
                   :notification  {:creator_id (mt/user->id :rasta)}
                   :subscriptions [notification.tu/default-cron-subscription]
                   :handlers      handlers}]
    (let [[attached-id other-id] (map :card_id (dashcards notification))
          messages               (atom nil)
          executed               (do-with-executed-card-ids
                                  #(reset! messages (notification.tu/send-dashboard-notification! notification)))]
      {:attached-id attached-id
       :other-id    other-id
       :executed    @executed
       :messages    @messages})))

(deftest dashboard-sub-attachment-only-skips-unattached-cards-test
  (testing "attachment-only subscriptions only execute the cards selected for attachment (GDGT-2772)"
    (let [{:keys [attached-id executed]} (send-attached-and-other-card!
                                          [(notification.tu/email-handler [(mt/user->id :rasta)] {:attachment_only true})])]
      (is (= [attached-id] executed))))
  (testing "attachment-only + include_pdf still executes every card, since the PDF renders the whole dashboard"
    (let [{:keys [attached-id other-id executed]} (send-attached-and-other-card!
                                                   [(notification.tu/email-handler [(mt/user->id :rasta)]
                                                                                   {:attachment_only true
                                                                                    :include_pdf     true})])]
      (is (= #{attached-id other-id} (set executed)))))
  (testing "a slack channel executes every card"
    (let [{:keys [attached-id other-id executed]} (send-attached-and-other-card! [(notification.tu/slack-handler)])]
      (is (= #{attached-id other-id} (set executed)))))
  (testing "an attachment-only email beside a Slack handler executes every card, yet the email still sends only the attachments"
    (notification.tu/with-channel-fixtures [:channel/slack]
      (let [{:keys [attached-id other-id executed messages]}
            (send-attached-and-other-card!
             [(notification.tu/email-handler [(mt/user->id :rasta)] {:attachment_only true})
              (notification.tu/slack-handler)])
            [email] (:channel/email messages)
            [slack] (:channel/slack messages)]
        (is (= #{attached-id other-id} (set executed)))
        (is (= {:subject        "Aviary KPIs"
                :recipients     #{"rasta@metabase.com"}
                :message-type   :attachments
                :message        [{"Dashboard content available in attached files" true
                                  "Other Card"                                    false}
                                 dashboard.tu/png-attachment
                                 (assoc dashboard.tu/csv-attachment
                                        :file-name   "Attached Card.csv"
                                        :description "More results for 'Attached Card'")]
                :recipient-type nil}
               (mt/summarize-multipart-single-email email
                                                    #"Dashboard content available in attached files"
                                                    #"Other Card")))
        (is (= #{"Attached Card" "Other Card"}
               (into #{} (keep :alt_text) (:blocks slack))))))))

(deftest dashboard-sub-body-only-cards-use-display-limit-test
  (testing "cards not selected for attachment get the interactive display limit; attached cards keep the attachment limit (GDGT-2773)"
    (notification.tu/with-dashboard-notification
      [notification {:dashboard     {:name "Aviary KPIs"}
                     :dashcards     [{:card        {:name          "Attached Card"
                                                    :dataset_query (mt/mbql-query orders)}
                                      :include_csv true}
                                     {:card {:name          "Body Only Card"
                                             :dataset_query (mt/mbql-query orders)}}]
                     :notification  {:creator_id (mt/user->id :rasta)}
                     :subscriptions [notification.tu/default-cron-subscription]
                     :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
      (let [[attached-id body-only-id] (map :card_id (dashcards notification))
            row-counts                 (atom {})
            orig                       (mt/original-fn #'notification.payload.execute/execute-dashboard-subscription-card)]
        (mt/with-dynamic-fn-redefs [notification.payload.execute/execute-dashboard-subscription-card
                                    (fn [dashcard parameters opts]
                                      (u/prog1 (orig dashcard parameters opts)
                                        (swap! row-counts assoc (:card_id dashcard) (-> <> :result :row_count))))]
          (notification.tu/send-dashboard-notification! notification))
        (is (< 2000 (get @row-counts attached-id)) "attached card runs to the attachment limit")
        (is (= 2000 (get @row-counts body-only-id)) "body-only card gets the interactive display limit")))))

(defn- do-with-one-card-notification
  "Call `f` with a stored dashboard notification of a Dashboard \"Aviary KPIs\" holding one Card, with the properties
  `card`, sent by `handler`."
  [card handler f]
  (notification.tu/with-dashboard-notification
    [notification {:dashboard     {:name "Aviary KPIs"}
                   :dashcards     [{:card     (merge {:name          dashboard.tu/card-name
                                                      :dataset_query (mt/mbql-query orders {:limit 1})}
                                                     card)
                                    :dashcard {:row 0}}]
                   :notification  {:creator_id (mt/user->id :rasta)}
                   :subscriptions [notification.tu/default-cron-subscription]
                   :handlers      [handler]}]
    (f notification)))

(deftest dashboard-sub-include-pdf-test
  (testing "A handler with :include_pdf attaches a server-rendered PDF of the whole dashboard (#_subs)"
    (let [render-args (atom nil)]
      ;; Stub the renderer: avoid producing a real PDF, and capture the args it's called with.
      (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf
                                  (fn [dashboard-id user-id parameters & [_paper-key parts]]
                                    (reset! render-args {:dashboard-id dashboard-id
                                                         :user-id      user-id
                                                         :parameters   parameters
                                                         :parts        parts})
                                    (.getBytes "%PDF-1.4 stub" "UTF-8"))]
        (do-with-one-card-notification
         nil
         (notification.tu/email-handler [(mt/user->id :rasta)] {:include_pdf true})
         (fn [notification]
           (let [results (notification.tu/send-dashboard-notification! notification)]
             (testing "renderer is called with the subscription's dashboard id and resolved parameters"
               (is (= (-> notification :payload :dashboard_id) (:dashboard-id @render-args)))
               (is (= [] (:parameters @render-args))))
             (testing "the already-executed dashboard parts are handed to the renderer so queries aren't re-run"
               (is (some #(= :card (:type %))
                         (:parts @render-args))))
             (let [message  (:message (first (:channel/email results)))
                   pdf-part (some #(when (= "application/pdf" (:content-type %)) %) message)]
               (testing "the PDF attachment is named after the dashboard"
                 (is (= "Aviary KPIs.pdf" (:file-name pdf-part)))
                 (is (= java.net.URL (class (:content pdf-part)))))
               (testing "the email still includes its HTML body and the chart image"
                 (is (some #(= "image/png" (:content-type %)) message))
                 (is (some #(= "text/html; charset=utf-8" (:type %)) message)))))))))))

(deftest subscription-email-attachment-files-deleted-after-send-test
  (testing "the files the emails of a dashboard subscription attach exist while they are sent and are deleted once the send is done"
    (let [mp    (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                    (lib/aggregate (lib/count))
                    (lib/breakout (lib.metadata/field mp (mt/id :products :category))))]
      (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf (fn [& _] (.getBytes "%PDF-1.4 stub" "UTF-8"))]
        (notification.tu/with-dashboard-notification
          [notification {:dashboard     {:name "Products"}
                         :dashcards     [{:card        {:name          "Products by category"
                                                        :display       :bar
                                                        :dataset_query query}
                                          :include_csv true
                                          :include_xls true}]
                         :notification  {:creator_id (mt/user->id :rasta)}
                         :subscriptions [notification.tu/default-cron-subscription]
                         :handlers      [(notification.tu/email-handler [(mt/user->id :rasta) "user@example.com"]
                                                                        {:include_pdf true})]}]
          (let [attempts (notification.tu/do-with-recorded-email-attachments
                          (constantly false)
                          #(mt/with-test-user nil
                             (send-through-job! notification)))]
            (testing "one email for the user and one for the external address, which share the files"
              (is (= 2 (count attempts)))
              (is (every? #(= #{"csv" "xlsx" "pdf" "png"} (notification.tu/attachment-extensions %)) attempts))
              (is (every? #(every? :exists? %) attempts)))
            (is (empty? (notification.tu/left-attachment-files attempts)))))))))

(deftest dashboard-sub-no-pdf-by-default-test
  (testing "Without :include_pdf, the renderer is not invoked and no PDF is attached"
    (let [called? (atom false)]
      (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf
                                  (fn [& _] (reset! called? true) (byte-array 0))]
        (do-with-one-card-notification
         nil
         (notification.tu/email-handler [(mt/user->id :rasta)])
         (fn [notification]
           (let [results (notification.tu/send-dashboard-notification! notification)]
             (is (false? @called?))
             (is (= (dashboard.tu/rasta-dashsub-message
                     {:message [{"Aviary KPIs" true}
                                dashboard.tu/png-attachment]})
                    (mt/summarize-multipart-single-email
                     (first (:channel/email results))
                     #"Aviary KPIs"))))))))))

(defn- send-email-dashsub-with-details!
  "Send a one-card dashboard notification named \"Aviary KPIs\" to rasta through an email handler with `details`, and
  return the captured email."
  [details]
  (do-with-one-card-notification
   nil
   (notification.tu/email-handler [(mt/user->id :rasta)] details)
   (fn [notification]
     (-> (notification.tu/send-dashboard-notification! notification)
         :channel/email
         first))))

(deftest dashboard-sub-custom-subject-test
  (testing "An email handler with :subject sends it as the subject and keeps the dashboard name in the body (#63305)"
    (is (= (dashboard.tu/rasta-dashsub-message {:subject "Aviary KPIs, Account A"})
           (mt/summarize-multipart-single-email
            (send-email-dashsub-with-details! {:subject "Aviary KPIs, Account A"})
            #"Aviary KPIs")))))

(deftest dashboard-sub-custom-subject-is-literal-test
  (testing "Template syntax in a custom subject is sent as typed, not resolved against the payload"
    (is (= "{{payload.dashboard.id}} report"
           (:subject (send-email-dashsub-with-details! {:subject "{{payload.dashboard.id}} report"}))))))

(deftest dashboard-sub-without-subject-uses-dashboard-name-test
  (testing "An email handler without :subject keeps the dashboard name as the subject"
    (is (= "Aviary KPIs"
           (:subject (send-email-dashsub-with-details! {}))))))

(deftest dashboard-sub-slack-include-pdf-test
  (testing "A Slack handler with :include_pdf renders the dashboard PDF and carries it on the message"
    (notification.tu/with-channel-fixtures [:channel/slack]
      (do-with-one-card-notification
       {:display :line}
       (notification.tu/slack-handler {:include_pdf true})
       (fn [notification]
         (let [render-args (atom nil)]
           (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf
                                       (fn [dashboard-id user-id parameters & [_paper-key parts]]
                                         (reset! render-args {:dashboard-id dashboard-id :user-id user-id
                                                              :parameters parameters :parts parts})
                                         (.getBytes "%PDF-1.4 stub" "UTF-8"))]
             (dashboard.tu/slack-test-setup!
              (let [results (notification.tu/send-dashboard-notification! notification)
                    msg     (first (:channel/slack results))]
                (testing "renderer is called with the subscription's dashboard id"
                  (is (= (-> notification :payload :dashboard_id) (:dashboard-id @render-args))))
                (testing "the slack message carries the rendered PDF"
                  (is (bytes? (-> msg :pdf :bytes)))
                  (is (str/ends-with? (-> msg :pdf :filename) ".pdf")))
                (testing "it's a single message: no chart-image blocks, title/link ride along as the PDF caption"
                  (is (empty? (:blocks msg)))
                  (is (str/includes? (-> msg :pdf :comment) "Aviary KPIs"))))))))))))

(deftest dashboard-sub-slack-no-pdf-sends-images-test
  (testing "Without :include_pdf, Slack still sends chart images and no PDF"
    (notification.tu/with-channel-fixtures [:channel/slack]
      (do-with-one-card-notification
       {:display :line}
       (notification.tu/slack-handler)
       (fn [notification]
         (dashboard.tu/slack-test-setup!
          (let [results (notification.tu/send-dashboard-notification! notification)
                msg     (first (:channel/slack results))]
            (is (nil? (:pdf msg)))
            (is (some #(= "image" (:type %)) (:blocks msg))))))))))
