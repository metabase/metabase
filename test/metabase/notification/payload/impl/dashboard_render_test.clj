(ns metabase.notification.payload.impl.dashboard-render-test
  "Email and Slack rendering of stored dashboard notifications sent through the scheduled job's path; ported from the
  rendering tests of `metabase.pulse.dashboard-subscription-test`."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.payload.impl.dashboard-render-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [hiccup.core :refer [html]]
   [metabase.channel.impl.slack :as channel.slack]
   [metabase.channel.render.body :as body]
   [metabase.channel.render.core :as channel.render]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.dashboard-test-util :as dashboard.tu]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.test-util :as notification.tu]
   [metabase.parameters.shared :as shared.params]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest basic-table-test
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false} :display :table}
   "9 results, so no attachment aside from dashboard icon"
   {:card (dashboard.tu/checkins-query-card {:aggregation nil, :limit 9})

    :fixture
    (fn [_ thunk]
      (mt/with-dynamic-fn-redefs [body/attached-results-text
                                  (dashboard.tu/wrap-function (mt/original-fn #'body/attached-results-text))]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (is (= (dashboard.tu/rasta-dashsub-message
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
                          dashboard.tu/png-attachment]})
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
     (fn [{:keys [card-id dashboard-id]} [message]]
       ;; If we don't force the thunk, the rendering code will never execute and attached-results-text won't be
       ;; called
       (testing "\"more results in attachment\" text should not be present for Slack messages"
         (testing "Slack message"
           (is (= {:channel "#general"
                   :blocks  (dashboard.tu/default-slack-blocks dashboard-id [card-id])}
                  message)))
         (testing "attached-results-text should be invoked exactly once"
           (is (= 1
                  (count (dashboard.tu/input (mt/dynamic-value #'body/attached-results-text))))))
         (testing "attached-results-text should return nil since it's a slack message"
           (is (= [nil]
                  (dashboard.tu/output (mt/dynamic-value #'body/attached-results-text)))))))}}))

(deftest virtual-card-test
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}, :dashcard {:row 0, :col 0}}
   "Dashboard subscription that includes a virtual (markdown) card"
   {:card (dashboard.tu/checkins-query-card {})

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
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs" true
                                                                "header"      true}
                                                               dashboard.tu/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs"
                                                     #"header")))))

     :slack
     (fn [{:keys [card-id dashboard-id]} [message]]
       (let [id (t2/select-one-pk :model/DashboardCard :card_id card-id :dashboard_id dashboard-id)]
         (testing "Markdown cards are included in attachments list as :blocks sublists, and markdown is
                  converted to mrkdwn (Slack markup language)"
           (is (= {:channel "#general"
                   :blocks  [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
                             {:type "section"
                              :fields [{:type "mrkdwn" :text (format "<https://testmb.com/dashboard/%d|*Sent from Metabase Test by Rasta Toucan*>" dashboard-id)}
                                       dashboard.tu/slack-branding-text]}
                             {:type "section"
                              :text {:type "mrkdwn"
                                     :text (format "<https://testmb.com/dashboard/%d#scrollTo=%d|Test card>"
                                                   dashboard-id
                                                   id)
                                     :verbatim true}}
                             {:type "section" :text {:type "plain_text" :text "1,000"}}
                             {:type "section" :text {:type "mrkdwn" :text "*header*"}}]}
                  message)))))}}))

(deftest virtual-card-heading-test
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}, :dashcard {:row 0, :col 0}}
   "Dashboard subscription that includes a virtual card. For heading cards we escape markdown, add a heading markdown, and don't subsitute tags."
   {:card (dashboard.tu/checkins-query-card {})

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
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs"                      true
                                                                "header, quote isn&apos;t escaped" true}
                                                               dashboard.tu/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs"
                                                     #"header, quote isn&apos;t escaped")))))

     :slack
     (fn [{:keys [card-id dashboard-id]} [message]]
       (let [id (t2/select-one-pk :model/DashboardCard :card_id card-id :dashboard_id dashboard-id)]
         (testing "Markdown cards are included in attachments list as :blocks sublists, and markdown isn't
                  converted to mrkdwn (Slack markup language)"
           (is (= {:channel "#general"
                   :blocks [{:type "header" :text {:type "plain_text" :text "Aviary KPIs" :emoji true}}
                            {:type "section"
                             :fields [{:type "mrkdwn" :text (format "<https://testmb.com/dashboard/%d|*Sent from Metabase Test by Rasta Toucan*>" dashboard-id)}
                                      dashboard.tu/slack-branding-text]}
                            {:type "section"
                             :text {:type "mrkdwn"
                                    :text (format "<https://testmb.com/dashboard/%d#scrollTo=%d|Test card>"
                                                  dashboard-id
                                                  id)
                                    :verbatim true}}
                            {:type "section" :text {:type "plain_text" :text "1,000"}}
                            {:type "section" :text {:type "mrkdwn" :text "*# header, quote isn't escaped*"}}]}
                  message)))))}}))

(deftest dashboard-filter-test
  (with-redefs [channel.slack/attachment-text-length-limit 15]
    (dashboard.tu/tests!
     {:notification-dashboard {:skip_if_empty false}
      :dashboard              dashboard.tu/test-dashboard}
     "Dashboard subscription that includes a dashboard filters"
     {:card (dashboard.tu/checkins-query-card {})

      :fixture
      (fn [_ thunk]
        (thunk))

      :assert
      {:email
       (fn [_ [email]]
         (testing "Markdown cards are included in email subscriptions"
           (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs" true
                                                                  "<a class=\\\"title\\\" href=\\\"https://testmb.com/dashboard/\\d+\\?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021\\\"" true}
                                                                 dashboard.tu/png-attachment]})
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
                                 dashboard.tu/slack-branding-text]}
                               {:type "section"
                                :text {:type "mrkdwn"
                                       :text (format "<https://testmb.com/dashboard/%d?state=CA&state=NY&state=NJ&quarter_and_year=Q1-2021#scrollTo=%d|Test card>"
                                                     dashboard-id
                                                     id)
                                       :verbatim true}}
                               {:type "section" :text {:type "plain_text" :text "1,000"}}]}
                    message)))))}})))

(deftest dashboard-filter-with-empty-default-test
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}
    :dashboard              (update dashboard.tu/test-dashboard :parameters
                                    (fn [params]
                                      (for [param params]
                                        (cond-> param
                                          (= "State" (:name param)) (assoc :default [])))))}
   "Dashboard subscription whose text filter had its default value cleared to [] still sends (#76854)"
   {:card (dashboard.tu/checkins-query-card {})

    :fixture
    (fn [_ thunk]
      (thunk))

    :assert
    {:email
     (fn [_ [email]]
       (testing "The subscription is delivered and the empty filter is left out"
         (is (some? email))
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs"      true
                                                                "Quarter and Year" true
                                                                "State"            false}
                                                               dashboard.tu/png-attachment]})
                (mt/summarize-multipart-single-email email
                                                     #"Aviary KPIs"
                                                     #"Quarter and Year"
                                                     #"State")))))}}))

(deftest dashboard-filter-html-escaping-test
  (let [name-html  "<b>Bold</b>"
        value-html "R&D <i>x</i>"]
    (dashboard.tu/tests!
     {:notification-dashboard {:skip_if_empty false}
      :dashboard              (update dashboard.tu/test-dashboard :parameters
                                      (fn [params]
                                        (for [param params]
                                          (cond-> param
                                            (= "State" (:name param)) (assoc :name    name-html
                                                                             :default [value-html])))))}
     "Dashboard subscription whose filter name and value contain HTML delivers them escaped"
     {:card (dashboard.tu/checkins-query-card {})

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
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}
    :dashboard              dashboard.tu/test-dashboard}
   "A filter that fails to render is skipped instead of failing the whole subscription"
   {:card (dashboard.tu/checkins-query-card {})

    :fixture
    (fn [_ thunk]
      (mt/with-dynamic-fn-redefs [shared.params/value-string (fn [& _] (throw (ex-info "boom" {})))]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (testing "email is still delivered, with the broken filters left out"
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs" true
                                                                "State"       false}
                                                               dashboard.tu/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs" #"State")))))

     :slack
     (fn [_ [message]]
       (testing "slack message is still delivered, with the broken filters left out"
         (is (some? message))
         (is (not (str/includes? (pr-str message) "*State*")))))}}))

(deftest dashboard-with-header-filters-test
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}
    :dashboard              dashboard.tu/test-dashboard}
   "Dashboard subscription that includes a header card with inline_parameters"
   {:card (dashboard.tu/checkins-query-card {})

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
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"(?s)## Dashboard Header.*State.*CA, NY, and NJ" true}
                                                               dashboard.tu/png-attachment]})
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
                                       dashboard.tu/slack-branding-text]}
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
    (dashboard.tu/tests!
     {:notification-dashboard {:skip_if_empty false}
      :dashboard              dashboard.tu/test-dashboard}
     "Dashboard subscription whose heading card contains HTML delivers it escaped"
     {:card (dashboard.tu/checkins-query-card {})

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
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}
    :dashboard              dashboard.tu/test-dashboard
    :dashcard               {:inline_parameters ["63e719d0"]}}
   "Dashboard subscription that includes a card with dashcard-level inline parameters"
   {:card (dashboard.tu/checkins-query-card {})

    :fixture
    (fn [_ thunk]
      (mt/with-temporary-setting-values [site-name "Metabase Test"]
        (thunk)))

    :assert
    {:email
     (fn [_ [email]]
       (testing "Dashcard with inline parameters includes parameter values below card title"
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"(?s)Test card.*State.*CA, NY, and NJ" true}
                                                               dashboard.tu/png-attachment]})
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
                                       dashboard.tu/slack-branding-text]}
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
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}
    :dashboard              dashboard.tu/test-dashboard}
   "Dashboard that has link cards should render correctly"
   {:card    (dashboard.tu/checkins-query-card {})

    :fixture
    (fn [{dashboard-id :dashboard-id} thunk]
      (dashboard.tu/with-link-card-fixture-for-dashboard (t2/select-one :model/Dashboard :id dashboard-id) [_]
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
                                                      dashboard.tu/slack-branding-text]}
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
    (dashboard.tu/tests!
     {:notification-dashboard {:skip_if_empty false}, :dashcard {:row 0, :col 0}}
     "Dashboard subscription that includes a Markdown card that exceeds Slack's length limit when converted to mrkdwn"
     {:card (dashboard.tu/checkins-query-card {})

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
                                           dashboard.tu/slack-branding-text]}
                (second (:blocks message)))))}})))

(deftest archived-dashboard-test
  (dashboard.tu/tests!
   {:dashboard {:archived true}}
   "Dashboard subscriptions are not sent if dashboard is archived"
   {:card (dashboard.tu/checkins-query-card {})

    :assert
    {:slack
     (fn [_ messages]
       (is (empty? messages)))

     :email
     (fn [_ emails]
       (is (empty? emails)))}}))

(deftest render-dashboard-with-tabs-test
  (dashboard.tu/tests!
   {:notification-dashboard {:skip_if_empty false}
    :dashboard              dashboard.tu/test-dashboard}
   "Dashboard that has link cards should render correctly"
   {:card    (dashboard.tu/checkins-query-card {})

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
     (fn [{:keys [dashboard-id card-id]} [message]]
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
                              dashboard.tu/slack-branding-text]}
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
                 (dashboard.tu/thunk->boolean message)))))}}))

(deftest simple-pivot-table-test
  (testing "a Table card with the \"Pivot table\" toggle on is pivoted in email and Slack alike (#76931)"
    ;; do-test!, not tests!: given no message, tests! runs nothing, which left the pulse version of this test vacuous
    (dashboard.tu/do-test!
     {:notification-dashboard {:skip_if_empty false}
      :display                :table
      :card                   {:dataset_query          (mt/mbql-query orders
                                                         {:aggregation [[:count]]
                                                          :breakout    [$product_id->products.category
                                                                        $user_id->people.source]})
                               :visualization_settings {:table.pivot        true
                                                        :table.pivot_column "SOURCE"
                                                        :table.cell_column  "count"}}
      ;; Slack rasterizes the rendered hiccup; wrap the rasterizer to see what it was given
      :fixture                (fn [_ thunk]
                                (mt/with-dynamic-fn-redefs [channel.render/png-from-render-info
                                                            (dashboard.tu/wrap-function
                                                             (mt/original-fn #'channel.render/png-from-render-info))]
                                  (thunk)))
      :assert
      {:email
       (fn [_ [email]]
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{">Facebook</th>" true
                                                                ">Product → Category</th>" true}
                                                               dashboard.tu/png-attachment]})
                (mt/summarize-multipart-single-email email
                                                     #">Facebook</th>"
                                                     #">Product → Category</th>"))))
       :slack
       (fn [_ _]
         (let [[[rendered-info]] (dashboard.tu/input (mt/dynamic-value #'channel.render/png-from-render-info))
               h                 (html (:content rendered-info))]
           (testing "the hiccup handed to the rasterizer is the pivoted grid"
             (is (str/includes? h ">Facebook</th>"))
             (is (str/includes? h ">Product → Category</th>"))
             ;; header row + Doohickey, Gadget, Gizmo, Widget
             (is (= 5 (count (re-seq #"<tr" h)))))))}})))

(deftest dashboard-subscription-email-branding-respects-whitelabel-test
  (testing "the 'Made with Metabase' footer in dashboard subscription emails respects the :whitelabel premium feature"
    (let [mp            (mt/metadata-provider)
          query         (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          has-branding? (fn [email] (str/includes? (-> email :message first :content) "Made with"))]
      (mt/with-premium-features #{}
        (dashboard.tu/do-test!
         {:card   {:dataset_query query}
          :assert {:email (fn [_ [email]] (is (true? (has-branding? email))))}}))
      ;; Whitelabeling is only wired up in EE builds (`enable-whitelabeling?` is gated on
      ;; `config/ee-available?`), so `:whitelabel` can never hide the footer on OSS builds.
      ;; The EE app-db jobs run this same file with EE on the classpath and cover the hidden case.
      (mt/when-ee-evailable
       (mt/with-premium-features #{:whitelabel}
         (dashboard.tu/do-test!
          {:card   {:dataset_query query}
           :assert {:email (fn [_ [email]] (is (false? (has-branding? email))))}}))))))

(defn- send-to-rasta!
  "Send the stored dashboard `notification`, which emails Rasta, as the job does, and return the email sent."
  [notification]
  (-> (notification.tu/with-channel-fixtures [:channel/email]
        (notification.tu/send-dashboard-notification! notification))
      :channel/email
      first))

(deftest dashboard-description-markdown-test
  (testing "Dashboard description renders markdown"
    (notification.tu/with-dashboard-notification
      [notification {:dashboard     {:description "# dashboard description"}
                     :card          {:name          "Test card"
                                     :dataset_query {:database (mt/id)
                                                     :type     :native
                                                     :native   {:query "select * from checkins"}}
                                     :display       :table}
                     :subscriptions [notification.tu/default-cron-subscription]
                     :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
      (is (= "<h1>dashboard description</h1>"
             (->> (send-to-rasta! notification)
                  :message first :content
                  (re-find #"<h1>dashboard description</h1>")))))))

(deftest dashboard-disable-links-test
  (testing "Dashboard with links disabled"
    (notification.tu/with-dashboard-notification
      [notification {:dashboard              {:name "dashboard subscription with disabled links"}
                     :card                   {:name          "Test card"
                                              :dataset_query {:database (mt/id)
                                                              :type     :native
                                                              :native   {:query "select * from orders limit 1"}}
                                              :display       :table}
                     :notification-dashboard {:disable_links true}
                     :subscriptions          [notification.tu/default-cron-subscription]
                     :handlers               [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
      (let [has-link? (fn [disable-links]
                        (notification.tu/without-proof (t2/update! :model/NotificationDashboard :id (:payload_id notification) {:disable_links disable-links}))
                        (->> (send-to-rasta! notification)
                             :message first :content
                             (re-find #"href=")
                             (= "href=")))]
        (testing "test that disable_links: false will keep links in the email subscription"
          (is (true? (has-link? false))))
        (testing "test that disable_links: nil will keep links in the email subscription"
          (is (true? (has-link? nil))))
        (testing "test that disable_links: true will disable all links in the email subscription"
          (is (false? (has-link? true))))))))

(deftest multi-series-test
  (mt/with-temp
    [:model/Card {card-2 :id} {:name          "Serie card"
                               :display       "line"
                               :dataset_query (mt/mbql-query orders
                                                {:aggregation [[:sum $orders.subtotal]]
                                                 :breakout [$orders.created_at]})}]
    (notification.tu/with-dashboard-notification
      [notification {:dashboard     {:name "Aviary KPIs"}
                     :card          {:name          "Source card"
                                     :display       "line"
                                     :dataset_query (mt/mbql-query orders
                                                      {:aggregation [[:sum $orders.total]]
                                                       :breakout [$orders.created_at]})}
                     :subscriptions [notification.tu/default-cron-subscription]
                     :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
      (mt/with-temp
        [:model/DashboardCardSeries _ {:dashboardcard_id (-> notification :payload :dashboard_subscription_dashcards first :dashboard_card_id)
                                       :card_id          card-2
                                       :position         0}]
        (testing "Able to send a dashboard notification with multi series card without rendering error #46892"
          (let [error-msg (str @#'body/error-rendered-message)]
            (is (= (dashboard.tu/rasta-dashsub-message {:message [{error-msg false}
                                                                  ;; no result
                                                                  dashboard.tu/png-attachment
                                                                  ;; icon
                                                                  dashboard.tu/png-attachment]})
                   (mt/summarize-multipart-single-email (send-to-rasta! notification) (re-pattern error-msg))))))))))

(deftest exclude-archived-cards-test
  (notification.tu/with-dashboard-notification
    [notification {:dashboard     {:name "Aviary KPIs"}
                   :dashcards     [{:card {:name          "My Precious Card"
                                           :dataset_query (mt/mbql-query orders {:limit 1})}}
                                   {:card {:name          "Archived Card"
                                           :dataset_query (mt/mbql-query orders {:limit 1})
                                           :archived      true}}]
                   :subscriptions [notification.tu/default-cron-subscription]
                   :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
    (testing "Archived cards are not included in the result #47649"
      (is (= (dashboard.tu/rasta-dashsub-message {:message [{"My Precious Card" true
                                                             "Archived Card"    false}
                                                            ;; active card result
                                                            dashboard.tu/png-attachment]})
             (mt/summarize-multipart-single-email (send-to-rasta! notification)
                                                  #"My Precious Card" #"Archived Card"))))))

(deftest dashboard-with-rows-saved-to-disk-test
  (testing "whether the rows of a dashboard saved to disk or in memory, all channels should work"
    (doseq [limit [1 #_10]]
      (with-redefs [notification.payload.execute/cells-to-disk-threshold 5]
        (notification.tu/with-channel-fixtures [:channel/slack]
          (testing (if (> limit @#'notification.payload.execute/cells-to-disk-threshold)
                     "dashboard has rows saved to disk"
                     "dashboard has rows saved in memory")
            (notification.tu/with-dashboard-notification
              [notification {:dashboard     {:name "Aviary KPIs"}
                             :card          {:name          dashboard.tu/card-name
                                             :dataset_query (mt/mbql-query orders {:limit limit})}
                             :notification  {:creator_id (mt/user->id :rasta)}
                             :subscriptions [notification.tu/default-cron-subscription]
                             :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])
                                             (notification.tu/slack-handler)]}]
              (let [{:keys [dashboard_id dashboard_subscription_dashcards]} (:payload notification)
                    messages (notification.tu/send-dashboard-notification! notification)]
                (is (= (dashboard.tu/rasta-dashsub-message
                        {:message [{"Aviary KPIs" true}
                                   dashboard.tu/png-attachment]})
                       (mt/summarize-multipart-single-email
                        (first (:channel/email messages))
                        #"Aviary KPIs")))
                (is (=? {:channel "#general",
                         :blocks  (dashboard.tu/default-slack-blocks dashboard_id [(:card_id (first dashboard_subscription_dashcards))])}
                        (dashboard.tu/thunk->boolean (first (:channel/slack messages)))))))))))))
