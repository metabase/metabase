(ns metabase.notification.dashboard-test-util
  "Helpers for tests that send stored dashboard notifications: a harness that sends one through the scheduled job's
  path to email or Slack, and the fixtures and expected messages of the dashboard subscription tests."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.dashboard-test-util]}}}}}}
  (:require
   [clojure.test :refer :all]
   [hickory.core :as hik]
   [hickory.select :as hik.s]
   [metabase.channel.core :as channel]
   [metabase.lib.core :as lib]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Cards and dashboards ------------------------------------------------

(def card-name "Test card")

(defn checkins-query-card*
  "Basic query that will return results for an alert"
  [query-map]
  {:name          card-name
   :dataset_query query-map})

(defmacro checkins-query-card [query]
  `(checkins-query-card* (mt/mbql-query ~'checkins ~(merge {:aggregation [["count"]]} query))))

(defn venues-query-card [aggregation-op]
  {:name          card-name
   :dataset_query (mt/mbql-query venues
                    {:aggregation  [[aggregation-op $price]]})})

(def test-dashboard
  "A test dashboard with only the :parameters field included, for testing that dashboard filters
  render correctly in Slack messages and emails"
  {:parameters
   [{:name "State",
     :slug "state",
     :id "63e719d0",
     :default ["CA", "NY", "NJ"],
     :type "string/=",
     :sectionId "location"}
    {:name "Quarter and Year",
     :slug "quarter_and_year",
     :id "a6db3d8b",
     :default "Q1-2021"
     :type "date/quarter-year",
     :sectionId "date"}
    ;; Filter without default, should not be included in subscription
    {:name "Product title contains",
     :slug "product_title_contains",
     :id "acd0dfab",
     :type "string/contains",
     :sectionId "string"}]})

(defmacro with-metadata-data-cards
  "Provide a fixture that includes:
  - A card with a custom column
  - A model with curated metadata (override on the Tax Rate type)
  - A question based on the above model"
  [[base-card-id model-card-id question-card-id] & body]
  `(mt/dataset ~'test-data
     (mt/with-temp [:model/Card {~base-card-id :id} {:name          "Base question - no special metadata"
                                                     :dataset_query {:database (mt/id)
                                                                     :type     :query
                                                                     :query    {:source-table (mt/id :orders)
                                                                                :expressions  {"Tax Rate" [:/
                                                                                                           [:field (mt/id :orders :tax) {:base-type :type/Float}]
                                                                                                           [:field (mt/id :orders :total) {:base-type :type/Float}]]},
                                                                                :fields       [[:field (mt/id :orders :tax) {:base-type :type/Float}]
                                                                                               [:field (mt/id :orders :total) {:base-type :type/Float}]
                                                                                               [:expression "Tax Rate"]]
                                                                                :limit        10}}}
                    :model/Card {~model-card-id :id} (-> (mt/card-with-source-metadata-for-query
                                                          {:type     :query
                                                           :database (mt/id)
                                                           :query    {:source-table (format "card__%s" ~base-card-id)}})
                                                         (assoc :name "Model with percent semantic type"
                                                                :type :model)
                                                         (update :result_metadata
                                                                 ~(fn [metadata]
                                                                    (mapv #(cond-> %
                                                                             (= (:name %) "Tax Rate")
                                                                             (assoc :semantic_type :type/Percentage))
                                                                          metadata))))
                    :model/Card {~question-card-id :id} {:name          "Query based on model"
                                                         :dataset_query {:type     :query
                                                                         :database (mt/id)
                                                                         :query    {:source-table (format "card__%s" ~model-card-id)}}}]
       ~@body)))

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

(defn do-with-native-parameter-dashboard
  "Call `(f dashboard-id dashcards)` with a Dashboard whose parameter `__P__`, default `\"default-val\"`, feeds the
  required template tag of a native Card returning the row `row-<value>`. `dashcards` is the
  `:dashboard_subscription_dashcards` that sends the Card."
  [f]
  (let [mp    (mt/metadata-provider)
        query (lib/native-query mp "SELECT CONCAT('row-', {{p}}) AS val, 1 AS n")
        p-tag (first (lib/template-tags query))
        query (lib/with-template-tags query {"p" (assoc p-tag :required true)})]
    (mt/with-temp [:model/Card          {card-id :id}      {:dataset_query query :display "table"}
                   :model/Dashboard     {dashboard-id :id} {:parameters [{:name    "P"
                                                                          :slug    "p"
                                                                          :id      "__P__"
                                                                          :type    "category"
                                                                          :default "default-val"}]}
                   :model/DashboardCard {dashcard-id :id}  {:card_id            card-id
                                                            :dashboard_id       dashboard-id
                                                            :parameter_mappings [{:parameter_id "__P__"
                                                                                  :card_id      card-id
                                                                                  :target       [:variable [:template-tag "p"]]}]}]
      (f dashboard-id [{:card_id card-id :dashboard_card_id dashcard-id}]))))

;;; ------------------------------------------------ Expected messages ------------------------------------------------

(def png-attachment
  {:type         :inline
   :content-id   true
   :content-type "image/png"
   :content      java.net.URL})

(def csv-attachment
  {:type         :attachment
   :content-type "text/csv"
   :file-name    "Test card.csv",
   :content      java.net.URL
   :description  "More results for 'Test card'"
   :content-id   false})

(def xls-attachment
  {:type         :attachment
   :file-name    "Test card.xlsx"
   :content-type "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
   :content      java.net.URL
   :description  "More results for 'Test card'"
   :content-id   false})

(def thunk->boolean
  "A Slack message with the rendered info of each attachment replaced by whether it is there."
  notification.tu/slack-message->boolean)

(defn rasta-dashsub-message
  [& [data]]
  (merge {:subject       "Aviary KPIs"
          :recipients    #{"rasta@metabase.com"}
          :message-type  :attachments,
          :message        [{"Aviary KPIs" true}
                           png-attachment]
          :recipient-type nil}
         data))

(def slack-branding-text
  {:text "Made with Metabase :blue_heart:"
   :type "mrkdwn"})

(defn default-slack-blocks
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
               {:type "image" :slack_file {:id (format "%s.png" card-name)} :alt_text card-name}])))))

(defn email-data-tables
  "The rows of the inlined HTML tables of the captured email `messages`, each row a vector of cell texts; an empty table
  is []. Nil when no email was sent."
  [messages]
  (when-some [html-body (-> messages :channel/email first :message first :content)]
    (let [doc         (-> html-body hik/parse hik/as-hickory)
          data-tables (hik.s/select
                       (hik.s/class "pulse-body")
                       doc)]
      (mapv
       (fn [data-table]
         (->> (hik.s/select
               (hik.s/child
                (hik.s/tag :tbody)
                (hik.s/tag :tr))
               data-table)
              (mapv (comp (partial mapv (comp first :content)) :content))))
       data-tables))))

;;; ------------------------------------------------ Wrapped functions ------------------------------------------------

(defprotocol WrappedFunction
  (input [_])
  (output [_]))

(defn- invoke-with-wrapping
  "Apply `args` to `func`, capturing the arguments of the invocation and the result of the invocation. Store the
  arguments in `input-atom` and the result in `output-atom`."
  [input-atom output-atom func args]
  (swap! input-atom conj args)
  (let [result (apply func args)]
    (swap! output-atom conj result)
    result))

(defn wrap-function
  "Return a function that wraps `func`, not interfering with it but recording it's input and output, which is
  available via the `input` function and `output`function that can be used directly on this object"
  [func]
  (let [input (atom nil)
        output (atom nil)]
    (reify WrappedFunction
      (input [_] @input)
      (output [_] @output)
      clojure.lang.IFn
      (invoke [_ x1]
        (invoke-with-wrapping input output func [x1]))
      (invoke [_ x1 x2]
        (invoke-with-wrapping input output func [x1 x2]))
      (invoke [_ x1 x2 x3]
        (invoke-with-wrapping input output func [x1 x2 x3]))
      (invoke [_ x1 x2 x3 x4]
        (invoke-with-wrapping input output func [x1 x2 x3 x4]))
      (invoke [_ x1 x2 x3 x4 x5]
        (invoke-with-wrapping input output func [x1 x2 x3 x4 x5]))
      (invoke [_ x1 x2 x3 x4 x5 x6]
        (invoke-with-wrapping input output func [x1 x2 x3 x4 x5 x6]))
      (applyTo [_ args]
        (invoke-with-wrapping input output func (vec args))))))

;;; ------------------------------------------------ Channel setup ------------------------------------------------

(defn do-with-site-url!
  [thunk]
  (mt/with-temporary-setting-values [site-url "https://testmb.com"]
    (thunk)))

(defmacro email-test-setup!
  "Macro that ensures test-data is present and will use a fake inbox for emails"
  [& body]
  `(mt/with-fake-inbox
     (do-with-site-url! (fn [] ~@body))))

(defmacro slack-test-setup!
  "Macro that ensures test-data is present and disables sending of all notifications"
  [& body]
  `(with-redefs [channel/send! (constantly :noop)]
     (do-with-site-url! (fn [] ~@body))))

;;; ------------------------------------------------ Harness ------------------------------------------------

(defn do-test!
  "Run a single dashboard notification test: create a Dashboard \"Aviary KPIs\", created by Rasta, with one Card on it,
  and a stored dashboard notification of it, send the notification as the scheduled job does, and call the
  assertions of `:assert`, a map with `:email` and/or `:slack` functions, each tested with a notification sending to
  that channel only (Rasta by email, #general on Slack). Each is called

    (f object-ids messages)

  with `object-ids` `{:dashboard-id :card-id :dashcard-id :notification-id}` and the messages sent to its channel.

  `:card`, `:dashboard` and `:dashcard` are merged into the properties of the rows; `:display` is the Card's display,
  `:line` by default. `:notification-dashboard` is merged into the payload (`:skip_if_empty`, `:disable_links`,
  `:parameters`), `:notification-dashcard` into the NotificationDashboardCard (`:include_csv`, `:include_xls`,
  `:format_rows`, `:pivot_results`), and `:handler-details` is the handler's details (`:subject`, `:attachment_only`,
  `:include_pdf`). `:fixture`, when given, is called `(fixture object-ids thunk)` around the send, after the rows and
  the notification exist."
  [{:keys [card dashboard dashcard notification-dashboard notification-dashcard handler-details fixture display]
    assertions :assert}]
  {:pre [(map? assertions) ((some-fn :email :slack) assertions)]}
  (doseq [channel-type [:email :slack]
          :let         [f (get assertions channel-type)]
          :when        f]
    (assert (fn? f))
    (let [channel (keyword "channel" (name channel-type))]
      (notification.tu/with-channel-fixtures [channel]
        (testing (format "sent to %s channel" channel-type)
          (notification.tu/with-dashboard-notification
            [notification {:dashboard              (merge {:name        "Aviary KPIs"
                                                           :description "How are the birds doing today?"}
                                                          dashboard)
                           :dashcards              [(merge {:card     (merge {:name    card-name
                                                                              :display (or display :line)}
                                                                             card)
                                                            :dashcard (merge {:row 0} dashcard)}
                                                           notification-dashcard)]
                           :notification-dashboard notification-dashboard
                           :notification           {:creator_id (mt/user->id :rasta)}
                           :subscriptions          [notification.tu/default-cron-subscription]
                           :handlers               [(case channel-type
                                                      :email (notification.tu/email-handler [(mt/user->id :rasta)] handler-details)
                                                      :slack (notification.tu/slack-handler handler-details))]}]
            (let [{:keys [dashboard_id dashboard_subscription_dashcards]} (:payload notification)
                  {:keys [card_id dashboard_card_id]}                     (first dashboard_subscription_dashcards)
                  object-ids                                              {:dashboard-id    dashboard_id
                                                                           :card-id         card_id
                                                                           :dashcard-id     dashboard_card_id
                                                                           :notification-id (:id notification)}
                  thunk                                                   (fn []
                                                                            (f object-ids
                                                                               (get (do-with-site-url!
                                                                                     #(notification.tu/send-dashboard-notification! notification))
                                                                                    channel)))]
              (if fixture
                (fixture object-ids thunk)
                (thunk)))))))))

(defn tests!
  "Convenience for writing multiple tests using [[do-test!]]. `common` is a map of shared properties as passed
  to [[do-test!]] that is deeply merged with the individual maps for each test. Other args are alternating `testing`
  context messages and properties as passed to [[do-test!]]:

    (tests!
     ;; shared properties used for both tests
     {:card {:dataset_query (mt/mbql-query)}}

     \"Test 1\"
     {:assert {:email (fn [_object-ids _messages] (is ...))}}

     \"Test 2\"
     ;; override just the :display property of the Card
     {:card   {:display \"table\"}
      :assert {:email (fn [_object-ids _messages] (is ...))}})"
  [common & {:as message->m}]
  (doseq [[message m] message->m]
    (testing message
      (do-test! (merge-with merge common m)))))

(defmacro with-skip-if-empty-notification-result!
  "Run body with `result` bound to the [[email-data-tables]] of a stored dashboard notification, emailed to Rasta,
  with `:skip_if_empty` `skip-if-empty?`, of a Dashboard holding two Cards with the MBQL `query1` and `query2`, both
  attached as CSV. `result` is nil when no email is sent."
  [[result skip-if-empty? query1 query2] & body]
  `(notification.tu/with-dashboard-notification
     [notification# {:dashboard              {:name "The Dashboard"}
                     :dashcards              [{:card        {:name          "Card1"
                                                             :dataset_query {:database (mt/id)
                                                                             :type     :query
                                                                             :query    ~query1}}
                                               :include_csv true}
                                              {:card        {:name          "Card2"
                                                             :dataset_query {:database (mt/id)
                                                                             :type     :query
                                                                             :query    ~query2}}
                                               :include_csv true}]
                     :notification-dashboard {:skip_if_empty ~skip-if-empty?}
                     :subscriptions          [notification.tu/default-cron-subscription]
                     :handlers               [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
     (let [~result (email-data-tables (notification.tu/send-dashboard-notification! notification#))]
       ~@body)))
