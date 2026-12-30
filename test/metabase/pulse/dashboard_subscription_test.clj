(ns metabase.pulse.dashboard-subscription-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.pulse.dashboard-subscription-test]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [hiccup.core :refer [html]]
   [medley.core :as m]
   [metabase.channel.core :as channel]
   [metabase.channel.email.result-attachment :as email.result-attachment]
   [metabase.channel.impl.slack :as channel.slack]
   [metabase.channel.render.body :as body]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.shared :as channel.shared]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.payload.temp-storage :as notification.temp-storage]
   [metabase.notification.test-util :as notification.tu]
   [metabase.parameters.shared :as shared.params]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.query-processor.pivot.test-util :as api.pivots]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.random :as random]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn do-with-dashboard-sub-for-card
  "Creates a Pulse, Dashboard, and other relevant rows for a `card` (using `pulse` and `pulse-card` properties if
  specified), then invokes

    (f pulse)"
  [{:keys [dashboard pulse pulse-card channel card dashcard]
    :or   {channel :email}}
   f]
  (mt/with-temp [:model/Pulse         {pulse-id :id, :as pulse} (merge {:name         "Aviary KPIs"
                                                                        :dashboard_id (u/the-id dashboard)}
                                                                       pulse)
                 :model/PulseCard     _ (merge {:pulse_id pulse-id
                                                :card_id  (u/the-id card)
                                                :position 0}
                                               pulse-card)
                 :model/DashboardCard _ (merge {:dashboard_id (u/the-id dashboard)
                                                :row          0
                                                :card_id      (u/the-id card)}
                                               dashcard)
                 :model/PulseChannel  {pc-id :id} (case channel
                                                    :email
                                                    {:pulse_id pulse-id}

                                                    :slack
                                                    {:pulse_id     pulse-id
                                                     :channel_type "slack"
                                                     :details      {:channel "#general"}})]
    (if (= channel :email)
      (mt/with-temp [:model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                     :pulse_channel_id pc-id}]
        (f pulse))
      (f pulse))))

(defmacro with-dashboard-sub-for-card
  "e.g.

    (with-dashboard-sub-for-card [pulse {:card my-card, :pulse pulse-properties, ...}]
      ...)"
  [[pulse-binding properties] & body]
  `(do-with-dashboard-sub-for-card ~properties (fn [~pulse-binding] ~@body)))

(defn- do-test!
  "Run a single Pulse test with a standard set of boilerplate. Creates Card, Pulse, and other related objects using
  `card`, `dashboard`, `pulse`, and `pulse-card` properties, then sends the Pulse; finally, test assertions in
  `assert` are invoked.  `assert` can contain `:email` and/or `:slack` assertions, which are used to test an email and
  Slack version of that Pulse respectively. `:assert` functions have the signature

    (f object-ids send-pulse!-response)

  Example:

    (do-test
     {:card   {:dataset_query (mt/mbql-query checkins)}
      :assert {:slack (fn [{:keys [pulse-id]} response]
                        (is (= {:sent pulse-id}
                               response)))}})"
  [{:keys [card dashboard dashcard pulse pulse-card fixture display], assertions :assert}]
  {:pre [(map? assertions) ((some-fn :email :slack) assertions)]}
  (doseq [channel-type [:email :slack]
          :let         [f (get assertions channel-type)]
          :when        f]
    (assert (fn? f))
    (notification.tu/with-channel-fixtures [(keyword "channel" (name channel-type))]
      (testing (format "sent to %s channel" channel-type)
        (mt/with-temp [:model/Dashboard     {dashboard-id :id} (->> dashboard
                                                                    (merge {:name "Aviary KPIs"
                                                                            :description "How are the birds doing today?"}))
                       :model/Card          {card-id :id} (merge {:name pulse.test-util/card-name
                                                                  :display (or display :line)} card)]
          (with-dashboard-sub-for-card [{pulse-id :id}
                                        {:card       card-id
                                         :creator_id (mt/user->id :rasta)
                                         :dashboard  dashboard-id
                                         :dashcard   dashcard
                                         :pulse      pulse
                                         :pulse-card pulse-card
                                         :channel    channel-type}]
            (letfn [(thunk* []
                      (f {:dashboard-id dashboard-id,
                          :card-id card-id,
                          :pulse-id pulse-id}
                         ((if (= :email channel-type)
                            :channel/email
                            :channel/slack)
                          (pulse.test-util/with-captured-channel-send-messages!
                            (mt/with-temporary-setting-values [site-url "https://testmb.com"]
                              (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))))))
                    (thunk []
                      (if fixture
                        (fixture {:dashboard-id dashboard-id,
                                  :card-id card-id,
                                  :pulse-id pulse-id} thunk*)
                        (thunk*)))]
              (case channel-type
                :email (thunk)
                :slack (pulse.test-util/slack-test-setup! (thunk))))))))))

(defn- tests!
  "Convenience for writing multiple tests using [[do-test]]. `common` is a map of shared properties as passed
  to [[do-test]] that is deeply merged with the individual maps for each test. Other args are alternating `testing`
  context messages and properties as passed to [[do-test]]:

    (tests
     ;; shared properties used for both tests
     {:card {:dataset_query (mt/mbql-query)}}

     \"Test 1\"
     {:assert {:email (fn [_object-ids _response] (is ...))}}

     \"Test 2\"
     ;; override just the :display property of the Card
     {:card   {:display \"table\"}
      :assert {:email (fn [_object-ids _response] (is ...))}})"
  [common & {:as message->m}]
  (doseq [[message m] message->m]
    (testing message
      (do-test! (merge-with merge common m)))))

(defn- rasta-dashsub-message
  [& [data]]
  (merge {:subject       "Aviary KPIs"
          :recipients    #{"rasta@metabase.com"}
          :message-type  :attachments,
          :message        [{"Aviary KPIs" true}
                           pulse.test-util/png-attachment]
          :recipient-type nil}
         data))

(defn do-with-dashboard-fixture-for-dashboard
  "Impl for [[with-link-card-fixture-for-dashboard]]."
  [dashboard thunk]
  (let [dashboard-id          (:id dashboard)
        link-card-viz-setting (fn [model id]
                                {:virtual_card {:display "link"}
                                 :link         {:entity {:id    id
                                                         :model model}}})
        rasta-id              (mt/user->id :rasta)
        rasta-pc-id           (t2/select-one-fn :id :model/Collection :personal_owner_id rasta-id)]
    (mt/with-temp
      [:model/Collection    {coll-id :id}      {:name        "Linked collection name"
                                                :description "Linked collection desc"
                                                :location    (format "/%d/" rasta-pc-id)}
       :model/Database      {db-id :id}        {:name        "Linked database name"
                                                :description "Linked database desc"}
       :model/Table         {table-id :id}     {:db_id        db-id
                                                :name        "Linked table name"
                                                :display_name "Linked table dname"
                                                :description "Linked table desc"}
       :model/Card          {card-id :id}      {:name          "Linked card name"
                                                :description   "Linked card desc"
                                                :display       "bar"
                                                :collection_id coll-id}
       :model/Card          {model-id :id}     {:type          :model
                                                :name          "Linked model name"
                                                :description   "Linked model desc"
                                                :display       "table"
                                                :collection_id coll-id}
       :model/Dashboard     {dash-id :id}      {:name          "Linked Dashboard name"
                                                :description   "Linked Dashboard desc"
                                                :collection_id coll-id}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    1
                                                :visualization_settings (link-card-viz-setting "collection" coll-id)}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    2
                                                :visualization_settings (link-card-viz-setting "database" db-id)}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    3
                                                :visualization_settings (link-card-viz-setting "table" table-id)}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    4
                                                :visualization_settings (link-card-viz-setting "dashboard" dash-id)}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    5
                                                :visualization_settings (link-card-viz-setting "card" card-id)}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    6
                                                :visualization_settings (link-card-viz-setting "dataset" model-id)}
       :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                :row                    7
                                                :visualization_settings {:virtual_card {:display "link"}
                                                                         :link         {:url "https://metabase.com"}}}]
      (thunk {:collection-owner-id rasta-id
              :collection-id       coll-id
              :database-id         db-id
              :table-id            table-id
              :card-id             card-id
              :model-id            model-id
              :dashboard-id        dash-id
              :url                 "https://metabase.com"}))))

(defmacro with-link-card-fixture-for-dashboard
  "Given a dashboard, prepare a list of linkcards that connected to it and execute the body."
  {:style/indent 2}
  [dashboard [binding] & body]
  `(do-with-dashboard-fixture-for-dashboard
    ~dashboard
    (fn [~binding] ~@body)))

(def ^:private slack-branding-text
  {:text "Made with Metabase :blue_heart:"
   :type "mrkdwn"})

(defn- default-slack-blocks
  [dashboard-id card-ids]
  (concat
   [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
    {:type "section"
     :fields
     [{:type "mrkdwn" :text (format "<https://testmb.com/dashboard/%d|*Sent from Metabase Test by Rasta Toucan*>" dashboard-id)}
      slack-branding-text]}]
   (apply concat
          (for [card-id card-ids]
            (let [id (t2/select-one-pk :model/DashboardCard :dashboard_id dashboard-id :card_id card-id)]
              [{:type "section"
                :text {:type "mrkdwn"
                       :text (format "<https://testmb.com/dashboard/%d#scrollTo=%d|Test card>"
                                     dashboard-id
                                     id)
                       :verbatim true}}
               {:type "image" :slack_file {:id (format "%s.png" pulse.test-util/card-name)} :alt_text pulse.test-util/card-name}])))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                     Tests                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn execute-dashboard
  [& args]
  (let [dashboard-result (apply notification.payload.execute/execute-dashboard args)]
    (map channel.shared/maybe-realize-data-rows dashboard-result)))

(deftest ^:parallel execute-dashboard-test
  (testing "it runs for each non-virtual card"
    (mt/with-temp [:model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-2 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-1}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-2}]
      (let [result (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)]
        (is (malli= [:sequential
                     {:min 2, :max 2}
                     [:map
                      [:card     :map]
                      [:dashcard :map]
                      [:result   :map]
                      [:type     [:= :card]]]]
                    result))))))

(deftest ^:parallel execute-dashboard-test-2
  (testing "hides empty card when card.hide_empty is true and there are no results."
    (mt/with-temp [:model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-2 :id} {:dataset_query (assoc-in (mt/mbql-query venues) [:query :limit] 0)}
                   :model/Card          {card-id-3 :id} {:dataset_query (assoc-in (mt/mbql-query venues) [:query :limit] 0)}
                   :model/Card          {card-id-4 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-1}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-2 :visualization_settings {:card.hide_empty true}}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-3}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-4}]
      (let [result (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)]
        (is (= 3 (count result)))))))

(deftest ^:parallel execute-dashboard-test-3
  (testing "dashboard cards are ordered correctly -- by rows, and then by columns (#17419)"
    (mt/with-temp [:model/Card          {card-id-1 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-2 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card          {card-id-3 :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-1 :row 1 :col 0}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-2 :row 0 :col 1}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id-3 :row 0 :col 0}]
      (let [result (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)]
        (is (= [card-id-3 card-id-2 card-id-1]
               (map #(-> % :card :id) result)))))))

(deftest ^:parallel execute-dashboard-test-4
  (testing "virtual (text) cards are returned as a viz settings map"
    (mt/with-temp [:model/Card          _ {:dataset_query (mt/mbql-query venues)}
                   :model/Card          _ {:dataset_query (mt/mbql-query venues)}
                   :model/Dashboard     {dashboard-id :id, :as dashboard} {:name "Birdfeed Usage"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :visualization_settings {:virtual_card {}, :text "test"}}]
      (is (= [{:virtual_card {} :text "test" :type :text}]
             (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil))))))

(deftest basic-table-test
  (tests!
   {:pulse {:skip_if_empty false} :display :table}
   "9 results, so no attachment aside from dashboard icon"
   {:card (pulse.test-util/checkins-query-card {:aggregation nil, :limit 9})

    :fixture
    (fn [_ thunk]
      (mt/with-dynamic-fn-redefs [body/attached-results-text
                                  (pulse.test-util/wrap-function (mt/original-fn #'body/attached-results-text))]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (is (= (rasta-dashsub-message
               {:message [{;; No "Pulse:" prefix
                           "Aviary KPIs" true
                           ;; Includes dashboard description
                           "How are the birds doing today?" true
                           ;; Includes name of subscription creator
                           "Sent by Rasta Toucan" true
                           ;; Includes everything
                           "More results have been included" false
                           ;; Inline table
                           "ID</th>" true
                           ;; Links to source dashboard
                           "<a class=\\\"title\\\" href=\\\"https://testmb.com/dashboard/\\d+\\\"" true
                           ;; Links to Metabase instance
                           "Sent from <a href=\\\"https://testmb.com\\\"" true
                           ;; Links to subscription management page in account settings
                           "\\\"https://testmb.com/account/notifications\\\"" true
                           "Manage your subscriptions" true}
                          pulse.test-util/png-attachment]})
              (mt/summarize-multipart-single-email email
                                                   #"Aviary KPIs"
                                                   #"How are the birds doing today?"
                                                   #"Sent by Rasta Toucan"
                                                   #"More results have been included"
                                                   #"ID</th>"
                                                   #"<a class=\"title\" href=\"https://testmb.com/dashboard/\d+\""
                                                   #"Sent from <a href=\"https://testmb.com\""
                                                   #"\"https://testmb.com/account/notifications\""
                                                   #"Manage your subscriptions"))))
     :slack
     (fn [{:keys [card-id dashboard-id]} [pulse-results]]
       ;; If we don't force the thunk, the rendering code will never execute and attached-results-text won't be
       ;; called
       (testing "\"more results in attachment\" text should not be present for Slack Pulses"
         (testing "Pulse results"
           (is (= {:channel "#general"
                   :blocks (default-slack-blocks dashboard-id [card-id])}
                  pulse-results)))
         (testing "attached-results-text should be invoked exactly once"
           (is (= 1
                  (count (pulse.test-util/input (mt/dynamic-value #'body/attached-results-text))))))
         (testing "attached-results-text should return nil since it's a slack message"
           (is (= [nil]
                  (pulse.test-util/output (mt/dynamic-value #'body/attached-results-text)))))))}}))

(deftest virtual-card-test
  (tests!
   {:pulse {:skip_if_empty false}, :dashcard {:row 0, :col 0}}
   "Dashboard subscription that includes a virtual (markdown) card"
   {:card (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [{dashboard-id :dashboard-id} thunk]
      (mt/with-temp [:model/DashboardCard _ {:dashboard_id dashboard-id
                                             :row 1
                                             :col 1
                                             :visualization_settings {:text "# header"}}]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (testing "Markdown cards are included in email subscriptions"
         (is (= (rasta-dashsub-message {:message [{"Aviary KPIs" true
                                                   "header"      true}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs"
                                                     #"header")))))

     :slack
     (fn [{:keys [card-id dashboard-id]} [pulse-results]]
       (let [id (t2/select-one-pk :model/DashboardCard :card_id card-id :dashboard_id dashboard-id)]
         (testing "Markdown cards are included in attachments list as :blocks sublists, and markdown is
                  converted to mrkdwn (Slack markup language)"
           (is (= {:channel "#general"
                   :blocks  [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
                             {:type "section"
                              :fields [{:type "mrkdwn" :text (format "<https://testmb.com/dashboard/%d|*Sent from Metabase Test by Rasta Toucan*>" dashboard-id)}
                                       slack-branding-text]}
                             {:type "section"
                              :text {:type "mrkdwn"
                                     :text (format "<https://testmb.com/dashboard/%d#scrollTo=%d|Test card>"
                                                   dashboard-id
                                                   id)
                                     :verbatim true}}
                             {:type "section" :text {:type "plain_text" :text "1,000"}}
                             {:type "section" :text {:type "mrkdwn" :text "*header*"}}]}
                  pulse-results)))))}}))

(deftest virtual-card-heading-test
  (tests!
   {:pulse {:skip_if_empty false}, :dashcard {:row 0, :col 0}}
   "Dashboard subscription that includes a virtual card. For heading cards we escape markdown, add a heading markdown, and don't subsitute tags."
   {:card (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [{dashboard-id :dashboard-id} thunk]
      (mt/with-temp [:model/DashboardCard _ {:dashboard_id dashboard-id
                                             :row 1
                                             :col 1
                                             :visualization_settings {:text "# header, quote isn't escaped" :virtual_card {:display "heading"}}}]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (testing "Markdown cards are included in email subscriptions"
         ;; The apostrophe arrives as `&apos;` now that heading text is escaped on its way into the body.
         (is (= (rasta-dashsub-message {:message [{"Aviary KPIs"                      true
                                                   "header, quote isn&apos;t escaped" true}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs"
                                                     #"header, quote isn&apos;t escaped")))))

     :slack
     (fn [{:keys [card-id dashboard-id]} [pulse-results]]
       (let [id (t2/select-one-pk :model/DashboardCard :card_id card-id :dashboard_id dashboard-id)]
         (testing "Markdown cards are included in attachments list as :blocks sublists, and markdown isn't
                  converted to mrkdwn (Slack markup language)"
           (is (= {:channel "#general"
                   :blocks [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
                            {:type "section"
                             :fields [{:type "mrkdwn" :text (format "<https://testmb.com/dashboard/%d|*Sent from Metabase Test by Rasta Toucan*>" dashboard-id)}
                                      slack-branding-text]}
                            {:type "section"
                             :text {:type "mrkdwn"
                                    :text (format "<https://testmb.com/dashboard/%d#scrollTo=%d|Test card>"
                                                  dashboard-id
                                                  id)
                                    :verbatim true}}
                            {:type "section" :text {:type "plain_text" :text "1,000"}}
                            {:type "section" :text {:type "mrkdwn" :text "*# header, quote isn't escaped*"}}]}
                  pulse-results)))))}}))

(deftest dashboard-filter-test
  (with-redefs [channel.slack/attachment-text-length-limit 15]
    (tests!
     {:pulse     {:skip_if_empty false}
      :dashboard pulse.test-util/test-dashboard}
     "Dashboard subscription that includes a dashboard filters"
     {:card (pulse.test-util/checkins-query-card {})

      :fixture
      (fn [_ thunk]
        (thunk))

      :assert
      {:email
       (fn [_ [email]]
         (testing "Markdown cards are included in email subscriptions"
           (is (= (rasta-dashsub-message {:message [{"Aviary KPIs" true
                                                     "<a class=\\\"title\\\" href=\\\"https://testmb.com/dashboard/\\d+\\?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021\\\"" true}
                                                    pulse.test-util/png-attachment]})
                  (mt/summarize-multipart-single-email email #"Aviary KPIs"
                                                       #"<a class=\"title\" href=\"https://testmb.com/dashboard/\d+\?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021\"")))))

       :slack
       (fn [{:keys [card-id dashboard-id]} [message]]
         (let [{:keys [id]} (t2/select-one :model/DashboardCard :dashboard_id dashboard-id :card_id card-id)]
           (testing "Markdown cards are included in attachments list as :blocks sublists, and markdown is
                   converted to mrkdwn (Slack markup language) and truncated appropriately"
             (is (= {:channel "#general"
                     :blocks  [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
                               {:type "section"
                                :fields [{:type "mrkdwn" :text "*State*\nCA, NY…"} {:type "mrkdwn" :text "*Quarter and Y…"}]}
                               {:type "section"
                                :fields
                                [{:type "mrkdwn"
                                  :text
                                  (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021|*Sent from Metabase Test by Rasta Toucan*>"
                                          dashboard-id)}
                                 slack-branding-text]}
                               {:type "section"
                                :text {:type "mrkdwn"
                                       :text (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021#scrollTo=%d|Test card>"
                                                     dashboard-id
                                                     id)
                                       :verbatim true}}
                               {:type "section" :text {:type "plain_text" :text "1,000"}}]}
                    message)))))}})))

(deftest dashboard-filter-with-empty-default-test
  (tests!
   {:pulse     {:skip_if_empty false}
    :dashboard (update pulse.test-util/test-dashboard :parameters
                       (fn [params]
                         (for [param params]
                           (cond-> param
                             (= "State" (:name param)) (assoc :default [])))))}
   "Dashboard subscription whose text filter had its default value cleared to [] still sends (#76854)"
   {:card (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [_ thunk]
      (thunk))

    :assert
    {:email
     (fn [_ [email]]
       (testing "The subscription is delivered and the empty filter is left out"
         (is (some? email))
         (is (= (rasta-dashsub-message {:message [{"Aviary KPIs"      true
                                                   "Quarter and Year" true
                                                   "State"            false}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email
                                                     #"Aviary KPIs"
                                                     #"Quarter and Year"
                                                     #"State")))))}}))

(deftest dashboard-filter-html-escaping-test
  (let [name-html  "<b>Bold</b>"
        value-html "R&D <i>x</i>"]
    (tests!
     {:pulse     {:skip_if_empty false}
      :dashboard (update pulse.test-util/test-dashboard :parameters
                         (fn [params]
                           (for [param params]
                             (cond-> param
                               (= "State" (:name param)) (assoc :name    name-html
                                                                :default [value-html])))))}
     "Dashboard subscription whose filter name and value contain HTML delivers them escaped"
     {:card (pulse.test-util/checkins-query-card {})

      :fixture
      (fn [_ thunk]
        (thunk))

      :assert
      {:email
       (fn [_ [email]]
         (let [html-body (-> email :message first :content)]
           (testing "the filter name and value arrive as text, not as markup"
             (is (not (str/includes? html-body name-html))
                 "filter name was not escaped")
             (is (not (str/includes? html-body value-html))
                 "filter value was not escaped")
             (is (str/includes? html-body "&lt;b&gt;Bold&lt;/b&gt;"))
             (is (str/includes? html-body "R&amp;D &lt;i&gt;x&lt;/i&gt;")))))}})))

(deftest filter-render-failure-doesnt-fail-subscription-test
  (tests!
   {:pulse     {:skip_if_empty false}
    :dashboard pulse.test-util/test-dashboard}
   "A filter that fails to render is skipped instead of failing the whole subscription"
   {:card (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [_ thunk]
      (mt/with-dynamic-fn-redefs [shared.params/value-string (fn [& _] (throw (ex-info "boom" {})))]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (testing "email is still delivered, with the broken filters left out"
         (is (= (rasta-dashsub-message {:message [{"Aviary KPIs" true
                                                   "State"       false}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs" #"State")))))

     :slack
     (fn [_ [message]]
       (testing "slack message is still delivered, with the broken filters left out"
         (is (some? message))
         (is (not (str/includes? (pr-str message) "*State*")))))}}))

(deftest dashboard-with-header-filters-test
  (tests!
   {:pulse     {:skip_if_empty false}
    :dashboard pulse.test-util/test-dashboard}
   "Dashboard subscription that includes a header card with inline_parameters"
   {:card (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [{dashboard-id :dashboard-id} thunk]
      (mt/with-temp [:model/DashboardCard _ {:dashboard_id dashboard-id
                                             :row 0
                                             :col 0
                                             :visualization_settings {:virtual_card {:display "heading"}
                                                                      :text "## Dashboard Header"}
                                             :inline_parameters ["63e719d0"]}]
        (mt/with-temporary-setting-values [site-name "Metabase Test"]
          (thunk))))

    :assert
    {:email
     (fn [_ [email]]
       (testing "Header card with inline parameters includes parameter values below header"
         (is (= (rasta-dashsub-message {:message [{"(?s)## Dashboard Header.*State.*CA, NY, and NJ" true}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email #"(?s)## Dashboard Header.*State.*CA, NY, and NJ")))))

     :slack
     (fn [{:keys [card-id dashboard-id]} [message]]
       (let [{:keys [id]} (t2/select-one :model/DashboardCard :dashboard_id dashboard-id :card_id card-id)]
         (testing "Header card with inline parameters includes parameter values below header"
           (is (= {:channel "#general"
                   :blocks  [{:type "header", :text {:type "plain_text", :text "Aviary KPIs", :emoji true}}
                             {:type "section",
                              :fields [{:type "mrkdwn", :text "*Quarter and Year*\nQ1, 2021"}]}
                             {:type "section",
                              :fields [{:type "mrkdwn",
                                        :text (str "<https://testmb.com/dashboard/"
                                                   dashboard-id
                                                   "?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021|*Sent from Metabase Test by Rasta Toucan*>")}
                                       slack-branding-text]}
                             {:type "section"
                              :text {:type "mrkdwn"
                                     :text (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021#scrollTo=%d|Test card>"
                                                   dashboard-id
                                                   id)
                                     :verbatim true}}
                             {:type "section", :text {:type "plain_text", :text "1,000"}}
                             {:type "section",
                              :text {:type "mrkdwn", :text "*## Dashboard Header*"},
                              :fields [{:type "mrkdwn", :text "*State*\nCA, NY, and NJ"}]}]}
                  message)))))}}))

(deftest dashboard-heading-html-escaping-test
  (let [heading-html "<b>Heading</b>"]
    (tests!
     {:pulse     {:skip_if_empty false}
      :dashboard pulse.test-util/test-dashboard}
     "Dashboard subscription whose heading card contains HTML delivers it escaped"
     {:card (pulse.test-util/checkins-query-card {})

      :fixture
      (fn [{dashboard-id :dashboard-id} thunk]
        (mt/with-temp [:model/DashboardCard _ {:dashboard_id            dashboard-id
                                               :row                    0
                                               :col                    0
                                               :visualization_settings {:virtual_card {:display "heading"}
                                                                        :text         heading-html}}]
          (thunk)))

      :assert
      {:email
       (fn [_ [email]]
         (let [html-body (-> email :message first :content)]
           (testing "the heading text arrives as text, not as markup"
             (is (not (str/includes? html-body heading-html))
                 "heading text was not escaped")
             (is (str/includes? html-body "&lt;b&gt;Heading&lt;/b&gt;")))))}})))

(deftest dashboard-with-dashcard-filters-test
  (tests!
   {:pulse     {:skip_if_empty false}
    :dashboard pulse.test-util/test-dashboard
    :dashcard  {:inline_parameters ["63e719d0"]}}
   "Dashboard subscription that includes a card with dashcard-level inline parameters"
   {:card (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [_ thunk]
      (mt/with-temporary-setting-values [site-name "Metabase Test"]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (testing "Dashcard with inline parameters includes parameter values below card title"
         (is (= (rasta-dashsub-message {:message [{"(?s)Test card.*State.*CA, NY, and NJ" true}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email #"(?s)Test card.*State.*CA, NY, and NJ")))))

     :slack
     (fn [{:keys [card-id dashboard-id]} [message]]
       (let [id (t2/select-one-pk :model/DashboardCard :dashboard_id dashboard-id :card_id card-id)]
         (testing "Dashcard with inline parameters shows State parameter in dashboard fields"
           (is (= {:channel "#general"
                   :blocks  [{:type "header", :text {:type "plain_text", :text "Aviary KPIs", :emoji true}}
                             {:type "section",
                              :fields [{:type "mrkdwn", :text "*Quarter and Year*\nQ1, 2021"}]}
                             {:type "section",
                              :fields [{:type "mrkdwn",
                                        :text (str "<https://testmb.com/dashboard/"
                                                   dashboard-id
                                                   "?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021|*Sent from Metabase Test by Rasta Toucan*>")}
                                       slack-branding-text]}
                             {:type "section",
                              :text {:type "mrkdwn",
                                     :text (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021#scrollTo=%d|Test card>"
                                                   dashboard-id
                                                   id),
                                     :verbatim true}}
                             {:type "section", :fields [{:type "mrkdwn", :text "*State*\nCA, NY, and NJ"}]}
                             {:type "section", :text {:type "plain_text", :text "1,000"}}]}
                  message)))))}}))

(deftest dashboard-with-link-card-test
  (tests!
   {:pulse     {:skip_if_empty false}
    :dashboard pulse.test-util/test-dashboard}
   "Dashboard that has link cards should render correctly"
   {:card    (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [{dashboard-id :dashboard-id} thunk]
      (with-link-card-fixture-for-dashboard (t2/select-one :model/Dashboard :id dashboard-id) [_]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (is (every?
            true?
            (-> (mt/summarize-multipart-single-email email
                                                     #"https://testmb\.com/collection/\d+"
                                                     #"Linked collection name"
                                                     #"Linked collection desc"
                                                     #"https://testmb\.com/browse/\d+"
                                                     #"Linked database name"
                                                     #"Linked database desc"
                                                     #"https://testmb\.com/question\?db=\d+table=\d+"
                                                     #"Linked table dname"
                                                     #"Linked table desc"
                                                     #"https://testmb\.com/question/\d+"
                                                     #"Linked card name"
                                                     #"Linked card desc"
                                                     #"https://testmb\.com/question/\d+"
                                                     #"Linked model name"
                                                     #"Linked model desc"
                                                     #"https://testmb\.com/dashboard/\d+"
                                                     #"Linked Dashboard name"
                                                     #"Linked Dashboard desc")
                (get "rasta@metabase.com")
                first
                :body
                first
                vals))))

     :slack
     (fn [{:keys [dashboard-id card-id]} [message]]
       (let [id (t2/select-one-pk :model/DashboardCard :dashboard_id dashboard-id :card_id card-id)]
         (is (=? {:channel "#general",
                  :blocks [{:type "header", :text {:type "plain_text", :text "Aviary KPIs", :emoji true}}
                           {:type "section",
                            :fields
                            [{:type "mrkdwn", :text "*State*\nCA, NY, and NJ"}
                             {:type "mrkdwn", :text "*Quarter and Year*\nQ1, 2021"}]}
                           {:type "section", :fields [{:type "mrkdwn"
                                                       :text #"<https://testmb\.com/dashboard/\d+\?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021\|\*Sent from Metabase Test by Rasta Toucan\*>"}
                                                      slack-branding-text]}
                           {:type "section"
                            :text {:type "mrkdwn"

                                   :text (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021#scrollTo=%d|Test card>"
                                                 dashboard-id
                                                 id)
                                   :verbatim true}}
                           {:type "section", :text {:type "plain_text", :text "1,000"}}
                           {:type "section",
                            :text
                            {:type "mrkdwn",
                             :text #"\*<https://testmb\.com/collection/\d+\|Linked collection name>\*\nLinked collection desc"}}
                           {:type "section",
                            :text
                            {:type "mrkdwn", :text #"\*<https://testmb\.com/browse/\d+\|Linked database name>\*\nLinked database desc"}}
                           {:type "section",
                            :text
                            {:type "mrkdwn",
                             :text #"\*<https://testmb\.com/question\?db=\d+&table=\d+\|Linked table dname>\*\nLinked table desc"}}
                           {:type "section",
                            :text
                            {:type "mrkdwn",
                             :text #"\*<https://testmb\.com/dashboard/\d+\|Linked Dashboard name>\*\nLinked Dashboard desc"}}
                           {:type "section",
                            :text {:type "mrkdwn", :text #"\*<https://testmb\.com/question/\d+\|Linked card name>\*\nLinked card desc"}}
                           {:type "section",
                            :text
                            {:type "mrkdwn", :text #"\*<https://testmb\.com/question/\d+\|Linked model name>\*\nLinked model desc"}}
                           {:type "section", :text {:type "mrkdwn", :text "*<https://metabase.com|https://metabase.com>*"}}]}
                 message))))}}))

(deftest mrkdwn-length-limit-test
  (with-redefs [channel.slack/block-text-length-limit 10]
    (tests!
     {:pulse {:skip_if_empty false}, :dashcard {:row 0, :col 0}}
     "Dashboard subscription that includes a Markdown card that exceeds Slack's length limit when converted to mrkdwn"
     {:card (pulse.test-util/checkins-query-card {})

      :fixture
      (fn [{dashboard-id :dashboard-id} thunk]
        (mt/with-temp [:model/DashboardCard _ {:dashboard_id dashboard-id
                                               :row 1
                                               :col 1
                                               :visualization_settings {:text "abcdefghijklmnopqrstuvwxyz"}}]
          (thunk)))

      :assert
      {:slack
       (fn [_object-ids [message]]
         (is (= {:type "section", :fields [{:type "mrkdwn", :text "(URL exce…"}
                                           slack-branding-text]}
                (second (:blocks message)))))}})))

(deftest archived-dashboard-test
  (tests!
   {:dashboard {:archived true}}
   "Dashboard subscriptions are not sent if dashboard is archived"
   {:card (pulse.test-util/checkins-query-card {})

    :assert
    {:slack
     (fn [_ messages]
       (is (empty? messages)))

     :email
     (fn [_ emails]
       (is (empty? emails)))}}))

(deftest use-default-values-test
  (testing "Dashboard Subscriptions SHOULD use default values for Dashboard parameters when running (#20516)"
    (mt/dataset test-data
      (mt/with-temp [:model/Dashboard {dashboard-id :id, :as dashboard} {:name       "20516 Dashboard"
                                                                         :parameters [{:name    "Category"
                                                                                       :slug    "category"
                                                                                       :id      "_MBQL_CATEGORY_"
                                                                                       :type    "category"
                                                                                       :default ["Doohickey"]}
                                                                                      {:name    "SQL Category"
                                                                                       :slug    "sql_category"
                                                                                       :id      "_SQL_CATEGORY_"
                                                                                       :type    "category"
                                                                                       :default ["Gizmo"]}]}]
        (testing "MBQL query"
          (mt/with-temp [:model/Card {mbql-card-id :id} {:name          "Orders"
                                                         :dataset_query (mt/mbql-query products
                                                                          {:fields   [$id $title $category]
                                                                           :order-by [[:asc $id]]
                                                                           :limit    2})}
                         :model/DashboardCard _ {:parameter_mappings [{:parameter_id "_MBQL_CATEGORY_"
                                                                       :card_id      mbql-card-id
                                                                       :target       [:dimension [:field (mt/id :products :category) nil]]}]
                                                 :card_id            mbql-card-id
                                                 :dashboard_id       dashboard-id}]
            (let [[mbql-results] (map :result (execute-dashboard (:id dashboard) (mt/user->id :rasta) (:parameters dashboard)))]
              (is (= [[2 "Small Marble Shoes"        "Doohickey"]
                      [3 "Synergistic Granite Chair" "Doohickey"]]
                     (mt/rows mbql-results))))))
        (testing "SQL Query"
          (mt/with-temp [:model/Card {sql-card-id :id} {:name          "Products (SQL)"
                                                        :dataset_query (mt/native-query
                                                                        {:query
                                                                         (str "SELECT id, title, category\n"
                                                                              "FROM products\n"
                                                                              "WHERE {{category}}\n"
                                                                              "ORDER BY id ASC\n"
                                                                              "LIMIT 2")

                                                                         :template-tags
                                                                         {"category"
                                                                          {:id           "_SQL_CATEGORY_TEMPLATE_TAG_"
                                                                           :name         "category"
                                                                           :display-name "Category"
                                                                           :type         :dimension
                                                                           :field-id     (mt/id :products :category)
                                                                           :widget-type  :category}}})}
                         :model/DashboardCard _ {:parameter_mappings [{:parameter_id "_SQL_CATEGORY_"
                                                                       :card_id      sql-card-id
                                                                       :target       [:dimension [:template-tag "category"]]}]
                                                 :card_id            sql-card-id
                                                 :dashboard_id       dashboard-id}]
            (let [[results] (map :result (execute-dashboard (:id dashboard) (mt/user->id :rasta) (:parameters dashboard)))]
              (is (= [[1  "Rustic Paper Wallet"   "Gizmo"]
                      [10 "Mediocre Wooden Table" "Gizmo"]]
                     (mt/rows results))))))))))

(deftest substitute-parameters-in-virtual-cards
  (testing "Parameters in virtual (text) cards should have parameter values substituted appropriately"
    (mt/with-temp [:model/Dashboard {dashboard-id :id :as dashboard} {:name "Params in Text Card Test"
                                                                      :parameters [{:name    "Category"
                                                                                    :slug    "category"
                                                                                    :id      "TEST_ID"
                                                                                    :type    "category"
                                                                                    :default ["Doohickey" "Gizmo"]}]}
                   :model/DashboardCard _ {:parameter_mappings [{:parameter_id "TEST_ID"
                                                                 :target       [:text-tag "foo"]}]
                                           :dashboard_id       dashboard-id
                                           :visualization_settings {:text "{{foo}}"}}]
      (is (= [{:text "Doohickey and Gizmo" :type :text}]
             (execute-dashboard (:id dashboard) (mt/user->id :rasta) (:parameters dashboard)))))))

(deftest no-native-perms-test
  (testing "A native query on a dashboard executes succesfully even if the subscription creator does not have native
           query permissions (#28947)"
    (mt/with-full-data-perms-for-all-users!
      (mt/with-temp [:model/Dashboard {dashboard-id :id, :as dashboard} {:name "Dashboard"}
                     :model/Card      {card-id :id} {:name          "Products (SQL)"
                                                     :dataset_query (mt/native-query
                                                                     {:query "SELECT * FROM venues LIMIT 1"})}
                     :model/DashboardCard _ {:dashboard_id dashboard-id
                                             :card_id      card-id}]
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (is (= [[1 "Red Medicine" 4 10.0646 -165.374 3]]
               (-> (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)
                   first :result :data :rows)))))))

(deftest actions-are-skipped-test
  (testing "Actions should be filtered out"
    (mt/with-temp
      [:model/Dashboard     {dashboard-id :id
                             :as dashboard}   {:name "Dashboard"}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:text "Markdown"}
                                               :row                    1}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "link"}
                                                                        :link         {:url "https://metabase.com"}}
                                               :row                    2}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "action"}}
                                               :row                    3}]
      (is (=? [{:text "Markdown"}
               {:text "### [https://metabase.com](https://metabase.com)"}]
              (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)))))
  (testing "Link cards are returned and info should be newly fetched"
    (mt/with-temp [:model/Dashboard dashboard {:name "Test Dashboard"}]
      (with-link-card-fixture-for-dashboard dashboard [{:keys [collection-owner-id
                                                               collection-id
                                                               database-id
                                                               table-id
                                                               card-id
                                                               model-id
                                                               dashboard-id]}]
        (mt/with-temporary-setting-values [site-url "https://testmb.com"]
          (let [site-url (system/site-url)]
            (testing "should returns all link cards and name are newly fetched"
              (doseq [[model id] [[:model/Card card-id]
                                  [:model/Table table-id]
                                  [:model/Database database-id]
                                  [:model/Dashboard dashboard-id]
                                  [:model/Collection collection-id]
                                  [:model/Card model-id]]]
                (t2/update! model :id id {:name (format "New %s name" (name model))}))
              (is (=? [{:text (format "### [New Collection name](%s/collection/%d)\nLinked collection desc" site-url collection-id)}
                       {:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text (format "### [New Dashboard name](%s/dashboard/%d)\nLinked Dashboard desc" site-url dashboard-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked card desc" site-url card-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked model desc" site-url model-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) collection-owner-id nil))))
            (testing "it should filter out models that current users does not have permission to read"
              (is (=? [{:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) (mt/user->id :lucky) nil))))))))))

(deftest iframe-cards-are-skipped-test
  (testing "iframe cards should be filtered out"
    (mt/with-temp
      [:model/Dashboard     {dashboard-id :id
                             :as dashboard}   {:name "Dashboard"}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:text "Markdown"}
                                               :row                    1}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "link"}
                                                                        :link         {:url "https://metabase.com"}}
                                               :row                    2}
       :model/DashboardCard _                 {:dashboard_id           dashboard-id
                                               :visualization_settings {:virtual_card {:display "iframe"}}
                                               :row                    3}]
      (is (=? [{:text "Markdown"}
               {:text "### [https://metabase.com](https://metabase.com)"}]
              (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)))))
  (testing "Link cards are returned and info should be newly fetched"
    (mt/with-temp [:model/Dashboard dashboard {:name "Test Dashboard"}]
      (with-link-card-fixture-for-dashboard dashboard [{:keys [collection-owner-id
                                                               collection-id
                                                               database-id
                                                               table-id
                                                               card-id
                                                               model-id
                                                               dashboard-id]}]
        (mt/with-temporary-setting-values [site-url "https://testmb.com"]
          (let [site-url (system/site-url)]
            (testing "should returns all link cards and name are newly fetched"
              (doseq [[model id] [[:model/Card card-id]
                                  [:model/Table table-id]
                                  [:model/Database database-id]
                                  [:model/Dashboard dashboard-id]
                                  [:model/Collection collection-id]
                                  [:model/Card model-id]]]
                (t2/update! model :id id {:name (format "New %s name" (name model))}))
              (is (=? [{:text (format "### [New Collection name](%s/collection/%d)\nLinked collection desc" site-url collection-id)}
                       {:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text (format "### [New Dashboard name](%s/dashboard/%d)\nLinked Dashboard desc" site-url dashboard-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked card desc" site-url card-id)}
                       {:text (format "### [New Card name](%s/question/%d)\nLinked model desc" site-url model-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) collection-owner-id nil))))
            (testing "it should filter out models that current users does not have permission to read"
              (is (=? [{:text (format "### [New Database name](%s/browse/%d)\nLinked database desc" site-url database-id)}
                       {:text (format "### [Linked table dname](%s/question?db=%d&table=%d)\nLinked table desc" site-url database-id table-id)}
                       {:text "### [https://metabase.com](https://metabase.com)"}]
                      (execute-dashboard (:id dashboard) (mt/user->id :lucky) nil))))))))))

(deftest document-link-card-test
  (mt/with-temp [:model/Collection    {coll-id :id}      {}
                 :model/Document      {doc-id :id}       {:name          "Linked document"
                                                          :document      {:type "doc" :content []}
                                                          :content_type  "application/json+vnd.prose-mirror"
                                                          :collection_id coll-id}
                 :model/Dashboard     {dashboard-id :id} {}
                 :model/DashboardCard _                  {:dashboard_id           dashboard-id
                                                          :visualization_settings {:virtual_card {:display "link"}
                                                                                   :link         {:entity {:id    doc-id
                                                                                                           :model "document"}}}}]
    (mt/with-temporary-setting-values [site-url "https://testmb.com"]
      (is (=? [{:text (format "### [Linked document](https://testmb.com/document/%d)" doc-id)}]
              (execute-dashboard dashboard-id (mt/user->id :crowberto) nil))))))

(deftest execute-dashboard-with-tabs-test
  (mt/with-temp
    [:model/Dashboard           {dashboard-id :id
                                 :as dashboard}   {:name "Dashboard"}
     :model/DashboardTab {tab-id-2 :id}    {:name         "The second tab"
                                            :position     1
                                            :dashboard_id dashboard-id}
     :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                            :position     0
                                            :dashboard_id dashboard-id}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-1
                                                   :row                    2
                                                   :visualization_settings {:text "Card 2 tab-1"}}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-1
                                                   :row                    1
                                                   :visualization_settings {:text "Card 1 tab-1"}}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-2
                                                   :row                    2
                                                   :visualization_settings {:text "Card 2 tab-2"}}
     :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       tab-id-2
                                                   :row                    1
                                                   :visualization_settings {:text "Card 1 tab-2"}}]
    (testing "tabs are correctly rendered"
      (is (= [{:text "The first tab", :type :tab-title}
              {:text "Card 1 tab-1", :type :text}
              {:text "Card 2 tab-1", :type :text}
              {:text "The second tab", :type :tab-title}
              {:text "Card 1 tab-2", :type :text}
              {:text "Card 2 tab-2", :type :text}]
             (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil))))))

(deftest execute-dashboard-with-empty-tabs-test
  (testing "Dashboard with one tab."
    (mt/with-temp
      [:model/Dashboard           {dashboard-id :id
                                   :as          dashboard}   {:name "Dashboard"}
       :model/DashboardTab {}                {:name         "The second tab"
                                              :position     1
                                              :dashboard_id dashboard-id}
       :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                              :position     0
                                              :dashboard_id dashboard-id}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    2
                                                     :visualization_settings {:text "Card 2 tab-1"}}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    1
                                                     :visualization_settings {:text "Card 1 tab-1"}}]
      (testing "Tab title is omitted (#45123)"
        (is (= [{:text "Card 1 tab-1", :type :text}
                {:text "Card 2 tab-1", :type :text}]
               (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil))))))
  (testing "Dashboard with multiple tabs"
    (mt/with-temp
      [:model/Dashboard           {dashboard-id :id
                                   :as          dashboard}   {:name "Dashboard"}
       :model/DashboardTab {}                {:name         "The second tab"
                                              :position     1
                                              :dashboard_id dashboard-id}
       :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                              :position     0
                                              :dashboard_id dashboard-id}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    2
                                                     :visualization_settings {:text "Card 2 tab-1"}}
       :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                     :dashboard_tab_id       tab-id-1
                                                     :row                    1
                                                     :visualization_settings {:text "Card 1 tab-1"}}]
      (testing "Tab title is omitted when only 1 tab contains cards."
        (is (= [{:text "Card 1 tab-1", :type :text}
                {:text "Card 2 tab-1", :type :text}]
               (execute-dashboard (:id dashboard) (mt/user->id :rasta) nil)))))))

(deftest skip-if-empty-drops-tab-without-results-test
  (testing "Tab whose cards have no results is left out with its title and heading when empty results are skipped (#57098)"
    (let [mp     (mt/metadata-provider)
          venues (lib.metadata/table mp (mt/id :venues))
          id-col (lib.metadata/field mp (mt/id :venues :id))]
      (mt/with-temp
        [:model/Card          {empty-card-id :id} {:name          "Empty card"
                                                   :dataset_query (-> (lib/query mp venues)
                                                                      (lib/filter (lib/= id-col -1)))}
         :model/Card          {full-card-id :id}  {:name          "Full card"
                                                   :dataset_query (lib/query mp venues)}
         :model/Dashboard     {dashboard-id :id}  {:name       "Dashboard"
                                                   :parameters [{:id "p1" :name "Category" :slug "category"
                                                                 :type "category" :default ["Gizmo"]}
                                                                {:id "p2" :name "Price" :slug "price"
                                                                 :type "category" :default [1]}]}
         :model/DashboardTab  {empty-tab-id :id}  {:name "Empty tab" :position 0 :dashboard_id dashboard-id}
         :model/DashboardTab  {full-tab-id :id}   {:name "Full tab" :position 1 :dashboard_id dashboard-id}
         :model/DashboardCard _                   {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       empty-tab-id
                                                   :row                    0
                                                   :inline_parameters      ["p1"]
                                                   :visualization_settings {:virtual_card {:display "heading"}
                                                                            :text         "Empty tab heading"}}
         :model/DashboardCard _                   {:dashboard_id     dashboard-id
                                                   :dashboard_tab_id empty-tab-id
                                                   :row              1
                                                   :card_id          empty-card-id}
         :model/DashboardCard _                   {:dashboard_id     dashboard-id
                                                   :dashboard_tab_id full-tab-id
                                                   :card_id          full-card-id}]
        (let [payload (notification.payload/payload
                       {:payload_type           :notification/dashboard
                        :creator_id             (mt/user->id :rasta)
                        :handlers               []
                        :dashboard_subscription {:dashboard_id  dashboard-id
                                                 :skip_if_empty true}})]
          (is (= [[:tab-title "Full tab"] [:card nil]]
                 (map (juxt :type :text) (:dashboard_parts payload))))
          (testing "filter shown inline on left-out heading is not shown as dashboard filter"
            (is (= ["Price"]
                   (map :name (:top_level_parameters payload))))))))))

(deftest skip-if-empty-keeps-tab-without-question-cards-test
  (testing "Tab with only text cards is kept with its title when empty results are skipped (#57098)"
    (let [mp     (mt/metadata-provider)
          venues (lib.metadata/table mp (mt/id :venues))
          id-col (lib.metadata/field mp (mt/id :venues :id))]
      (mt/with-temp
        [:model/Card          {empty-card-id :id} {:name          "Empty card"
                                                   :dataset_query (-> (lib/query mp venues)
                                                                      (lib/filter (lib/= id-col -1)))}
         :model/Dashboard     {dashboard-id :id}  {:name "Dashboard"}
         :model/DashboardTab  {text-tab-id :id}   {:name "Text tab" :position 0 :dashboard_id dashboard-id}
         :model/DashboardTab  {empty-tab-id :id}  {:name "Empty tab" :position 1 :dashboard_id dashboard-id}
         :model/DashboardCard _                   {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       text-tab-id
                                                   :visualization_settings {:virtual_card {:display "heading"}
                                                                            :text         "Text tab heading"}}
         :model/DashboardCard _                   {:dashboard_id     dashboard-id
                                                   :dashboard_tab_id empty-tab-id
                                                   :card_id          empty-card-id}]
        (is (= [[:tab-title "Text tab"] [:heading "Text tab heading"]]
               (->> (notification.payload/payload
                     {:payload_type           :notification/dashboard
                      :creator_id             (mt/user->id :rasta)
                      :handlers               []
                      :dashboard_subscription {:dashboard_id  dashboard-id
                                               :skip_if_empty true}})
                    :dashboard_parts
                    (map (juxt :type :text)))))))))

(deftest render-dashboard-with-tabs-test
  (tests!
   {:pulse     {:skip_if_empty false}
    :dashboard pulse.test-util/test-dashboard}
   "Dashboard that has link cards should render correctly"
   {:card    (pulse.test-util/checkins-query-card {})

    :fixture
    (fn [{dashboard-id :dashboard-id} thunk]
      (mt/with-temp
        [:model/DashboardTab {tab-id-2 :id}    {:name         "The second tab"
                                                :position     1
                                                :dashboard_id dashboard-id}
         :model/DashboardTab {tab-id-1 :id}    {:name         "The first tab"
                                                :position     0
                                                :dashboard_id dashboard-id}
         :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                       :dashboard_tab_id       tab-id-1
                                                       :row                    1
                                                       :visualization_settings {:text "Card 1 tab-1"}}
         :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                       :dashboard_tab_id       tab-id-1
                                                       :row                    2
                                                       :visualization_settings {:text "Card 2 tab-1"}}
         :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                       :dashboard_tab_id       tab-id-2
                                                       :row                    1
                                                       :visualization_settings {:text "Card 1 tab-2"}}
         :model/DashboardCard       _                 {:dashboard_id           dashboard-id
                                                       :dashboard_tab_id       tab-id-2
                                                       :row                    2
                                                       :visualization_settings {:text "Card 2 tab-2"}}]
        ;; dashcards from this setup is currently not belong to any tabs, we should make sure them belong to one
        (t2/update! :model/DashboardCard :dashboard_id dashboard-id :dashboard_tab_id nil {:dashboard_tab_id tab-id-1})
        (thunk)))
    :assert
    {:email
     (fn [_ [email]]
       (is (every?
            true?
            (-> (mt/summarize-multipart-single-email email
                                                     #"The first tab"
                                                     #"Card 1 tab-1"
                                                     #"Card 2 tab-1"
                                                     #"The second tab"
                                                     #"Card 1 tab-2"
                                                     #"Card 2 tab-2")
                (get "rasta@metabase.com")
                first
                :body
                first
                vals))))

     :slack
     (fn [{:keys [dashboard-id card-id]} [pulse-results]]
       (let [{:keys [dashboard_tab_id id]} (t2/select-one :model/DashboardCard :dashboard_id dashboard-id :card_id card-id)]
         (is (=? {:channel "#general"
                  :blocks  [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
                            {:type "section"
                             :fields
                             [{:type "mrkdwn", :text "*State*\nCA, NY, and NJ"}
                              {:type "mrkdwn", :text "*Quarter and Year*\nQ1, 2021"}]}
                            {:type "section"
                             :fields
                             [{:type "mrkdwn"
                               :text
                               (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021|*Sent from Metabase Test by Rasta Toucan*>"
                                       dashboard-id)}
                              slack-branding-text]}
                            {:type "section" :text {:type "mrkdwn" :text "*The first tab*"}}
                            {:type "section"
                             :text {:type "mrkdwn"
                                    :text (format "<https://testmb.com/dashboard/%d?tab=%d&state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021#scrollTo=%d|Test card>"
                                                  dashboard-id
                                                  dashboard_tab_id
                                                  id)
                                    :verbatim true}}
                            {:type "section" :text {:type "plain_text" :text "1,000"}}
                            {:type "section" :text {:type "mrkdwn" :text "Card 1 tab-1"}}
                            {:type "section" :text {:type "mrkdwn" :text "Card 2 tab-1"}}
                            {:type "section" :text {:type "mrkdwn" :text "*The second tab*"}}
                            {:type "section" :text {:type "mrkdwn" :text "Card 1 tab-2"}}
                            {:type "section" :text {:type "mrkdwn" :text "Card 2 tab-2"}}]}
                 (pulse.test-util/thunk->boolean pulse-results)))))}}))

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

(deftest simple-pivot-table-test
  (testing "a Table card with the \"Pivot table\" toggle on is pivoted in email and Slack alike (#76931)"
    (tests!
     {:pulse   {:skip_if_empty false}
      :display :table
      :card    {:dataset_query          (mt/mbql-query orders
                                          {:aggregation [[:count]]
                                           :breakout    [$product_id->products.category
                                                         $user_id->people.source]})
                :visualization_settings {:table.pivot        true
                                         :table.pivot_column "SOURCE"
                                         :table.cell_column  "count"}}
      ;; Slack rasterizes the rendered hiccup; wrap the rasterizer to see what it was given
      :fixture (fn [_ thunk]
                 (mt/with-dynamic-fn-redefs [channel.render/png-from-render-info
                                             (pulse.test-util/wrap-function
                                              (mt/original-fn #'channel.render/png-from-render-info))]
                   (thunk)))
      :assert
      {:email
       (fn [_ [email]]
         (is (= (rasta-dashsub-message {:message [{">Facebook</th>" true
                                                   ">Product → Category</th>" true}
                                                  pulse.test-util/png-attachment]})
                (mt/summarize-multipart-single-email email
                                                     #">Facebook</th>"
                                                     #">Product → Category</th>"))))
       :slack
       (fn [_ _]
         (let [[[rendered-info]] (pulse.test-util/input (mt/dynamic-value #'channel.render/png-from-render-info))
               h                 (html (:content rendered-info))]
           (testing "the hiccup handed to the rasterizer is the pivoted grid"
             (is (str/includes? h ">Facebook</th>"))
             (is (str/includes? h ">Product → Category</th>"))
             ;; header row + Doohickey, Gadget, Gizmo, Widget
             (is (= 5 (count (re-seq #"<tr" h)))))))}})))

(deftest dashboard-subscription-attachments-test
  (testing "Dashboard subscription attachments respect dashcard viz settings."
    (mt/with-fake-inbox
      (notification.tu/with-notification-testing-setup!
        (mt/with-temp [:model/Card {card-id :id :as c} (mt/card-with-metadata (pulse.test-util/checkins-query-card {:breakout [!day.date]}))
                       :model/Dashboard {dash-id :id} {:name "just dash"}]
          (let [;; with the helper `metadata->field-ref` we turn column metadata into column field refs
                ;; with an additional key `:enabled`. Here the 1st col is enabled, and the 2nd is disabled
                viz {:table.columns (mapv metadata->field-ref (:result_metadata c) [true false])}]
            (mt/with-temp [:model/DashboardCard {dash-card-id :id} {:dashboard_id           dash-id
                                                                    :card_id                card-id
                                                                    :visualization_settings viz}
                           :model/Pulse         {pulse-id :id, :as pulse}  {:name         "just pulse"
                                                                            :dashboard_id dash-id}
                           :model/PulseCard     _ {:pulse_id          pulse-id
                                                   :card_id           card-id
                                                   :position          0
                                                   :dashboard_card_id dash-card-id
                                                   :include_csv       true}
                           :model/PulseChannel  {pc-id :id} {:pulse_id pulse-id}
                           :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                           :pulse_channel_id pc-id}]
              (mt/with-dynamic-fn-redefs [email.result-attachment/result-attachment result-attachment!]
                (pulse.send/send-pulse! pulse)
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
                           count)))))))))))

(deftest attachment-filenames-stay-readable-test
  (testing "Filenames remain human-readable (#41669)"
    (let [{:keys [file-name]} (#'email.result-attachment/create-result-attachment-map :csv "テストSQL質問" (java.io.File. "attachment.csv"))]
      (is (= "テストSQL質問" (first (str/split file-name #"_")))))))

(deftest dashboard-description-markdown-test
  (testing "Dashboard description renders markdown"
    (mt/with-temp [:model/Card                  {card-id :id} {:name          "Test card"
                                                               :dataset_query {:database (mt/id)
                                                                               :type     :native
                                                                               :native   {:query "select * from checkins"}}
                                                               :display       :table}
                   :model/Dashboard             {dashboard-id :id} {:description "# dashboard description"}
                   :model/DashboardCard         {dashboard-card-id :id} {:dashboard_id dashboard-id
                                                                         :card_id      card-id}
                   :model/Pulse                 {pulse-id :id} {:name         "Pulse Name"
                                                                :dashboard_id dashboard-id}
                   :model/PulseCard             _ {:pulse_id          pulse-id
                                                   :card_id           card-id
                                                   :dashboard_card_id dashboard-card-id}
                   :model/PulseChannel          {pc-id :id} {:pulse_id pulse-id}
                   :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                   :pulse_channel_id pc-id}]
      (is (= "<h1>dashboard description</h1>"
             (->> (pulse.test-util/with-captured-channel-send-messages!
                    (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))
                  :channel/email first :message first :content
                  (re-find #"<h1>dashboard description</h1>")))))))

(deftest dashboard-disable-links-test
  (testing "Dashboard with links disabled"
    (mt/with-temp [:model/Card                  {card-id :id} {:name          "Test card"
                                                               :dataset_query {:database (mt/id)
                                                                               :type     :native
                                                                               :native   {:query "select * from orders limit 1"}}
                                                               :display       :table}
                   :model/Dashboard             {dashboard-id :id} {:name "dashboard subscription with disabled links"}
                   :model/DashboardCard         {dashboard-card-id :id} {:dashboard_id dashboard-id
                                                                         :card_id      card-id}
                   :model/Pulse                 {pulse-id :id} {:name          "Pulse Name"
                                                                :dashboard_id  dashboard-id
                                                                :disable_links true}
                   :model/PulseCard             _ {:pulse_id          pulse-id
                                                   :card_id           card-id
                                                   :dashboard_card_id dashboard-card-id}
                   :model/PulseChannel          {pc-id :id} {:pulse_id pulse-id}
                   :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                   :pulse_channel_id pc-id}]
      (let [pulse (t2/select-one :model/Pulse :id pulse-id)
            has-link? (fn [pulse]
                        (->> (pulse.test-util/with-captured-channel-send-messages!
                               (pulse.send/send-pulse! pulse))
                             :channel/email first :message first :content
                             (re-find #"href=")
                             (= "href=")))]
        (testing "test that disable_links: false will keep links in the email subscription"
          (is (true? (has-link? (assoc pulse :disable_links false)))))
        (testing "test that disable_links: nil will keep links in the email subscription"
          (is (true? (has-link? (assoc pulse :disable_links nil)))))
        (testing "test that disable_links: true will disable all links in the email subscription"
          (is (false? (has-link? pulse))))))))

(deftest attachments-test
  (tests!
   {:card (pulse.test-util/checkins-query-card {})}
   "csv"
   {:pulse-card {:include_csv true}
    :assert
    {:email
     (fn [_ [email]]
       (is (= (rasta-dashsub-message {:message [{"Aviary KPIs" true}
                                                pulse.test-util/png-attachment
                                                pulse.test-util/csv-attachment]})
              (mt/summarize-multipart-single-email email #"Aviary KPIs"))))}}
   "xlsx"
   {:pulse-card {:include_xls true}
    :assert
    {:email
     (fn [_ [email]]
       (is (= (rasta-dashsub-message {:message [{"Aviary KPIs" true}
                                                pulse.test-util/png-attachment
                                                pulse.test-util/xls-attachment]})
              (mt/summarize-multipart-single-email email #"Aviary KPIs"))))}}
   "no result should not include csv"
   {:card {:dataset_query (mt/mbql-query venues {:filter [:= $id -1]})}
    :pulse-card {:include_csv true}
    :assert
    {:email
     (fn [_ [email]]
       (is (= (rasta-dashsub-message {:message [{"Aviary KPIs" true}
                                                ;; no result
                                                pulse.test-util/png-attachment
                                                ;; icon
                                                pulse.test-util/png-attachment]})
              (mt/summarize-multipart-single-email email
                                                   #"Aviary KPIs"))))}}))

(deftest dashboard-sub-pivot-csv-attachment-test
  (testing "PulseCard.pivot_results true produces a pivoted (not flat) CSV attachment (#49525)"
    (let [{:keys [dataset_query visualization_settings]} (api.pivots/pivot-card)
          header-col-count (fn [pivot?]
                             (let [col-count (atom nil)]
                               (do-test!
                                {:card       {:dataset_query          dataset_query
                                              :display                :pivot
                                              :visualization_settings visualization_settings}
                                 :dashcard   {:visualization_settings visualization_settings}
                                 :pulse-card {:include_csv   true
                                              :pivot_results pivot?}
                                 :assert
                                 {:email
                                  (fn [_ [email]]
                                    (let [csv-part (m/find-first #(= "text/csv" (:content-type %)) (:message email))]
                                      (reset! col-count (-> csv-part :content slurp str/split-lines first (str/split #",") count))))}})
                               @col-count))]
      (is (not= (header-col-count true) (header-col-count false))
          "the pivoted CSV header shape must differ from the flat CSV header shape"))))

(deftest dashcard-nil-column-settings-subscription-test
  (testing "A dashcard stored with nil column settings keeps the column names of its card in subscriptions (#91373)"
    (do-test!
     {:card       {:dataset_query          (lib/native-query
                                            (mt/metadata-provider)
                                            "SELECT ID, CATEGORY FROM PRODUCTS LIMIT 1")
                   :visualization_settings {:column_settings {"[\"name\",\"CATEGORY\"]" {:column_title "CUSTOM"}}}}
      :display    :table
      :pulse-card {:include_csv true}
      :fixture
      (fn [{:keys [dashboard-id]} thunk]
        ;; written past the model, which normalizes the settings, as the rows of older versions hold it
        (t2/query-one {:update :report_dashboardcard
                       :set    {:visualization_settings "{\"column_settings\":null}"}
                       :where  [:= :dashboard_id dashboard-id]})
        (thunk))
      :assert
      {:email
       (fn [_ [{[body :as parts] :message}]]
         (testing "in the table of the email"
           (is (re-find #"CUSTOM</th>" (:content body))))
         (testing "in the attached CSV file"
           (is (str/ends-with? (->> parts
                                    (m/find-first #(= "text/csv" (:content-type %)))
                                    :content
                                    slurp
                                    str/split-lines
                                    first)
                               "ID,CUSTOM"))))}})))

(deftest dashboard-subscription-email-branding-respects-whitelabel-test
  (testing "the 'Made with Metabase' footer in dashboard subscription emails respects the :whitelabel premium feature"
    (let [mp            (mt/metadata-provider)
          query         (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          has-branding? (fn [email] (str/includes? (-> email :message first :content) "Made with"))]
      (mt/with-premium-features #{}
        (do-test!
         {:card   {:dataset_query query}
          :assert {:email (fn [_ [email]] (is (true? (has-branding? email))))}}))
      ;; Whitelabeling is only wired up in EE builds (`enable-whitelabeling?` is gated on
      ;; `config/ee-available?`), so `:whitelabel` can never hide the footer on OSS builds.
      ;; The EE app-db jobs run this same file with EE on the classpath and cover the hidden case.
      (mt/when-ee-evailable
       (mt/with-premium-features #{:whitelabel}
         (do-test!
          {:card   {:dataset_query query}
           :assert {:email (fn [_ [email]] (is (false? (has-branding? email))))}}))))))

(deftest multi-series-test
  (mt/with-temp
    [:model/Card                {card-1 :id}      {:name          "Source card"
                                                   :display       "line"
                                                   :dataset_query (mt/mbql-query orders
                                                                    {:aggregation [[:sum $orders.total]]
                                                                     :breakout [$orders.created_at]})}
     :model/Card                {card-2 :id}      {:name          "Serie card"
                                                   :display       "line"
                                                   :dataset_query (mt/mbql-query orders
                                                                    {:aggregation [[:sum $orders.subtotal]]
                                                                     :breakout [$orders.created_at]})}
     :model/Dashboard           {dash-id :id}     {:name "Aviary KPIs"}
     :model/DashboardCard       {dash-card-1 :id} {:dashboard_id dash-id
                                                   :card_id      card-1}
     :model/DashboardCardSeries _                 {:dashboardcard_id dash-card-1
                                                   :card_id          card-2
                                                   :position         0}
     :model/Pulse               {pulse-id :id}    {:dashboard_id dash-id}
     :model/PulseCard            _                {:pulse_id pulse-id
                                                   :card_id   card-1
                                                   :position 0}
     :model/PulseChannel        {pc-id :id}       {:pulse_id pulse-id
                                                   :channel_type "email"}
     :model/PulseChannelRecipient _               {:user_id          (pulse.test-util/rasta-id)
                                                   :pulse_channel_id pc-id}]
    (testing "Able to send pulse with multi series card without rendering error #46892"
      (let [error-msg (str @#'body/error-rendered-message)]
        (is (= (rasta-dashsub-message {:message [{error-msg false}
                                                 ;; no result
                                                 pulse.test-util/png-attachment
                                                 ;; icon
                                                 pulse.test-util/png-attachment]})
               (-> (pulse.test-util/with-captured-channel-send-messages!
                     (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))
                   :channel/email
                   first
                   (mt/summarize-multipart-single-email (re-pattern error-msg)))))))))

(deftest exclude-archived-cards-test
  (mt/with-temp
    [:model/Card                {card :id}             {:name          "My Precious Card"
                                                        :dataset_query (mt/mbql-query orders {:limit 1})}
     :model/Card                {archived-card-id :id} {:name          "Archived Card"
                                                        :dataset_query (mt/mbql-query orders {:limit 1})
                                                        :archived      true}
     :model/Dashboard           {dash-id :id}          {:name "Aviary KPIs"}
     :model/DashboardCard       _                      {:dashboard_id dash-id
                                                        :card_id      card}
     :model/DashboardCard       _                      {:dashboard_id dash-id
                                                        :card_id      archived-card-id}
     :model/Pulse               {pulse-id :id}         {:dashboard_id dash-id}
     :model/PulseCard            _                     {:pulse_id pulse-id
                                                        :card_id   card
                                                        :position 0}
     :model/PulseCard            _                     {:pulse_id pulse-id
                                                        :card_id   archived-card-id
                                                        :position 1}
     :model/PulseChannel        {pc-id :id}            {:pulse_id pulse-id
                                                        :channel_type "email"}
     :model/PulseChannelRecipient _                    {:user_id          (pulse.test-util/rasta-id)
                                                        :pulse_channel_id pc-id}]
    (testing "Archived cards are not included in the result #47649"
      (is (= (rasta-dashsub-message {:message [{"My Precious Card" true
                                                "Archived Card"    false}
                                               ;; active card result
                                               pulse.test-util/png-attachment]})
             (-> (pulse.test-util/with-captured-channel-send-messages!
                   (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))
                 :channel/email
                 first
                 (mt/summarize-multipart-single-email #"My Precious Card" #"Archived Card")))))))

(deftest cleanup-all-temp-files-test
  (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"
                                                          :description "How are the birds doing today?"}
                 :model/Card          {card-id :id} {:name pulse.test-util/card-name
                                                     :dataset_query (mt/mbql-query orders {:limit 2})}]
    (with-redefs [notification.temp-storage/temp-dir (delay (let [dir (io/file (System/getProperty "java.io.tmpdir")
                                                                               (str "metabase-test" (random/random-name)))]
                                                              (.mkdirs dir)
                                                              dir))
                  notification.payload.execute/cells-to-disk-threshold 1
                  channel/send!                      (fn [& _args]
                                                       (testing "sanity check that there are files there to cleanup"
                                                         (is (not-empty (.listFiles ^java.io.File @@#'notification.temp-storage/temp-dir)))))]
      (with-dashboard-sub-for-card [{pulse-id :id}
                                    {:card         card-id
                                     :creator_id   (mt/user->id :rasta)
                                     :dashboard    dashboard-id
                                     :channel-type :email}]
        (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))
        (is (empty? (.listFiles ^java.io.File @@#'notification.temp-storage/temp-dir)))))))

(deftest cleanup-series-temp-files-test
  (testing "the rows of the series of a dashcard saved to disk are deleted once the send is done"
    (let [mp    (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                    (lib/limit 2))]
      (mt/with-temp [:model/Card                  {card-id :id} {:name "Orders" :display :line :dataset_query query}
                     :model/Card                  {series-card-id :id} {:name "Orders series" :display :line :dataset_query query}
                     :model/Dashboard             {dashboard-id :id} {:name "Orders"}
                     :model/DashboardCard         {dashcard-id :id} {:dashboard_id dashboard-id :card_id card-id}
                     :model/DashboardCardSeries   _ {:dashboardcard_id dashcard-id :card_id series-card-id :position 0}
                     :model/Pulse                 {pulse-id :id} {:name "Orders subscription" :dashboard_id dashboard-id}
                     :model/PulseCard             _ {:pulse_id pulse-id :card_id card-id :dashboard_card_id dashcard-id :position 0}
                     :model/PulseChannel          {pc-id :id} {:pulse_id pulse-id :channel_type "email"}
                     :model/PulseChannelRecipient _ {:user_id (pulse.test-util/rasta-id) :pulse_channel_id pc-id}]
        (let [temp-dir   (doto (io/file (System/getProperty "java.io.tmpdir") (str "metabase-test" (random/random-name)))
                           .mkdirs)
              sent-files (atom nil)]
          (with-redefs [notification.temp-storage/temp-dir             (delay temp-dir)
                        notification.payload.execute/cells-to-disk-threshold 1
                        channel/send!                                  (fn [& _args]
                                                                         (reset! sent-files (vec (.listFiles temp-dir))))]
            (notification.tu/with-javascript-visualization-stub
              (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))
              (is (= 2 (count @sent-files)))
              (is (empty? (.listFiles temp-dir)))
              (testing "and so are those of a dashboard PDF download"
                (channel.render/render-dashboard-to-pdf dashboard-id (mt/user->id :rasta) [])
                (is (empty? (.listFiles temp-dir)))))))))))

(deftest dashboard-with-rows-saved-to-disk-test
  (testing "whether the rows of a dashboard saved to disk or in memory, all channels should work"
    (doseq [limit [1 #_10]]
      (with-redefs [notification.payload.execute/cells-to-disk-threshold 5]
        (notification.tu/with-channel-fixtures [:channel/slack]
          (testing (if (> limit @#'notification.payload.execute/cells-to-disk-threshold)
                     "dashboard has rows saved to disk"
                     "dashboard has rows saved in memory")
            (mt/with-temp [:model/Card          {card-id :id} {:name          pulse.test-util/card-name
                                                               :dataset_query (mt/mbql-query orders {:limit limit})}
                           :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                           :model/DashboardCard _ {:dashboard_id dashboard-id
                                                   :card_id      card-id}
                           :model/Pulse         {pulse-id :id} {:name         "Pulse Name"
                                                                :dashboard_id dashboard-id}
                           :model/PulseCard     _ {:pulse_id          pulse-id
                                                   :card_id           card-id
                                                   :position          0}
                           :model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                             :channel_type "email"}
                           :model/PulseChannel  _           {:pulse_id     pulse-id
                                                             :channel_type "slack"
                                                             :details      {:channel "#general"}}
                           :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                           :pulse_channel_id pc-id}]
              (let [pulse-results (pulse.test-util/with-captured-channel-send-messages!
                                    (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))]
                (is (= (rasta-dashsub-message
                        {:message [{"Aviary KPIs" true}
                                   pulse.test-util/png-attachment]})
                       (mt/summarize-multipart-single-email
                        (first (:channel/email pulse-results))
                        #"Aviary KPIs")))
                (is (=? {:channel "#general",
                         :blocks (default-slack-blocks dashboard-id [card-id])}
                        (pulse.test-util/thunk->boolean (first (:channel/slack pulse-results)))))))))))))

(deftest dashboard-sub-attachment-only-test
  (mt/with-temp [:model/Card          {card-id :id} {:name          pulse.test-util/card-name
                                                     :dataset_query (mt/mbql-query orders {:limit 1})}
                 :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                 :model/DashboardCard _ {:dashboard_id dashboard-id
                                         :card_id      card-id}
                 :model/Pulse         {pulse-id :id} {:name         "Pulse Name"
                                                      :dashboard_id dashboard-id}
                 :model/PulseCard     _ {:pulse_id    pulse-id
                                         :card_id     card-id
                                         :position    0
                                         :include_csv true}
                 :model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                   :channel_type "email"
                                                   :details      {:attachment_only true}}
                 :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                 :pulse_channel_id pc-id}]
    (let [pulse-results (pulse.test-util/with-captured-channel-send-messages!
                          (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))]
      (is (= (rasta-dashsub-message
              {:message [{"Aviary KPIs"                                   true
                          "Dashboard content available in attached files" true}
                         pulse.test-util/png-attachment
                         pulse.test-util/csv-attachment]})
             (mt/summarize-multipart-single-email
              (first (:channel/email pulse-results))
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

(deftest dashboard-sub-attachment-only-skips-unattached-cards-test
  (mt/with-temp [:model/Card          {attached-id :id} {:name          "Attached Card"
                                                         :dataset_query (mt/mbql-query orders {:limit 1})}
                 :model/Card          {other-id :id}    {:name          "Other Card"
                                                         :dataset_query (mt/mbql-query venues {:limit 1})}
                 :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                 :model/DashboardCard _ {:dashboard_id dashboard-id :card_id attached-id}
                 :model/DashboardCard _ {:dashboard_id dashboard-id :card_id other-id}
                 :model/Pulse         {pulse-id :id} {:name         "Pulse Name"
                                                      :dashboard_id dashboard-id}
                 :model/PulseCard     _ {:pulse_id    pulse-id
                                         :card_id     attached-id
                                         :position    0
                                         :include_csv true}
                 :model/PulseCard     _ {:pulse_id pulse-id
                                         :card_id  other-id
                                         :position 1}]
    (testing "attachment-only subscriptions only execute the cards selected for attachment (GDGT-2772)"
      (mt/with-temp [:model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                       :channel_type "email"
                                                       :details      {:attachment_only true}}
                     :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                     :pulse_channel_id pc-id}]
        (let [executed      (do-with-executed-card-ids
                             #(pulse.test-util/with-captured-channel-send-messages!
                                (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
          (is (= [attached-id] @executed)))))
    (testing "attachment-only + include_pdf still executes every card, since the PDF renders the whole dashboard"
      (mt/with-temp [:model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                       :channel_type "email"
                                                       :details      {:attachment_only true
                                                                      :include_pdf     true}}
                     :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                     :pulse_channel_id pc-id}]
        (let [executed (do-with-executed-card-ids
                        #(pulse.test-util/with-captured-channel-send-messages!
                           (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
          (is (= #{attached-id other-id} (set @executed))))))
    (testing "a slack channel executes every card"
      (mt/with-temp [:model/PulseChannel _ {:pulse_id     pulse-id
                                            :channel_type "slack"
                                            :details      {:channel "#general"}}]
        (let [executed (do-with-executed-card-ids
                        #(pulse.test-util/with-captured-channel-send-messages!
                           (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
          (is (= #{attached-id other-id} (set @executed))))))))

(deftest dashboard-sub-body-only-cards-use-display-limit-test
  (testing "cards not selected for attachment get the interactive display limit; attached cards keep the attachment limit (GDGT-2773)"
    (mt/with-temp [:model/Card          {attached-id :id}  {:name          "Attached Card"
                                                            :dataset_query (mt/mbql-query orders)}
                   :model/Card          {body-only-id :id} {:name          "Body Only Card"
                                                            :dataset_query (mt/mbql-query orders)}
                   :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id attached-id}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id body-only-id}
                   :model/Pulse         {pulse-id :id} {:name         "Pulse Name"
                                                        :dashboard_id dashboard-id}
                   :model/PulseCard     _ {:pulse_id    pulse-id
                                           :card_id     attached-id
                                           :position    0
                                           :include_csv true}
                   :model/PulseCard     _ {:pulse_id pulse-id
                                           :card_id  body-only-id
                                           :position 1}
                   :model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                     :channel_type "email"}
                   :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                   :pulse_channel_id pc-id}]
      (let [row-counts (atom {})
            orig       (mt/original-fn #'notification.payload.execute/execute-dashboard-subscription-card)]
        (mt/with-dynamic-fn-redefs [notification.payload.execute/execute-dashboard-subscription-card
                                    (fn [dashcard parameters opts]
                                      (u/prog1 (orig dashcard parameters opts)
                                        (swap! row-counts assoc (:card_id dashcard) (-> <> :result :row_count))))]
          (pulse.test-util/with-captured-channel-send-messages!
            (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))
        (is (< 2000 (get @row-counts attached-id)) "attached card runs to the attachment limit")
        (is (= 2000 (get @row-counts body-only-id)) "body-only card gets the interactive display limit")))))

(defn- pdf->text
  "All text extracted from the rendered PDF `bytes`. Card titles/headings are drawn as native, selectable text, so a
  card that was rendered leaves its title here and an omitted card leaves nothing."
  ^String [^bytes pdf-bytes]
  (with-open [doc (org.apache.pdfbox.Loader/loadPDF pdf-bytes)]
    (.getText (org.apache.pdfbox.text.PDFTextStripper.) doc)))

(deftest dashboard-pdf-hides-empty-cards-test
  (testing "PDF export omits a dashcard with `card.hide_empty` when it has no results, leaving its grid space blank (UXW-4706)"
    (mt/with-temp [:model/Card          {full-id :id}  {:name "Has Data Card" :dataset_query (mt/mbql-query venues)}
                   :model/Card          {empty-id :id} {:name          "Hidden Empty Card"
                                                        :dataset_query (assoc-in (mt/mbql-query venues) [:query :limit] 0)}
                   :model/Dashboard     {dashboard-id :id} {:name "Hide-empty PDF"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id full-id  :row 0 :col 0 :size_x 8 :size_y 4}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id empty-id :row 0 :col 8 :size_x 8 :size_y 4
                                           :visualization_settings {:card.hide_empty true}}]
      (let [text (pdf->text (channel.render/render-dashboard-to-pdf dashboard-id (mt/user->id :rasta) []))]
        (is (str/includes? text "Has Data Card")
            "the card with results is rendered")
        (is (not (str/includes? text "Hidden Empty Card"))
            "the empty card with card.hide_empty is omitted from the PDF"))))
  (testing "an empty card WITHOUT card.hide_empty is still rendered (shows the no-results placeholder)"
    (mt/with-temp [:model/Card          {empty-id :id} {:name          "Shown Empty Card"
                                                        :dataset_query (assoc-in (mt/mbql-query venues) [:query :limit] 0)}
                   :model/Dashboard     {dashboard-id :id} {:name "Show-empty PDF"}
                   :model/DashboardCard _ {:dashboard_id dashboard-id :card_id empty-id :row 0 :col 0 :size_x 8 :size_y 4}]
      (let [text (pdf->text (channel.render/render-dashboard-to-pdf dashboard-id (mt/user->id :rasta) []))]
        (is (str/includes? text "Shown Empty Card")
            "without the setting, the empty card still appears")
        (is (str/includes? text "No results")
            "and shows the no-results placeholder rather than being hidden")))))

(deftest dashboard-sub-include-pdf-test
  (testing "A channel with :include_pdf attaches a server-rendered PDF of the whole dashboard (#_subs)"
    (let [render-args (atom nil)]
      ;; Stub the renderer: avoid producing a real PDF, and capture the args it's called with.
      (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf
                                  (fn [dashboard-id user-id parameters & [_paper-key parts]]
                                    (reset! render-args {:dashboard-id dashboard-id
                                                         :user-id      user-id
                                                         :parameters   parameters
                                                         :parts        parts})
                                    (.getBytes "%PDF-1.4 stub" "UTF-8"))]
        (mt/with-temp [:model/Card          {card-id :id} {:name          pulse.test-util/card-name
                                                           :dataset_query (mt/mbql-query orders {:limit 1})}
                       :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                       :model/DashboardCard _ {:dashboard_id dashboard-id
                                               :card_id      card-id}
                       :model/Pulse         {pulse-id :id} {:name         "Pulse Name"
                                                            :dashboard_id dashboard-id}
                       :model/PulseCard     _ {:pulse_id pulse-id
                                               :card_id  card-id
                                               :position 0}
                       :model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                         :channel_type "email"
                                                         :details      {:include_pdf true}}
                       :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                       :pulse_channel_id pc-id}]
          (let [pulse-results (pulse.test-util/with-captured-channel-send-messages!
                                (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))]
            (testing "renderer is called with the subscription's dashboard id and resolved parameters"
              (is (= dashboard-id (:dashboard-id @render-args)))
              (is (= [] (:parameters @render-args))))
            (testing "the already-executed dashboard parts are handed to the renderer so queries aren't re-run"
              (is (some #(= :card (:type %))
                        (:parts @render-args))))
            (let [message  (:message (first (:channel/email pulse-results)))
                  pdf-part (some #(when (= "application/pdf" (:content-type %)) %) message)]
              (testing "the PDF attachment is named after the dashboard"
                (is (= "Aviary KPIs.pdf" (:file-name pdf-part)))
                (is (= java.net.URL (class (:content pdf-part)))))
              (testing "the email still includes its HTML body and the chart image"
                (is (some #(= "image/png" (:content-type %)) message))
                (is (some #(= "text/html; charset=utf-8" (:type %)) message))))))))))

(deftest subscription-email-attachment-files-deleted-after-send-test
  (testing "the files the emails of a dashboard subscription attach exist while they are sent and are deleted once the send is done"
    (let [mp    (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                    (lib/aggregate (lib/count))
                    (lib/breakout (lib.metadata/field mp (mt/id :products :category))))]
      (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf (fn [& _] (.getBytes "%PDF-1.4 stub" "UTF-8"))]
        (mt/with-temp [:model/Card                  {card-id :id} {:name          "Products by category"
                                                                   :display       :bar
                                                                   :dataset_query query}
                       :model/Dashboard             {dashboard-id :id} {:name "Products"}
                       :model/DashboardCard         {dashcard-id :id} {:dashboard_id dashboard-id
                                                                       :card_id      card-id}
                       :model/Pulse                 {pulse-id :id} {:name         "Products subscription"
                                                                    :dashboard_id dashboard-id}
                       :model/PulseCard             _ {:pulse_id          pulse-id
                                                       :card_id           card-id
                                                       :dashboard_card_id dashcard-id
                                                       :position          0
                                                       :include_csv       true
                                                       :include_xls       true}
                       :model/PulseChannel          {pc-id :id} {:pulse_id     pulse-id
                                                                 :channel_type "email"
                                                                 :details      {:include_pdf true
                                                                                :emails      ["user@example.com"]}}
                       :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                       :pulse_channel_id pc-id}]
          (let [attempts (notification.tu/do-with-recorded-email-attachments
                          (constantly false)
                          #(mt/with-test-user nil
                             (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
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
        (mt/with-temp [:model/Card          {card-id :id} {:name          pulse.test-util/card-name
                                                           :dataset_query (mt/mbql-query orders {:limit 1})}
                       :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                       :model/DashboardCard _ {:dashboard_id dashboard-id
                                               :card_id      card-id}
                       :model/Pulse         {pulse-id :id} {:name         "Pulse Name"
                                                            :dashboard_id dashboard-id}
                       :model/PulseCard     _ {:pulse_id pulse-id
                                               :card_id  card-id
                                               :position 0}
                       :model/PulseChannel  {pc-id :id} {:pulse_id     pulse-id
                                                         :channel_type "email"}
                       :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                       :pulse_channel_id pc-id}]
          (let [pulse-results (pulse.test-util/with-captured-channel-send-messages!
                                (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))]
            (is (false? @called?))
            (is (= (rasta-dashsub-message
                    {:message [{"Aviary KPIs" true}
                               pulse.test-util/png-attachment]})
                   (mt/summarize-multipart-single-email
                    (first (:channel/email pulse-results))
                    #"Aviary KPIs")))))))))

(defn- send-email-dashsub-with-details!
  "Send a one-card dashboard subscription named \"Aviary KPIs\" to rasta over an email channel with `details`, and
  return the captured email."
  [details]
  (mt/with-temp [:model/Card                  {card-id :id}      {:name          pulse.test-util/card-name
                                                                  :dataset_query (mt/mbql-query orders {:limit 1})}
                 :model/Dashboard             {dashboard-id :id} {:name "Aviary KPIs"}
                 :model/DashboardCard         _                  {:dashboard_id dashboard-id
                                                                  :card_id      card-id}
                 :model/Pulse                 {pulse-id :id}     {:name         "Pulse Name"
                                                                  :dashboard_id dashboard-id}
                 :model/PulseCard             _                  {:pulse_id pulse-id
                                                                  :card_id  card-id
                                                                  :position 0}
                 :model/PulseChannel          {pc-id :id}        {:pulse_id     pulse-id
                                                                  :channel_type "email"
                                                                  :details      details}
                 :model/PulseChannelRecipient _                  {:user_id          (pulse.test-util/rasta-id)
                                                                  :pulse_channel_id pc-id}]
    (-> (pulse.test-util/with-captured-channel-send-messages!
          (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))
        :channel/email
        first)))

(deftest dashboard-sub-custom-subject-test
  (testing "An email channel with :subject sends it as the subject and keeps the dashboard name in the body (#63305)"
    (is (= (rasta-dashsub-message {:subject "Aviary KPIs, Account A"})
           (mt/summarize-multipart-single-email
            (send-email-dashsub-with-details! {:subject "Aviary KPIs, Account A"})
            #"Aviary KPIs")))))

(deftest dashboard-sub-custom-subject-is-literal-test
  (testing "Template syntax in a custom subject is sent as typed, not resolved against the payload"
    (is (= "{{payload.dashboard.id}} report"
           (:subject (send-email-dashsub-with-details! {:subject "{{payload.dashboard.id}} report"}))))))

(deftest dashboard-sub-without-subject-uses-dashboard-name-test
  (testing "An email channel without :subject keeps the dashboard name as the subject"
    (is (= "Aviary KPIs"
           (:subject (send-email-dashsub-with-details! {}))))))

(deftest dashboard-sub-slack-include-pdf-test
  (testing "A Slack channel with :include_pdf renders the dashboard PDF and carries it on the message"
    (notification.tu/with-channel-fixtures [:channel/slack]
      (mt/with-temp [:model/Card          {card-id :id} {:name          pulse.test-util/card-name
                                                         :display       :line
                                                         :dataset_query (mt/mbql-query orders {:limit 1})}
                     :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                     :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id :row 0}
                     :model/Pulse         {pulse-id :id} {:name "Pulse Name" :dashboard_id dashboard-id}
                     :model/PulseCard     _ {:pulse_id pulse-id :card_id card-id :position 0}
                     :model/PulseChannel  _ {:pulse_id     pulse-id
                                             :channel_type "slack"
                                             :details      {:channel "#general" :include_pdf true}}]
        (let [render-args (atom nil)]
          (mt/with-dynamic-fn-redefs [channel.render/render-dashboard-to-pdf
                                      (fn [dashboard-id user-id parameters & [_paper-key parts]]
                                        (reset! render-args {:dashboard-id dashboard-id :user-id user-id
                                                             :parameters parameters :parts parts})
                                        (.getBytes "%PDF-1.4 stub" "UTF-8"))]
            (pulse.test-util/slack-test-setup!
             (let [results (pulse.test-util/with-captured-channel-send-messages!
                             (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))
                   msg     (first (:channel/slack results))]
               (testing "renderer is called with the subscription's dashboard id"
                 (is (= dashboard-id (:dashboard-id @render-args))))
               (testing "the slack message carries the rendered PDF"
                 (is (bytes? (-> msg :pdf :bytes)))
                 (is (str/ends-with? (-> msg :pdf :filename) ".pdf")))
               (testing "it's a single message: no chart-image blocks, title/link ride along as the PDF caption"
                 (is (empty? (:blocks msg)))
                 (is (str/includes? (-> msg :pdf :comment) "Aviary KPIs")))))))))))

(deftest dashboard-sub-slack-no-pdf-sends-images-test
  (testing "Without :include_pdf, Slack still sends chart images and no PDF"
    (notification.tu/with-channel-fixtures [:channel/slack]
      (mt/with-temp [:model/Card          {card-id :id} {:name          pulse.test-util/card-name
                                                         :display       :line
                                                         :dataset_query (mt/mbql-query orders {:limit 1})}
                     :model/Dashboard     {dashboard-id :id} {:name "Aviary KPIs"}
                     :model/DashboardCard _ {:dashboard_id dashboard-id :card_id card-id :row 0}
                     :model/Pulse         {pulse-id :id} {:name "Pulse Name" :dashboard_id dashboard-id}
                     :model/PulseCard     _ {:pulse_id pulse-id :card_id card-id :position 0}
                     :model/PulseChannel  _ {:pulse_id     pulse-id
                                             :channel_type "slack"
                                             :details      {:channel "#general"}}]
        (pulse.test-util/slack-test-setup!
         (let [results (pulse.test-util/with-captured-channel-send-messages!
                         (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))
               msg     (first (:channel/slack results))]
           (is (nil? (:pdf msg)))
           (is (some #(= "image" (:type %)) (:blocks msg)))))))))
