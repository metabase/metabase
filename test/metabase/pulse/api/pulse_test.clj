(ns ^:mb/driver-tests metabase.pulse.api.pulse-test
  "Tests for /api/pulse endpoints."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.pulse.api.pulse-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.api.response :as api.response]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.channel.core :as channel]
   [metabase.channel.impl.http-test :as channel.http-test]
   [metabase.channel.rest.api.channel-test :as api.channel-test]
   [metabase.channel.settings :as channel.settings]
   [metabase.collections.models.collection :as collection]
   [metabase.driver :as driver]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.pulse.api :as pulse.api]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.models.pulse-test :as pulse-test]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.queries-rest.api.card-test :as api.card-test]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.http-client :as client]
   [metabase.test.mock.util :refer [pulse-channel-defaults]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [toucan2.core :as t2]))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Helper Fns & Macros                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- user-details [user]
  (select-keys
   user
   [:email :first_name :last_login :is_qbnewb :is_superuser :id :last_name :date_joined :common_name :locale :tenant_id :is_data_analyst]))

(defn- pulse-card-details [card]
  (-> (select-keys card [:id :collection_id :name :description :display])
      (update :display name)
      (update :collection_id boolean)
      ;; why? these fields in this last assoc are from the PulseCard model and this function takes the Card model
      ;; because PulseCard is somewhat hidden behind the scenes
      (assoc :include_csv false :include_xls false :dashboard_card_id nil :dashboard_id nil
             :format_rows true :pivot_results false
             :parameter_mappings nil)))

(defn- pulse-channel-details [channel]
  (select-keys channel [:schedule_type :schedule_details :channel_type :updated_at :details :pulse_id :id :enabled
                        :created_at]))

(defn- pulse-details [pulse]
  (merge
   (select-keys
    pulse
    [:id :name :created_at :updated_at :creator_id :collection_id :collection_position :entity_id :archived
     :archived_directly :skip_if_empty :dashboard_id :parameters :disable_links])
   {:creator  (user-details (t2/select-one 'User :id (:creator_id pulse)))
    :cards    (map pulse-card-details (:cards pulse))
    :channels (map pulse-channel-details (:channels pulse))}))

(defn- pulse-response [{:keys [created_at updated_at], :as pulse}]
  (-> pulse
      (dissoc :id)
      (assoc :created_at (some? created_at)
             :updated_at (some? updated_at))
      (update :collection_id boolean)
      (update :entity_id boolean)
      (update :cards #(for [card %]
                        (update card :collection_id boolean)))))

(defn- do-with-pulses-in-a-collection! [grant-collection-perms-fn! pulses-or-ids f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection collection]
      (grant-collection-perms-fn! (perms-group/all-users) collection)
      ;; use db/execute! instead of t2/update! so the updated_at field doesn't get automatically updated!
      (letfn [(move! [collection-id]
                (when (seq pulses-or-ids)
                  (t2/query-one {:update (t2/table-name :model/Pulse)
                                 :set    {:collection_id collection-id}
                                 :where  [:in :id (set (map u/the-id pulses-or-ids))]})))]
        (move! (u/the-id collection))
        (try
          (f)
          (finally
            (move! nil)))))))

(defmacro ^:private with-pulses-in-nonreadable-collection! [pulses-or-ids & body]
  `(do-with-pulses-in-a-collection! (constantly nil) ~pulses-or-ids (fn [] ~@body)))

(defmacro ^:private with-pulses-in-readable-collection! [pulses-or-ids & body]
  `(do-with-pulses-in-a-collection! perms/grant-collection-read-permissions! ~pulses-or-ids (fn [] ~@body)))

(defmacro ^:private with-pulses-in-writeable-collection! [pulses-or-ids & body]
  `(do-with-pulses-in-a-collection! perms/grant-collection-readwrite-permissions! ~pulses-or-ids (fn [] ~@body)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       /api/pulse/* AUTHENTICATION Tests                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

;; We assume that all endpoints for a given context are enforced by the same middleware, so we don't run the same
;; authentication test on every single individual endpoint

(deftest authentication-test
  (is (= (:body api.response/response-unauthentic) (client/client :get 401 "pulse")))
  (is (= (:body api.response/response-unauthentic) (client/client :put 401 "pulse/13"))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                POST /api/pulse                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private default-post-card-ref-validation-error
  {:errors
   {:cards (str "one or more value must be a map with the following keys "
                "`(collection_id, description, display, id, include_csv, include_xls, name, dashboard_id, parameter_mappings)`, "
                "or value must be a map with the keys `id`, `include_csv`, `include_xls`, and `dashboard_card_id`., "
                "or value must be a map with the keys `include_csv`, `include_xls`, and `dashboard_card_id`.")}})

(deftest create-pulse-validation-test
  (doseq [[input expected-error]
          {{}
           {:errors {:name "value must be a non-blank string."}
            :specific-errors {:name ["missing required key, received: nil"]}}

           {:name "abc"}
           default-post-card-ref-validation-error

           {:name  "abc"
            :cards "foobar"}
           default-post-card-ref-validation-error

           {:name  "abc"
            :cards ["abc"]}
           {:errors {:cards "value must be a map with the keys `include_csv`, `include_xls`, and `dashboard_card_id`.",
                     :channels #(str/starts-with? % "one or more map")}}

           {:name  "abc"
            :cards [{:id 100, :include_csv false, :include_xls false, :dashboard_card_id nil}
                    {:id 200, :include_csv false, :include_xls false, :dashboard_card_id nil}]}
           {:errors {:channels #(str/starts-with? % "one or more map")}}

           {:name     "abc"
            :cards    [{:id 100, :include_csv false, :include_xls false, :dashboard_card_id nil}
                       {:id 200, :include_csv false, :include_xls false, :dashboard_card_id nil}]
            :channels "foobar"}
           {:errors {:channels #(str/starts-with? % "one or more map")}}

           {:name     "abc"
            :cards    [{:id 100, :include_csv false, :include_xls false, :dashboard_card_id nil}
                       {:id 200, :include_csv false, :include_xls false, :dashboard_card_id nil}]
            :channels ["abc"]}
           {:errors {:channels #(str/starts-with? % "one or more map")}}}]
    (testing (pr-str input)
      (is (=? expected-error
              (mt/user-http-request :rasta :post 400 "pulse" input))))))

(deftest create-pulse-rejects-card-without-export-flags-test
  (testing "POST /api/pulse rejects a card entry missing `include_csv` and `include_xls`"
    (is (=? {:errors {:cards {:include_csv #".*valid boolean.*"
                              :include_xls #".*valid boolean.*"}}}
            (mt/user-http-request :rasta :post 400 "pulse" {:name     "abc"
                                                            :cards    [{:id 100}]
                                                            :channels [{:channel_type  "email"
                                                                        :schedule_type "daily"
                                                                        :schedule_hour 12
                                                                        :enabled       true
                                                                        :recipients    []}]})))))

(defn- remove-extra-channels-fields [channels]
  (for [channel channels]
    (-> channel
        (dissoc :id :pulse_id :created_at :updated_at)
        (update :entity_id boolean))))

(def pulse-defaults
  {:collection_id       nil
   :collection_position nil
   :created_at          true
   :skip_if_empty       false
   :updated_at          true
   :archived            false
   :archived_directly   false
   :dashboard_id        nil
   :entity_id           true
   :parameters          []
   :disable_links       false})

(def ^:private daily-email-channel
  {:enabled       true
   :channel_type  "email"
   :schedule_type "daily"
   :schedule_hour 12
   :schedule_day  nil
   :recipients    []})

(def pulse-channel-email-default
  {:enabled        true
   :channel_type   "email"
   :channel_id     nil
   :schedule_type  "hourly"})

(def pulse-channel-slack-test
  {:enabled        true
   :channel_type   "slack"
   :channel_id     nil
   :schedule_type  "hourly"
   :details        {:channels "#general"}})

(deftest create-pulse-rejects-bad-email-subject-test
  (testing "POST /api/pulse rejects an email subject that is blank, too long, or more than one line"
    (doseq [subject ["   "
                     (apply str (repeat 256 "a"))
                     "Weekly KPIs\nBcc: someone@example.com"
                     "Weekly KPIs\r"]]
      (testing (pr-str subject)
        (is (=? {:specific-errors {:channels some?}}
                (mt/user-http-request :rasta :post 400 "pulse"
                                      {:name     "abc"
                                       :cards    [{:id 100, :include_csv false, :include_xls false, :dashboard_card_id nil}]
                                       :channels [(assoc daily-email-channel :details {:subject subject})]})))))))

(deftest create-pulse-refuses-incomplete-schedule-test
  (testing "POST /api/pulse refuses a channel whose schedule lacks what its type takes, a key left out counting as nil"
    (mt/with-model-cleanup [:model/Collection]
      (let [[collection] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Card       card       {}]
          (api.card-test/with-cards-in-readable-collection! [card]
            (mt/with-model-cleanup [:model/Pulse]
              (doseq [channel [(dissoc daily-email-channel :schedule_hour)
                               (-> daily-email-channel (assoc :schedule_type "weekly") (dissoc :schedule_day))
                               (-> daily-email-channel (assoc :schedule_type "monthly") (dissoc :schedule_day))]]
                (testing (pr-str channel)
                  (mt/user-http-request :rasta :post 400 "pulse"
                                        {:name          "Incomplete schedule"
                                         :collection_id (u/the-id collection)
                                         :cards         [{:id (u/the-id card), :include_csv false, :include_xls false, :dashboard_card_id nil}]
                                         :channels      [channel]})
                  (is (not (t2/exists? :model/Pulse :collection_id (u/the-id collection)))))))))))))

(deftest create-pulse-with-email-subject-test
  (testing "POST /api/pulse stores an email subject that GET /api/pulse/:id returns"
    (mt/with-model-cleanup [:model/Collection]
      (let [[collection] (collection/create-collections! [{:name (mt/random-name)}])]
        (mt/with-temp [:model/Card       card       {}
                       :model/Dashboard  dashboard  {:name "Birdcage KPIs" :collection_id (u/the-id collection)}]
          (api.card-test/with-cards-in-readable-collection! [card]
            (mt/with-model-cleanup [:model/Pulse]
              (let [{pulse-id :id} (mt/user-http-request :rasta :post 200 "pulse"
                                                         {:name          "Birdcage KPIs"
                                                          :collection_id (u/the-id collection)
                                                          :dashboard_id  (u/the-id dashboard)
                                                          :cards         [{:id                (u/the-id card)
                                                                           :include_csv       false
                                                                           :include_xls       false
                                                                           :dashboard_card_id nil}]
                                                          :channels      [(assoc daily-email-channel
                                                                                 :details {:subject "Birdcage KPIs, Account A"})]})]
                (is (=? {:channels [{:details {:subject "Birdcage KPIs, Account A"}}]}
                        (mt/user-http-request :rasta :get 200 (str "pulse/" pulse-id))))))))))))

(deftest create-test
  (testing "POST /api/pulse"
    (testing "legacy pulse"
      (mt/with-temp [:model/Card card-1 {}
                     :model/Card card-2 {}
                     :model/Dashboard _ {:name "Birdcage KPIs"}]
        (mt/with-model-cleanup [:model/Collection]
          (let [[collection] (collection/create-collections! [{:name (mt/random-name)}])]
            (api.card-test/with-cards-in-readable-collection! [card-1 card-2]
              (mt/with-model-cleanup [:model/Pulse]
                (is (= (merge
                        pulse-defaults
                        {:name          "A Pulse"
                         :creator_id    (mt/user->id :rasta)
                         :creator       (user-details (mt/fetch-user :rasta))
                         :cards         (for [card [card-1 card-2]]
                                          (assoc (pulse-card-details card)
                                                 :collection_id true))
                         :channels      [(merge pulse-channel-defaults
                                                {:channel_type  "email"
                                                 :schedule_type "daily"
                                                 :schedule_hour 12
                                                 :recipients    []})]
                         :collection_id true})
                       (-> (mt/user-http-request :rasta :post 200 "pulse" {:name          "A Pulse"
                                                                           :collection_id (u/the-id collection)
                                                                           :cards         [{:id                (u/the-id card-1)
                                                                                            :include_csv       false
                                                                                            :include_xls       false
                                                                                            :dashboard_card_id nil}
                                                                                           {:id                (u/the-id card-2)
                                                                                            :include_csv       false
                                                                                            :include_xls       false
                                                                                            :dashboard_card_id nil}]
                                                                           :channels      [daily-email-channel]
                                                                           :skip_if_empty false})
                           pulse-response
                           (update :channels remove-extra-channels-fields))))))))))
    (testing "dashboard subscriptions"
      (mt/with-model-cleanup [:model/Collection]
        (let [[collection] (collection/create-collections! [{:name (mt/random-name)}])]
          (mt/with-temp
            [:model/Card       card-1                       {}
             :model/Card       card-2                       {}
             :model/Dashboard  {permitted-dashboard-id :id} {:name "Birdcage KPIs" :collection_id (u/the-id collection)}
             :model/Dashboard  {blocked-dashboard-id :id}   {:name "[redacted]"}]
            (let [filter-params [{:id "abc123" :name "test" :type "date"}]
                  payload       {:name          "A Pulse"
                                 :collection_id (u/the-id collection)
                                 :cards         [{:id                (u/the-id card-1)
                                                  :include_csv       false
                                                  :include_xls       false
                                                  :dashboard_card_id nil}
                                                 {:id                (u/the-id card-2)
                                                  :include_csv       false
                                                  :include_xls       false
                                                  :dashboard_card_id nil}]
                                 :channels      [daily-email-channel]
                                 :dashboard_id  permitted-dashboard-id
                                 :skip_if_empty false
                                 :parameters filter-params}]
              (api.card-test/with-cards-in-readable-collection! [card-1 card-2]
                (mt/with-model-cleanup [:model/Pulse]
                  (testing "successful creation"
                    (is (= (merge
                            pulse-defaults
                            {:name          "A Pulse"
                             :creator_id    (mt/user->id :rasta)
                             :creator       (user-details (mt/fetch-user :rasta))
                             :cards         (for [card [card-1 card-2]]
                                              (assoc (pulse-card-details card)
                                                     :collection_id true))
                             :channels      [(merge pulse-channel-defaults
                                                    {:channel_type  "email"
                                                     :schedule_type "daily"
                                                     :schedule_hour 12
                                                     :recipients    []})]
                             :collection_id true
                             :dashboard_id  permitted-dashboard-id
                             :parameters  filter-params})
                           (-> (mt/user-http-request :rasta :post 200 "pulse" payload)
                               pulse-response
                               (update :channels remove-extra-channels-fields)))))
                  (testing "authorization"
                    (is (= "You don't have permissions to do that."
                           (mt/user-http-request :rasta :post 403 "pulse" (assoc payload :dashboard_id blocked-dashboard-id))))))))))))))

(defn- plain-card-ref [card]
  {:id (u/the-id card), :include_csv false, :include_xls false, :dashboard_card_id nil})

(deftest create-dashboard-subscription-without-collection-write-test
  (testing "POST /api/pulse"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll-id :id}  {}
                     :model/Card       card           {:collection_id coll-id}
                     :model/Dashboard  {dash-id :id}  {:collection_id coll-id}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) coll-id)
        (mt/with-model-cleanup [:model/Pulse]
          (let [payload {:name         "Subscription"
                         :cards        [(plain-card-ref card)]
                         :channels     [daily-email-channel]
                         :dashboard_id dash-id}]
            (testing "a dashboard subscription needs only read access to the dashboard's collection"
              (let [{pulse-id :id} (mt/user-http-request :rasta :post 200 "pulse" payload)]
                (testing "and is filed in that collection"
                  (is (= coll-id (t2/select-one-fn :collection_id :model/Pulse :id pulse-id))))))))))))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defn- do-with-dashboard-with-unreadable-card!
  "Call `f` with the ids of a dashboard in a collection All Users can curate, its two cards, one in that collection
  (`:readable-id`) and one in the collection `:hidden-coll-id` that All Users cannot see (`:unreadable-id`), and
  `:card-refs` to both that attach the second one as CSV."
  [f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection    {coll-id :id}          {}
                   :model/Collection    {hidden-coll-id :id}   {}
                   :model/Card          {readable-id :id}      {:name          "Readable Toucans"
                                                                :collection_id coll-id
                                                                :dataset_query (venues-count-query)}
                   :model/Card          {unreadable-id :id}    {:name          "Hidden Toucans"
                                                                :description   "Hidden description"
                                                                :collection_id hidden-coll-id
                                                                :dataset_query (venues-count-query)}
                   :model/Dashboard     {dash-id :id}          {:name "Toucan KPIs" :collection_id coll-id}
                   :model/DashboardCard {readable-dc-id :id}   {:dashboard_id dash-id :card_id readable-id}
                   :model/DashboardCard {unreadable-dc-id :id} {:dashboard_id dash-id :card_id unreadable-id :row 4}]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll-id)
      (mt/with-model-cleanup [:model/Pulse]
        (f {:dashboard-id   dash-id
            :hidden-coll-id hidden-coll-id
            :readable-id    readable-id
            :unreadable-id  unreadable-id
            :card-refs      [{:id readable-id :include_csv false :include_xls false :dashboard_card_id readable-dc-id}
                             {:id unreadable-id :include_csv true :include_xls false :dashboard_card_id unreadable-dc-id}]})))))

(defn- pulse-card-ids [pulse-id]
  (t2/select-fn-set :card_id :model/PulseCard :pulse_id pulse-id))

(defn- card-names
  "The id of each Card of `pulse` with its name, nil where the response hides it."
  [pulse]
  (into {} (map (juxt :id :name)) (:cards pulse)))

(deftest dashboard-subscription-with-cards-the-creator-cannot-read-test
  (testing "POST /api/pulse: a dashboard subscription with a card its creator cannot read is created (#18154)"
    (do-with-dashboard-with-unreadable-card!
     (fn [{:keys [dashboard-id readable-id unreadable-id card-refs]}]
       (let [payload {:name "Toucan KPIs" :dashboard_id dashboard-id :cards card-refs :channels [daily-email-channel]}]
         (testing "by a non-admin who cannot read the card, which is stored with its attachment choice but not shown"
           (let [{pulse-id :id :as pulse} (mt/user-http-request :rasta :post 200 "pulse" payload)]
             (is (=? [{:id readable-id :name "Readable Toucans" :include_csv false}
                      {:id          unreadable-id
                       :include_csv true
                       :name        (symbol "nil #_\"key is not present.\"")
                       :description (symbol "nil #_\"key is not present.\"")}]
                     (:cards pulse)))
             (is (= #{readable-id unreadable-id} (pulse-card-ids pulse-id)))
             (testing "GET /api/pulse/:id and GET /api/pulse do not show it either"
               (is (= {readable-id "Readable Toucans" unreadable-id nil}
                      (card-names (mt/user-http-request :rasta :get 200 (str "pulse/" pulse-id)))))
               (let [listed (m/find-first #(= pulse-id (:id %))
                                          (mt/user-http-request :rasta :get 200 "pulse" :dashboard_id dashboard-id))]
                 (is (= {readable-id "Readable Toucans" unreadable-id nil}
                        (card-names listed)))
                 (testing "and GET /api/pulse gives it the download level of a card that cannot be downloaded"
                   (is (= {readable-id "full" unreadable-id "none"}
                          (into {} (map (juxt :id :download_perms)) (:cards listed)))))))
             (testing "while an admin sees it"
               (is (= {readable-id "Readable Toucans" unreadable-id "Hidden Toucans"}
                      (card-names (mt/user-http-request :crowberto :get 200 (str "pulse/" pulse-id))))))))
         (testing "a pulse that is not a dashboard subscription is still refused"
           (is (= "You don't have permissions to do that."
                  (mt/user-http-request :rasta :post 403 "pulse" (dissoc payload :dashboard_id))))))))))

(deftest dashboard-subscription-update-with-cards-the-creator-cannot-read-test
  (testing "PUT /api/pulse/:id: the creator saves the subscription with a card they cannot read, keeping its attachment
              choice (#18154)"
    (do-with-dashboard-with-unreadable-card!
     (fn [{:keys [dashboard-id readable-id unreadable-id card-refs]}]
       (let [{pulse-id :id} (mt/user-http-request :rasta :post 200 "pulse"
                                                  {:name         "Toucan KPIs"
                                                   :dashboard_id dashboard-id
                                                   :cards        (take 1 card-refs)
                                                   :channels     [daily-email-channel]})]
         (is (= {readable-id "Readable Toucans" unreadable-id nil}
                (card-names (mt/user-http-request :rasta :put 200 (str "pulse/" pulse-id)
                                                  {:name "Renamed" :cards card-refs}))))
         (is (= #{readable-id unreadable-id} (pulse-card-ids pulse-id)))
         (is (t2/select-one-fn :include_csv :model/PulseCard :pulse_id pulse-id :card_id unreadable-id)))))))

(deftest dashboard-subscription-recipient-cannot-see-unreadable-cards-test
  (testing "GET /api/pulse/:id: a recipient does not see the name of a card they cannot read on an admin's subscription"
    (do-with-dashboard-with-unreadable-card!
     (fn [{:keys [dashboard-id readable-id unreadable-id card-refs]}]
       (let [{pulse-id :id} (mt/user-http-request :crowberto :post 200 "pulse"
                                                  {:name         "Toucan KPIs"
                                                   :dashboard_id dashboard-id
                                                   :cards        card-refs
                                                   :channels     [(assoc daily-email-channel
                                                                         :recipients [{:id (mt/user->id :rasta)}])]})]
         (is (= {readable-id "Readable Toucans" unreadable-id nil}
                (card-names (mt/user-http-request :rasta :get 200 (str "pulse/" pulse-id)))))
         (is (= {readable-id "Readable Toucans" unreadable-id nil}
                (card-names (m/find-first #(= pulse-id (:id %))
                                          (mt/user-http-request :rasta :get 200 "pulse" :creator_or_recipient true))))))))))

(defn- send-subscription!
  "Send the saved subscription `pulse-id` as the scheduler does. Returns its email, summarized with whether the body
  names each card and with the file name of each CSV attachment."
  [pulse-id]
  (let [email (-> (pulse.test-util/with-captured-channel-send-messages!
                    (pulse.send/send-pulse! (models.pulse/retrieve-pulse pulse-id)))
                  :channel/email
                  first)]
    (when email
      (let [summary (mt/summarize-multipart-single-email email #"Readable Toucans" #"Hidden Toucans")]
        {:body (m/find-first #(contains? % "Readable Toucans") (:message summary))
         :csvs (into #{} (comp (filter #(= "text/csv" (:content-type %))) (map :file-name)) (:message summary))}))))

(deftest dashboard-subscription-sends-only-cards-the-creator-can-read-test
  (testing "A saved subscription sends a card and its attachment only while its creator can read the card (#18154)"
    (mt/with-fake-inbox
      (do-with-dashboard-with-unreadable-card!
       (fn [{:keys [dashboard-id hidden-coll-id card-refs]}]
         (let [{pulse-id :id} (mt/user-http-request :rasta :post 200 "pulse"
                                                    {:name         "Toucan KPIs"
                                                     :dashboard_id dashboard-id
                                                     :cards        card-refs
                                                     :channels     [(assoc daily-email-channel
                                                                           :recipients [{:id (mt/user->id :crowberto)}])]})
               {only-id :id}  (mt/user-http-request :rasta :post 200 "pulse"
                                                    {:name         "Toucan KPIs attachments"
                                                     :dashboard_id dashboard-id
                                                     :cards        card-refs
                                                     :channels     [(assoc daily-email-channel
                                                                           :details    {:attachment_only true}
                                                                           :recipients [{:id (mt/user->id :crowberto)}])]})]
           (testing "before the creator can read it, a recipient who can read it gets neither the card nor its CSV"
             (is (=? {:body {"Readable Toucans" true "Hidden Toucans" false} :csvs #{}}
                     (send-subscription! pulse-id)))
             (testing "and an attachment-only channel whose one attachment is that card attaches nothing"
               (is (=? {:csvs #{}} (send-subscription! only-id)))))
           (perms/grant-collection-read-permissions! (perms-group/all-users) hidden-coll-id)
           (testing "once the creator can read it, the card and its CSV come back"
             (is (=? {:body {"Readable Toucans" true "Hidden Toucans" true} :csvs #(= 1 (count %))}
                     (send-subscription! pulse-id)))
             (is (=? {:csvs #(= 1 (count %))}
                     (send-subscription! only-id))))))))))

(deftest dashboard-subscription-test-send-leaves-out-cards-the-creator-cannot-read-test
  (testing "POST /api/pulse/test: the sender gets the dashboard without the cards the sender cannot read, and so does
            every recipient, even one who can read them (#18154)"
    (do-with-dashboard-with-unreadable-card!
     (fn [{:keys [dashboard-id card-refs]}]
       (mt/with-fake-inbox
         (let [messages (pulse.test-util/with-captured-channel-send-messages!
                          (is (= {:ok true}
                                 (mt/user-http-request :rasta :post 200 "pulse/test"
                                                       {:name         "Toucan KPIs"
                                                        :dashboard_id dashboard-id
                                                        :cards        card-refs
                                                        :channels     [(assoc daily-email-channel
                                                                              :recipients [(mt/fetch-user :rasta)
                                                                                           (mt/fetch-user :crowberto)])]}))))]
           (is (=? {:message    [{"Readable Toucans" true "Hidden Toucans" false} some?]
                    :recipients #{"rasta@metabase.com" "crowberto@metabase.com"}}
                   (mt/summarize-multipart-single-email (-> messages :channel/email first)
                                                        #"Readable Toucans"
                                                        #"Hidden Toucans")))))))))

(deftest create-pulse-in-root-collection-without-root-write-test
  (testing "POST /api/pulse"
    (mt/with-non-admin-groups-no-root-collection-perms
      (perms/grant-collection-read-permissions! (perms-group/all-users) collection/root-collection)
      (mt/with-temp [:model/Card      card          {}
                     :model/Dashboard {dash-id :id} {}]
        (mt/with-model-cleanup [:model/Pulse :model/Collection]
          (let [card-pulse {:name     "Card pulse"
                            :cards    [(plain-card-ref card)]
                            :channels [daily-email-channel]}]
            (testing "rasta cannot write to the root collection"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "collection" {:name "Root child"}))))
            (testing "a card-only pulse with no collection_id needs root write"
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :rasta :post 403 "pulse" card-pulse))))
            (testing "a root-write user can still create it"
              (let [{pulse-id :id} (mt/user-http-request :crowberto :post 200 "pulse" card-pulse)]
                (is (=? {:collection_id nil, :dashboard_id nil}
                        (t2/select-one :model/Pulse :id pulse-id)))))
            (testing "a subscription to a root dashboard lands in the root collection"
              (let [{pulse-id :id} (mt/user-http-request :rasta :post 200 "pulse"
                                                         (assoc card-pulse :name "Subscription" :dashboard_id dash-id))]
                (is (=? {:collection_id nil, :dashboard_id dash-id}
                        (t2/select-one :model/Pulse :id pulse-id)))))))))))

(deftest update-pulse-collection-without-write-test
  (testing "PUT /api/pulse/:id"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {src-id :id}   {}
                     :model/Collection {other-id :id} {}
                     :model/Pulse      {pulse-id :id} {:name "Card pulse", :collection_id src-id}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) src-id)
        (perms/grant-collection-read-permissions! (perms-group/all-users) collection/root-collection)
        (testing "cannot move into the root collection"
          (mt/user-http-request :rasta :put 403 (str "pulse/" pulse-id) {:collection_id nil})
          (is (= src-id (t2/select-one-fn :collection_id :model/Pulse :id pulse-id))))
        (testing "cannot move into a read-only collection"
          (mt/user-http-request :rasta :put 403 (str "pulse/" pulse-id) {:collection_id other-id})
          (is (= src-id (t2/select-one-fn :collection_id :model/Pulse :id pulse-id))))
        (testing "cannot un-archive a pulse in a collection it cannot write"
          (t2/update! :model/Pulse :id pulse-id {:archived true})
          (perms/revoke-collection-permissions! (perms-group/all-users) src-id)
          (mt/user-http-request :rasta :put 403 (str "pulse/" pulse-id) {:archived false})
          (is (true? (t2/select-one-fn :archived :model/Pulse :id pulse-id))))))))

(deftest create-with-hybrid-pulse-card-test
  (testing "POST /api/pulse"
    (testing "Create a pulse with a HybridPulseCard and a CardRef, PUT accepts this format, we should make sure POST does as well"
      (mt/with-temp [:model/Card card-1 {}
                     :model/Card card-2 {:name        "The card"
                                         :description "Info"
                                         :display     :table}]
        (api.card-test/with-cards-in-readable-collection! [card-1 card-2]
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (mt/with-model-cleanup [:model/Pulse]
              (is (= (merge
                      pulse-defaults
                      {:name          "A Pulse"
                       :creator_id    (mt/user->id :rasta)
                       :creator       (user-details (mt/fetch-user :rasta))
                       :cards         (for [card [card-1 card-2]]
                                        (assoc (pulse-card-details card)
                                               :collection_id true))
                       :channels      [(merge pulse-channel-defaults
                                              {:channel_type  "email"
                                               :schedule_type "daily"
                                               :schedule_hour 12
                                               :recipients    []})]
                       :collection_id true})
                     (-> (mt/user-http-request :rasta :post 200 "pulse" {:name          "A Pulse"
                                                                         :collection_id (u/the-id collection)
                                                                         :cards         [{:id                (u/the-id card-1)
                                                                                          :include_csv       false
                                                                                          :include_xls       false
                                                                                          :dashboard_card_id nil}
                                                                                         (-> card-2
                                                                                             (select-keys [:id :name :description :display :collection_id])
                                                                                             (assoc :include_csv false, :include_xls false, :dashboard_id nil,
                                                                                                    :dashboard_card_id nil, :parameter_mappings nil))]
                                                                         :channels      [daily-email-channel]
                                                                         :skip_if_empty false})
                         pulse-response
                         (update :channels remove-extra-channels-fields)))))))))))

(deftest create-csv-xls-test
  (testing "POST /api/pulse"
    (testing "Create a pulse with a csv and xls"
      (mt/with-temp [:model/Card card-1 {}
                     :model/Card card-2] {}
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection collection]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (mt/with-model-cleanup [:model/Pulse]
              (api.card-test/with-cards-in-readable-collection! [card-1 card-2]
                (is (= (merge
                        pulse-defaults
                        {:name          "A Pulse"
                         :creator_id    (mt/user->id :rasta)
                         :creator       (user-details (mt/fetch-user :rasta))
                         :cards         [(assoc (pulse-card-details card-1) :include_csv true, :include_xls true, :collection_id true, :dashboard_card_id nil)
                                         (assoc (pulse-card-details card-2) :collection_id true)]
                         :channels      [(merge pulse-channel-defaults
                                                {:channel_type  "email"
                                                 :schedule_type "daily"
                                                 :schedule_hour 12
                                                 :recipients    []})]
                         :collection_id true})
                       (-> (mt/user-http-request :rasta :post 200 "pulse" {:name          "A Pulse"
                                                                           :collection_id (u/the-id collection)
                                                                           :cards         [{:id                (u/the-id card-1)
                                                                                            :include_csv       true
                                                                                            :include_xls       true
                                                                                            :format_rows       true
                                                                                            :dashboard_card_id nil}
                                                                                           {:id                (u/the-id card-2)
                                                                                            :include_csv       false
                                                                                            :include_xls       false
                                                                                            :format_rows       true
                                                                                            :dashboard_card_id nil}]
                                                                           :channels      [daily-email-channel]
                                                                           :skip_if_empty false})
                           pulse-response
                           (update :channels remove-extra-channels-fields))))))))))))

(deftest create-with-collection-position-test
  (testing "POST /api/pulse"
    (testing "Make sure we can create a Pulse with a Collection position"
      (mt/with-model-cleanup [:model/Pulse]
        (letfn [(create-pulse! [expected-status-code pulse-name card collection]
                  (let [response (mt/user-http-request :rasta :post expected-status-code "pulse"
                                                       {:name                pulse-name
                                                        :cards               [{:id                (u/the-id card)
                                                                               :include_csv       false
                                                                               :include_xls       false
                                                                               :dashboard_card_id nil}]
                                                        :channels            [daily-email-channel]
                                                        :skip_if_empty       false
                                                        :collection_id       (u/the-id collection)
                                                        :collection_position 1})]
                    (testing "response"
                      (is (= nil
                             (:errors response))))))]
          (let [pulse-name (mt/random-name)]
            (mt/with-temp [:model/Card card {}]
              (mt/with-model-cleanup [:model/Collection]
                (let [[collection] (collection/create-collections! [{:name (mt/random-name)}])]
                  (api.card-test/with-cards-in-readable-collection! [card]
                    (create-pulse! 200 pulse-name card collection)
                    (is (= {:collection_id (u/the-id collection), :collection_position 1}
                           (mt/derecordize (t2/select-one [:model/Pulse :collection_id :collection_position] :name pulse-name)))))))))
          (testing "...but not if we don't have permissions for the Collection"
            (mt/with-non-admin-groups-no-root-collection-perms
              (let [pulse-name (mt/random-name)]
                (mt/with-temp [:model/Card       card {}
                               :model/Collection collection] {}
                  (create-pulse! 403 pulse-name card collection)
                  (is (= nil
                         (t2/select-one [:model/Pulse :collection_id :collection_position] :name pulse-name))))))))))))

(defn- create-dashboard-subscription-request
  "Return a `POST /api/pulse` body for a subscription to `dashboard-id` with `card-id`, merged with `collection-keys`."
  [pulse-name dashboard-id card-id collection-keys]
  (merge {:name          pulse-name
          :dashboard_id  dashboard-id
          :cards         [{:id                card-id
                           :include_csv       false
                           :include_xls       false
                           :dashboard_card_id nil}]
          :channels      [daily-email-channel]
          :skip_if_empty false}
         collection-keys))

(defn- stored-collection-keys
  "Return the `:collection_id` and `:collection_position` of the pulse named `pulse-name`, or nil."
  [pulse-name]
  (some-> (t2/select-one [:model/Pulse :collection_id :collection_position] :name pulse-name)
          mt/derecordize))

(deftest create-dashboard-subscription-collection-keys-test
  (testing "POST /api/pulse"
    (testing "A dashboard subscription refuses a `collection_position` or a different `collection_id`"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/Pulse]
          (mt/with-temp [:model/Collection {coll-a :id} {}
                         :model/Collection {coll-s :id} {}
                         :model/Dashboard  {dashboard-id :id} {:collection_id coll-a}
                         :model/Card       {card-id :id} {:collection_id coll-a}
                         :model/Card       {pin-1 :id} {:collection_id coll-s :collection_position 1}
                         :model/Card       {pin-2 :id} {:collection_id coll-s :collection_position 2}]
            ;; View-only access to the dashboard's collection A, and no access to S.
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-a)
            ;; :rasta cannot write to S. :crowberto can, so the request would pass the permission check for S.
            (doseq [user [:rasta :crowberto]]
              (testing (str "as " user)
                (doseq [[collection-keys message]
                        [[{:collection_id coll-s}
                          (tru "Mismatch detected between Dashboard''s `collection_id` ({0}) and `collection_id` ({1})"
                               coll-a coll-s)]
                         [{:collection_position 1}
                          "A dashboard subscription cannot have a collection position."]
                         [{:collection_id coll-a :collection_position 1}
                          "A dashboard subscription cannot have a collection position."]
                         [{:collection_id coll-s :collection_position 1}
                          "A dashboard subscription cannot have a collection position."]]]
                  (testing (str "400 for " (pr-str collection-keys))
                    (let [pulse-name (mt/random-name)]
                      (is (= message
                             (mt/user-http-request user :post 400 "pulse"
                                                   (create-dashboard-subscription-request
                                                    pulse-name dashboard-id card-id collection-keys))))
                      (testing "no pulse is created"
                        (is (nil? (stored-collection-keys pulse-name))))
                      (testing "pinned cards in the other collection do not move"
                        (is (= {pin-1 1, pin-2 2}
                               (t2/select-pk->fn :collection_position :model/Card :id [:in [pin-1 pin-2]])))))))
                (doseq [collection-keys [{}
                                         {:collection_id nil :collection_position nil}
                                         {:collection_id coll-a}]]
                  (testing (str "200 for " (pr-str collection-keys))
                    (let [pulse-name (mt/random-name)]
                      (mt/user-http-request user :post 200 "pulse"
                                            (create-dashboard-subscription-request
                                             pulse-name dashboard-id card-id collection-keys))
                      (testing "the subscription is saved in the dashboard's collection, unpinned"
                        (is (= {:collection_id coll-a, :collection_position nil}
                               (stored-collection-keys pulse-name)))))))))))))
    (testing "A dashboard subscription for a dashboard in the root collection"
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Collection {coll-s :id} {}
                       :model/Dashboard  {dashboard-id :id} {:collection_id nil}
                       :model/Card       {card-id :id} {:collection_id nil}]
          (testing "400 for a non-nil `collection_id`"
            (let [pulse-name (mt/random-name)]
              (mt/user-http-request :crowberto :post 400 "pulse"
                                    (create-dashboard-subscription-request
                                     pulse-name dashboard-id card-id {:collection_id coll-s}))
              (is (nil? (stored-collection-keys pulse-name)))))
          (testing "200 for a nil `collection_id`"
            (let [pulse-name (mt/random-name)]
              (mt/user-http-request :crowberto :post 200 "pulse"
                                    (create-dashboard-subscription-request
                                     pulse-name dashboard-id card-id {:collection_id nil}))
              (is (= {:collection_id nil, :collection_position nil}
                     (stored-collection-keys pulse-name))))))))))

(deftest update-dashboard-subscription-collection-keys-test
  (testing "PUT /api/pulse/:id"
    (testing "A dashboard subscription refuses a different `collection_id` or `collection_position`"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-model-cleanup [:model/Pulse]
          (mt/with-temp [:model/Collection {coll-a :id} {}
                         :model/Collection {coll-s :id} {}
                         :model/Dashboard  {dashboard-id :id} {:collection_id coll-a}
                         :model/Card       {card-id :id} {:collection_id coll-a}
                         :model/Card       {pin-1 :id} {:collection_id coll-a :collection_position 1}
                         :model/Card       {pin-2 :id} {:collection_id coll-a :collection_position 2}]
            ;; View-only access to the dashboard's collection A. Two cards are pinned there, at 1 and 2.
            (perms/grant-collection-read-permissions! (perms-group/all-users) coll-a)
            (doseq [user [:rasta :crowberto]]
              (testing (str "as " user)
                (let [pulse-name (mt/random-name)
                      {id :id}   (mt/user-http-request user :post 200 "pulse"
                                                       {:name          pulse-name
                                                        :dashboard_id  dashboard-id
                                                        :cards         [{:id                card-id
                                                                         :include_csv       false
                                                                         :include_xls       false
                                                                         :dashboard_card_id nil}]
                                                        :channels      [daily-email-channel]
                                                        :skip_if_empty false})
                      stored     #(t2/select-one [:model/Pulse :collection_id :collection_position] :id id)]
                  (doseq [updates [{:collection_position 1}
                                   {:collection_id coll-s, :collection_position 1}]]
                    (testing (pr-str updates)
                      (mt/user-http-request user :put 400 (str "pulse/" id) updates)
                      (testing "pinned cards in the collection do not move"
                        (is (= {pin-1 1, pin-2 2}
                               (t2/select-pk->fn :collection_position :model/Card :id [:in [pin-1 pin-2]]))))
                      (testing "the subscription stays in the dashboard's collection, unpinned"
                        (is (= {:collection_id coll-a, :collection_position nil}
                               (mt/derecordize (stored)))))))
                  (testing "values equal to the stored ones are accepted and change nothing"
                    (mt/user-http-request user :put 200 (str "pulse/" id)
                                          {:collection_id coll-a, :collection_position nil})
                    (is (= {:collection_id coll-a, :collection_position nil}
                           (mt/derecordize (stored))))))))))))))

(deftest update-archived-dashboard-subscription-refused-move-changes-nothing-test
  (testing "PUT /api/pulse/:id"
    (testing "A refused move does not reset `archived` or `skip_if_empty` to their defaults"
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Collection {coll-a :id} {}
                       :model/Collection {coll-s :id} {}
                       :model/Dashboard  {dashboard-id :id} {:collection_id coll-a}
                       :model/Card       {card-id :id} {:collection_id coll-a}]
          (let [{id :id} (mt/user-http-request :crowberto :post 200 "pulse"
                                               {:name          (mt/random-name)
                                                :dashboard_id  dashboard-id
                                                :cards         [{:id                card-id
                                                                 :include_csv       false
                                                                 :include_xls       false
                                                                 :dashboard_card_id nil}]
                                                :channels      [daily-email-channel]
                                                :skip_if_empty true})
                stored   #(mt/derecordize (t2/select-one [:model/Pulse :archived :skip_if_empty :collection_id]
                                                         :id id))]
            (t2/update! :model/Pulse :id id {:archived true})
            (let [before (stored)]
              (is (= {:archived true, :skip_if_empty true, :collection_id coll-a} before))
              (mt/user-http-request :crowberto :put 400 (str "pulse/" id) {:collection_id coll-s})
              (is (= before (stored))))))))))

(deftest validate-email-domains-test
  (mt/when-ee-evailable
   (mt/with-model-cleanup [:model/Pulse]
     (mt/with-premium-features #{:email-allow-list}
       (mt/with-temporary-setting-values [subscription-allowed-domains "example.com"]
         (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Test Dashboard"}
                        :model/Card      {card-id :id} {}]
           (let [pulse {:name          "Test Pulse"
                        :dashboard_id  dashboard-id
                        :cards         [{:id                card-id
                                         :include_csv       false
                                         :include_xls       false
                                         :dashboard_card_id nil}]
                        :channels      [{:channel_type  "email"
                                         :schedule_type "daily"
                                         :schedule_hour 12
                                         :recipients    []
                                         :enabled       true}]}
                 failed-recipients [{:email "ngoc@metabase.com"}
                                    {:email "ngoc@metaba.be"}]
                 success-recipients [{:email "ngoc@example.com"}]]
             (testing "on creation"
               (testing "fail if recipients does not match allowed domains"
                 (is (= "The following email addresses are not allowed: ngoc@metabase.com, ngoc@metaba.be"
                        (mt/user-http-request :crowberto :post 403 "pulse"
                                              (assoc-in pulse [:channels 0 :recipients] failed-recipients)))))
               (testing "success if recipients matches allowed domains"
                 (mt/user-http-request :crowberto :post 200 "pulse"
                                       (assoc-in pulse [:channels 0 :recipients] success-recipients))))
             (testing "on update"
               (mt/with-temp [:model/Pulse {pulse-id :id} {:name          "Test Pulse"
                                                           :dashboard_id  dashboard-id}]
                 (testing "fail if recipients does not match allowed domains"
                   (is (= "The following email addresses are not allowed: ngoc@metabase.com, ngoc@metaba.be"
                          (mt/user-http-request :crowberto :put 403 (format "pulse/%d" pulse-id)
                                                (assoc-in pulse [:channels 0 :recipients] failed-recipients)))))
                 (testing "success if recipients matches allowed domains"
                   (mt/user-http-request :crowberto :put 200 (format "pulse/%d" pulse-id)
                                         (assoc-in pulse [:channels 0 :recipients] success-recipients)))))
             (testing "on test send"
               (testing "fail if recipients does not match allowed domains"
                 (is (= "The following email addresses are not allowed: ngoc@metabase.com, ngoc@metaba.be"
                        (mt/user-http-request :crowberto :post 403 "pulse/test"
                                              (assoc-in pulse [:channels 0 :recipients] failed-recipients)))))
               (testing "success if recipients matches allowed domains"
                 (mt/user-http-request :crowberto :post 200 "pulse/test"
                                       (assoc-in pulse [:channels 0 :recipients] success-recipients)))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               PUT /api/pulse/:id                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private default-put-card-ref-validation-error
  {:errors
   {:cards (str "nullable one or more value must be a map with the following keys "
                "`(collection_id, description, display, id, include_csv, include_xls, name, dashboard_id, parameter_mappings)`, "
                "or value must be a map with the keys `id`, `include_csv`, `include_xls`, and `dashboard_card_id`., "
                "or value must be a map with the keys `include_csv`, `include_xls`, and `dashboard_card_id`.")}})

(deftest update-pulse-validation-test
  (testing "PUT /api/pulse/:id"
    (doseq [[input expected-error]
            {{:name 123}
             {:errors {:name "nullable value must be a non-blank string."},
              :specific-errors {:name ["should be a string, received: 123" "non-blank string, received: 123"]}}

             {:cards 123}
             default-put-card-ref-validation-error

             {:cards "foobar"}
             default-put-card-ref-validation-error

             {:cards ["abc"]}
             {:errors {:cards "value must be a map with the keys `include_csv`, `include_xls`, and `dashboard_card_id`."}}

             {:channels 123}
             {:errors {:channels #(str/starts-with? % "nullable one or more map")}}

             {:channels "foobar"}
             {:errors {:channels #(str/starts-with? % "nullable one or more map")}}

             {:channels ["abc"]}
             {:errors {:channels #(str/starts-with? % "nullable one or more map")}}}]
      (testing (pr-str input)
        (is (=? expected-error
                (mt/user-http-request :rasta :put 400 "pulse/1" input)))))))

(deftest update-test
  (testing "PUT /api/pulse/:id"
    (mt/with-temp [:model/Pulse                 pulse {}
                   :model/PulseChannel          pc    {:pulse_id (u/the-id pulse)}
                   :model/PulseChannelRecipient _     {:pulse_channel_id (u/the-id pc) :user_id (mt/user->id :rasta)}
                   :model/Card                  card  {}]
      (let [filter-params [{:id "123abc", :name "species", :type "string/="}]]
        (with-pulses-in-writeable-collection! [pulse]
          (api.card-test/with-cards-in-readable-collection! [card]
            (is (= (merge
                    pulse-defaults
                    {:name          "Updated Pulse"
                     :creator_id    (mt/user->id :rasta)
                     :creator       (user-details (mt/fetch-user :rasta))
                     :cards         [(assoc (pulse-card-details card)
                                            :collection_id true)]
                     :channels      [(merge pulse-channel-defaults
                                            {:channel_type  "slack"
                                             :schedule_type "hourly"
                                             :details       {:channels "#general"}
                                             :recipients    []})]
                     :collection_id true
                     :parameters    filter-params})
                   (-> (mt/user-http-request :rasta :put 200 (format "pulse/%d" (u/the-id pulse))
                                             {:name          "Updated Pulse"
                                              :cards         [{:id                (u/the-id card)
                                                               :include_csv       false
                                                               :include_xls       false
                                                               :dashboard_card_id nil}]
                                              :channels      [{:enabled       true
                                                               :channel_type  "slack"
                                                               :schedule_type "hourly"
                                                               :schedule_hour 12
                                                               :schedule_day  "mon"
                                                               :recipients    []
                                                               :details       {:channels "#general"}}]
                                              :skip_if_empty false
                                              :parameters    filter-params})
                       pulse-response
                       (update :channels remove-extra-channels-fields))))))))))

(deftest add-card-to-existing-test
  (testing "PUT /api/pulse/:id"
    (testing "Can we add a card to an existing pulse that has a card?"
      ;; Specifically this will include a HybridPulseCard (the original card associated with the pulse) and a CardRef
      ;; (the new card)
      (mt/with-temp [:model/Pulse                 pulse {:name "Original Pulse Name"}
                     :model/Card                  card-1 {:name        "Test"
                                                          :description "Just Testing"}
                     :model/PulseCard             _      {:card_id  (u/the-id card-1)
                                                          :pulse_id (u/the-id pulse)}
                     :model/Card                  card-2 {:name        "Test2"
                                                          :description "Just Testing2"}]
        (with-pulses-in-writeable-collection! [pulse]
          (api.card-test/with-cards-in-readable-collection! [card-1 card-2]
            ;; The FE will include the original HybridPulseCard, similar to how the API returns the card via GET
            (let [pulse-cards (:cards (mt/user-http-request :rasta :get 200 (format "pulse/%d" (u/the-id pulse))))]
              (is (= (merge
                      pulse-defaults
                      {:name          "Original Pulse Name"
                       :creator_id    (mt/user->id :rasta)
                       :creator       (user-details (mt/fetch-user :rasta))
                       :cards         (mapv (comp #(assoc % :collection_id true) pulse-card-details) [card-1 card-2])
                       :channels      []
                       :collection_id true})
                     (-> (mt/user-http-request :rasta :put 200 (format "pulse/%d" (u/the-id pulse))
                                               {:cards (concat pulse-cards
                                                               [{:id                (u/the-id card-2)
                                                                 :include_csv       false
                                                                 :include_xls       false
                                                                 :dashboard_card_id nil}])})
                         pulse-response
                         (update :channels remove-extra-channels-fields)))))))))))

(deftest update-collection-id-test
  (testing "Can we update *just* the Collection ID of a Pulse?"
    (mt/with-temp [:model/Pulse      pulse {}
                   :model/Collection collection] {}
      (mt/user-http-request :crowberto :put 200 (str "pulse/" (u/the-id pulse))
                            {:collection_id (u/the-id collection)})
      (is (= (t2/select-one-fn :collection_id :model/Pulse :id (u/the-id pulse))
             (u/the-id collection))))))

(deftest change-collection-test
  (testing "Can we change the Collection a Pulse is in (assuming we have the permissions to do so)?"
    (pulse-test/with-pulse-in-collection! [_db collection pulse]
      (mt/with-temp [:model/Collection new-collection]
        ;; grant Permissions for both new and old collections
        (doseq [coll [collection new-collection]]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll))
        ;; now make an API call to move collections
        (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse)) {:collection_id (u/the-id new-collection)})
        ;; Check to make sure the ID has changed in the DB
        (is (= (t2/select-one-fn :collection_id :model/Pulse :id (u/the-id pulse))
               (u/the-id new-collection)))))
    (testing "...but if we don't have the Permissions for the old collection, we should get an Exception"
      (pulse-test/with-pulse-in-collection! [_db _collection pulse]
        (mt/with-temp [:model/Collection new-collection]
          ;; grant Permissions for only the *new* collection
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) new-collection)
          ;; now make an API call to move collections. Should fail
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :put 403 (str "pulse/" (u/the-id pulse)) {:collection_id (u/the-id new-collection)}))))))
    (testing "...and if we don't have the Permissions for the new collection, we should get an Exception"
      (pulse-test/with-pulse-in-collection! [_db collection pulse]
        (mt/with-temp [:model/Collection new-collection]
          ;; grant Permissions for only the *old* collection
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
          ;; now make an API call to move collections. Should fail
          (is (=? "You don't have permissions to do that."
                  (mt/user-http-request :rasta :put 403 (str "pulse/" (u/the-id pulse)) {:collection_id (u/the-id new-collection)}))))))))

(deftest update-collection-position-test
  (testing "Can we change the Collection position of a Pulse?"
    (pulse-test/with-pulse-in-collection! [_ collection pulse]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
      (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                            {:collection_position 1})
      (is (= 1
             (t2/select-one-fn :collection_position :model/Pulse :id (u/the-id pulse)))))
    (testing "...and unset (unpin) it as well?"
      (pulse-test/with-pulse-in-collection! [_ collection pulse]
        (t2/update! :model/Pulse :id (u/the-id pulse) {:collection_position 1})
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                              {:collection_position nil})
        (is (= nil
               (t2/select-one-fn :collection_position :model/Pulse :id (u/the-id pulse))))))
    (testing "...we shouldn't be able to if we don't have permissions for the Collection"
      (pulse-test/with-pulse-in-collection! [_db _collection pulse]
        (mt/user-http-request :rasta :put 403 (str "pulse/" (u/the-id pulse))
                              {:collection_position 1})
        (is (= nil
               (t2/select-one-fn :collection_position :model/Pulse :id (u/the-id pulse))))
        (testing "shouldn't be able to unset (unpin) a Pulse"
          (t2/update! :model/Pulse :id (u/the-id pulse) {:collection_position 1})
          (mt/user-http-request :rasta :put 403 (str "pulse/" (u/the-id pulse))
                                {:collection_position nil})
          (is (= 1
                 (t2/select-one-fn :collection_position :model/Pulse :id (u/the-id pulse)))))))))

(deftest archive-test
  (testing "Can we archive a Pulse?"
    (pulse-test/with-pulse-in-collection! [_ collection pulse]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
      (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                            {:archived true})
      (is (true?
           (t2/select-one-fn :archived :model/Pulse :id (u/the-id pulse)))))))

(deftest unarchive-test
  (testing "Can we unarchive a Pulse?"
    (pulse-test/with-pulse-in-collection! [_ collection pulse]
      (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
      (t2/update! :model/Pulse :id (u/the-id pulse) {:archived true})
      (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                            {:archived false})
      (is (= false
             (t2/select-one-fn :archived :model/Pulse :id (u/the-id pulse))))))
  (testing "Does unarchiving a Pulse affect its Cards & Recipients? It shouldn't. This should behave as a PATCH-style endpoint!"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection            collection {}
                     :model/Pulse                 pulse {:collection_id (u/the-id collection)}
                     :model/PulseChannel          pc    {:pulse_id (u/the-id pulse)}
                     :model/PulseChannelRecipient pcr   {:pulse_channel_id (u/the-id pc) :user_id (mt/user->id :rasta)}
                     :model/Card                  _     {}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                              {:archived true})
        (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                              {:archived false})
        (is (t2/exists? :model/PulseChannel :id (u/the-id pc)))
        (is (t2/exists? :model/PulseChannelRecipient :id (u/the-id pcr)))))))

(deftest update-channels-no-op-test
  (testing "PUT /api/pulse/:id"
    (testing "If we PUT a Pulse with the same Channels, it should be a no-op"
      (mt/with-temp
        [:model/Pulse        {pulse-id :id} {}
         :model/PulseChannel pc             (assoc pulse-channel-email-default :pulse_id pulse-id)]
        (is (=? [(assoc pulse-channel-email-default :id (:id pc))]
                (:channels (mt/user-http-request :rasta :put 200 (str "pulse/" pulse-id)
                                                 {:channels [pc]}))))))))

(deftest update-channels-change-existing-channel-test
  (testing "PUT /api/pulse/:id"
    (testing "update the schedule of existing pulse channel"
      (mt/with-temp
        [:model/Pulse        {pulse-id :id} {}
         :model/PulseChannel pc             (assoc pulse-channel-email-default :pulse_id pulse-id)]
        (let [new-channel (assoc pulse-channel-email-default :id (:id pc) :schedule_type "daily" :schedule_hour 7)]
          (is (=? [new-channel]
                  (:channels (mt/user-http-request :rasta :put 200 (str "pulse/" pulse-id)
                                                   {:channels [new-channel]})))))))))

(deftest update-channels-add-new-channel-test
  (testing "PUT /api/pulse/:id"
    (testing "add a new pulse channel"
      (mt/with-temp
        [:model/Pulse        {pulse-id :id} {}
         :model/PulseChannel pc             (assoc pulse-channel-email-default :pulse_id pulse-id)]
        (is (=? [(assoc pulse-channel-email-default :id (:id pc))
                 pulse-channel-slack-test]
                (->> (mt/user-http-request :rasta :put 200 (str "pulse/" pulse-id)
                                           {:channels [pulse-channel-slack-test pc]})
                     :channels
                     (sort-by :channel_type))))))))

(deftest update-channels-add-multiple-channels-of-the-same-type-test
  (testing "PUT /api/pulse/:id"
    (testing "add multiple pulse channels of the same type and disable an existing channel"
      (mt/with-temp
        [:model/Channel      {chn-1 :id}    api.channel-test/default-test-channel
         :model/Channel      {chn-2 :id}    (assoc api.channel-test/default-test-channel :name "Test channel 2")
         :model/Pulse        {pulse-id :id} {}
         :model/PulseChannel pc-email       (assoc pulse-channel-email-default :pulse_id pulse-id)
         :model/PulseChannel pc-slack       (assoc pulse-channel-slack-test :pulse_id pulse-id)]
        (is (=? [(assoc pulse-channel-email-default :enabled false)
                 {:channel_type "http"
                  :channel_id   chn-1
                  :enabled      true
                  :schedule_type "hourly"}
                 {:channel_type "http"
                  :channel_id   chn-2
                  :enabled      true
                  :schedule_type "hourly"}
                 pulse-channel-slack-test]
                (->> (mt/user-http-request :rasta :put 200 (str "pulse/" pulse-id)
                                           {:channels [(assoc pc-email :enabled false)
                                                       pc-slack
                                                       {:channel_type "http"
                                                        :channel_id   chn-1
                                                        :enabled      true
                                                        :schedule_type "hourly"}
                                                       {:channel_type "http"
                                                        :channel_id   chn-2
                                                        :enabled      true
                                                        :schedule_type "hourly"}]})
                     :channels
                     (sort-by (juxt :channel_type :channel_id)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                   UPDATING PULSE COLLECTION POSITIONS                                          |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti ^:private move-pulse-test-action
  {:arglists '([action context & args])}
  (fn [action & _]
    action))

(defmethod move-pulse-test-action :move
  [_ context pulse & {:keys [collection position]}]
  (let [pulse    (get-in context [:pulse pulse])
        response (mt/user-http-request :rasta :put 200 (str "pulse/" (u/the-id pulse))
                                       (merge
                                        (when collection
                                          {:collection_id (u/the-id (get-in context [:collection collection]))})
                                        (when position
                                          {:collection_position position})))]
    (is (= nil
           (:errors response)))))

(defmethod move-pulse-test-action :insert-pulse
  [_ context collection & {:keys [position]}]
  (let [collection (get-in context [:collection collection])
        response   (mt/user-http-request :rasta :post 200 "pulse"
                                         (merge
                                          {:name          "x"
                                           :collection_id (u/the-id collection)
                                           :cards         [{:id                (u/the-id (get-in context [:card 1]))
                                                            :include_csv       false
                                                            :include_xls       false
                                                            :dashboard_card_id nil}]
                                           :channels      [daily-email-channel]
                                           :skip_if_empty false}
                                          (when position
                                            {:collection_position position})))]
    (is (= nil
           (:errors response)))))

(def ^:private move-test-definitions
  [{:message  "Check that we can update a Pulse's position in a Collection"
    :action   [:move :d :position 1]
    :expected {"d" 1
               "a" 2
               "b" 3
               "c" 4}}
   {:message  "Change the position of b to 4, will dec c and d"
    :action   [:move :b :position 4]
    :expected {"a" 1
               "c" 2
               "d" 3
               "b" 4}}
   {:message  "Change the position of d to 2, should inc b and c"
    :action   [:move :d :position 2]
    :expected {"a" 1
               "d" 2
               "b" 3
               "c" 4}}
   {:message  "Change the position of a to 4th, will decrement all existing items"
    :action   [:move :a :position 4]
    :expected {"b" 1
               "c" 2
               "d" 3
               "a" 4}}
   {:message  "Change the position of the d to the 1st, will increment all existing items"
    :action   [:move :d :position 1]
    :expected {"d" 1
               "a" 2
               "b" 3
               "c" 4}}
   {:message  (str "Check that no position change, but changing collections still triggers a fixup of both "
                   "collections Moving `c` from collection-1 to collection-2, `c` is now at position 3 in "
                   "collection 2")
    :action   [:move :c :collection 2]
    :expected [{"a" 1
                "b" 2
                "d" 3}
               {"e" 1
                "f" 2
                "c" 3
                "g" 4
                "h" 5}]}
   {:message  (str "Check that moving a pulse to another collection, with a changed position will fixup "
                   "both collections Moving `b` to collection 2, giving it a position of 1")
    :action   [:move :b :collection 2, :position 1]
    :expected [{"a" 1
                "c" 2
                "d" 3}
               {"b" 1
                "e" 2
                "f" 3
                "g" 4
                "h" 5}]}
   {:message "Add a new pulse at position 2, causing existing pulses to be incremented"
    :action [:insert-pulse 1 :position 2]
    :expected {"a" 1
               "x" 2
               "b" 3
               "c" 4
               "d" 5}}
   {:message  "Add a new pulse without a position, should leave existing positions unchanged"
    :action   [:insert-pulse 1]
    :expected {"x" nil
               "a" 1
               "b" 2
               "c" 3
               "d" 4}}])

(deftest move-pulse-test
  (testing "PUT /api/pulse/:id"
    (doseq [{:keys [message action expected]} move-test-definitions
            :let                              [expected (if (map? expected) [expected] expected)]]
      (testing (str "\n" message)
        (mt/with-model-cleanup [:model/Collection]
          (let [[collection-1 collection-2] (collection/create-collections! [{:name (mt/random-name)}
                                                                             {:name (mt/random-name)}])]
            (mt/with-temp [:model/Card card-1 {}]
              (api.card-test/with-ordered-items collection-1 [:model/Pulse a
                                                              :model/Pulse b
                                                              :model/Pulse c
                                                              :model/Pulse d]
                (api.card-test/with-ordered-items collection-2 [:model/Card      e
                                                                :model/Card      f
                                                                :model/Dashboard g
                                                                :model/Dashboard h]
                  (let [[action & args] action
                        context         {:pulse      {:a a, :b b, :c c, :d d, :e e, :f f, :g g, :h h}
                                         :collection {1 collection-1, 2 collection-2}
                                         :card       {1 card-1}}]
                    (testing (str "\n" (pr-str (cons action args)))
                      (apply move-pulse-test-action action context args)))
                  (testing "\nPositions after actions for"
                    (testing "Collection 1"
                      (is (= (first expected)
                             (api.card-test/get-name->collection-position :rasta (u/the-id collection-1)))))
                    (when (second expected)
                      (testing "Collection 2"
                        (is (= (second expected)
                               (api.card-test/get-name->collection-position :rasta (u/the-id collection-2))))))))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 GET /api/pulse                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- filter-pulse-results
  "Filters a list of pulse results based on a set of expected values for a given field."
  [results field expected]
  (filter
   (fn [pulse] ((set expected) (field pulse)))
   results))

(deftest list-test
  (testing "GET /api/pulse"
    ;; pulse-1 => created by non-admin
    ;; pulse-2 => created by admin
    ;; pulse-3 => created by admin; non-admin recipient
    (mt/with-temp [:model/Dashboard             {dashboard-id :id} {}
                   :model/Pulse                 {pulse-1-id :id :as pulse-1} {:name         "ABCDEF"
                                                                              :dashboard_id dashboard-id
                                                                              :creator_id   (mt/user->id :rasta)}
                   :model/Pulse                 {pulse-2-id :id :as pulse-2} {:name         "GHIJKL"
                                                                              :dashboard_id dashboard-id
                                                                              :creator_id   (mt/user->id :crowberto)}
                   :model/Pulse                 {pulse-3-id :id :as pulse-3} {:name         "MNOPQR"
                                                                              :dashboard_id dashboard-id
                                                                              :creator_id   (mt/user->id :crowberto)}
                   :model/PulseChannel          pc {:pulse_id pulse-3-id}
                   :model/PulseChannelRecipient _  {:pulse_channel_id (u/the-id pc)
                                                    :user_id          (mt/user->id :rasta)}]
      (with-pulses-in-writeable-collection! [pulse-1 pulse-2 pulse-3]
        (testing "admins can see all pulses"
          (let [results (-> (mt/user-http-request :crowberto :get 200 "pulse")
                            (filter-pulse-results :id #{pulse-1-id pulse-2-id pulse-3-id}))]
            (is (= 3 (count results)))
            (is (partial=
                 [(assoc (pulse-details pulse-1) :can_write true, :collection_id true)
                  (assoc (pulse-details pulse-2) :can_write true, :collection_id true)
                  (assoc (pulse-details pulse-3) :can_write true, :collection_id true)]
                 (map #(update % :collection_id boolean) results)))))
        (testing "non-admins only see pulses they created by default"
          (let [results (-> (mt/user-http-request :rasta :get 200 "pulse")
                            (filter-pulse-results :id #{pulse-1-id pulse-2-id pulse-3-id}))]
            (is (= 1 (count results)))
            (is (partial=
                 [(assoc (pulse-details pulse-1) :can_write true, :collection_id true)]
                 (map #(update % :collection_id boolean) results)))))
        (testing "when `creator_or_recipient=true`, all users only see pulses they created or are a recipient of"
          (let [expected-pulse-shape (fn [pulse] (-> pulse
                                                     pulse-details
                                                     (assoc :can_write true, :collection_id true)
                                                     (dissoc :cards)))]
            (let [results (-> (mt/user-http-request :crowberto :get 200 "pulse?creator_or_recipient=true")
                              (filter-pulse-results :id #{pulse-1-id pulse-2-id pulse-3-id}))]
              (is (= 2 (count results)))
              (is (partial=
                   [(expected-pulse-shape pulse-2) (expected-pulse-shape pulse-3)]
                   (map #(update % :collection_id boolean) results))))
            (let [results (-> (mt/user-http-request :rasta :get 200 "pulse?creator_or_recipient=true")
                              (filter-pulse-results :id #{pulse-1-id pulse-2-id pulse-3-id}))]
              (is (= 2 (count results)))
              (is (partial=
                   [(expected-pulse-shape pulse-1)
                    (assoc (expected-pulse-shape pulse-3) :can_write false)]
                   (map #(update % :collection_id boolean) results)))))))
      (with-pulses-in-nonreadable-collection! [pulse-3]
        (testing "when `creator_or_recipient=true`, cards and recipients are not included in results if the user
                 does not have collection perms"
          (let [result (-> (mt/user-http-request :rasta :get 200 "pulse?creator_or_recipient=true")
                           (filter-pulse-results :id #{pulse-3-id})
                           first)]
            (is (= [] (:cards result)))
            (is (nil? (get-in result [:channels 0 :recipients])))))))
    (testing "should not return alerts"
      (mt/with-temp [:model/Pulse pulse-1 {:name "ABCDEF"}
                     :model/Pulse pulse-2 {:name "GHIJKL"}
                     :model/Pulse pulse-3 {:name            "AAAAAA"
                                           :alert_condition "rows"}]
        (with-pulses-in-readable-collection! [pulse-1 pulse-2 pulse-3]
          (is (= [(assoc (pulse-details pulse-1) :can_write true, :collection_id true)
                  (assoc (pulse-details pulse-2) :can_write true, :collection_id true)]
                 (for [pulse (-> (mt/user-http-request :rasta :get 200 "pulse")
                                 (filter-pulse-results :name #{"ABCDEF" "GHIJKL" "AAAAAA"}))]
                   (update pulse :collection_id boolean)))))))
    (testing "by default, archived Pulses should be excluded"
      (mt/with-temp [:model/Pulse not-archived-pulse {:name "Not Archived"}
                     :model/Pulse archived-pulse     {:name "Archived" :archived true}]
        (with-pulses-in-readable-collection! [not-archived-pulse archived-pulse]
          (is (= #{"Not Archived"}
                 (set (map :name (-> (mt/user-http-request :rasta :get 200 "pulse")
                                     (filter-pulse-results :name #{"Not Archived" "Archived"})))))))))
    (testing "can we fetch archived Pulses?"
      (mt/with-temp [:model/Pulse not-archived-pulse {:name "Not Archived"}
                     :model/Pulse archived-pulse     {:name "Archived" :archived true}]
        (with-pulses-in-readable-collection! [not-archived-pulse archived-pulse]
          (is (= #{"Archived"}
                 (set (map :name (-> (mt/user-http-request :rasta :get 200 "pulse?archived=true")
                                     (filter-pulse-results :name #{"Not Archived" "Archived"})))))))))
    (testing "excludes dashboard subscriptions associated with archived dashboards"
      (mt/with-temp [:model/Dashboard {dashboard-id :id} {:archived true}
                     :model/Pulse     {pulse-id :id} {:dashboard_id dashboard-id}]
        (is (= [] (-> (mt/user-http-request :rasta :get 200 "pulse")
                      (filter-pulse-results :id #{pulse-id}))))))))

(defn- insert-subscriptions!
  "Insert `n` subscriptions of the Dashboard `dashboard-id` created by `creator-id`, each with a Card and a channel
  that has `recipient-id` as a recipient when given, and return their ids."
  [n creator-id dashboard-id card-id & [recipient-id]]
  (let [ids (t2/insert-returning-pks! :model/Pulse
                                      (for [_ (range n)]
                                        (merge (mt/with-temp-defaults :model/Pulse)
                                               {:creator_id   creator-id
                                                :dashboard_id dashboard-id})))]
    (t2/insert! :model/PulseCard (map-indexed (fn [i id] (merge (mt/with-temp-defaults :model/PulseCard)
                                                                {:pulse_id id :card_id card-id :position i}))
                                              ids))
    (let [channel-ids (t2/insert-returning-pks! :model/PulseChannel
                                                (map #(merge (mt/with-temp-defaults :model/PulseChannel) {:pulse_id %}) ids))]
      (when recipient-id
        (t2/insert! :model/PulseChannelRecipient (map (fn [channel-id] {:pulse_channel_id channel-id :user_id recipient-id})
                                                      channel-ids))))
    ids))

(deftest list-statement-count-test
  (testing "GET /api/pulse runs as many statements for 10 subscriptions as for 40, and lists what the user can write"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Dashboard  {dashboard-id :id} {:collection_id collection-id}
                       :model/Card       {card-id :id} {:collection_id collection-id}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (let [others   (insert-subscriptions! 3 (mt/user->id :crowberto) dashboard-id card-id)
                list-ids #(set (map :id (mt/user-http-request :rasta :get 200 "pulse")))
                count-of (fn [n]
                           (let [own (insert-subscriptions! n (mt/user->id :rasta) dashboard-id card-id)]
                             (list-ids)
                             {:own   own
                              :count (events.tu/real-statement-count! list-ids)}))
                small    (count-of 10)
                large    (count-of 40)]
            (is (= (:count small) (:count large)))
            (let [listed (list-ids)]
              (is (every? listed (concat (:own small) (:own large))))
              (is (not-any? listed others)))))))))

(deftest list-as-recipient-statement-count-test
  (testing "GET /api/pulse?creator_or_recipient=true runs as many statements for 10 subscriptions as for 40, and strips
            the cards and recipients of those in a Collection the user cannot read"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Collection {readable-id :id} {}
                       :model/Collection {hidden-id :id} {}
                       :model/Dashboard  {readable-dashboard-id :id} {:collection_id readable-id}
                       :model/Dashboard  {hidden-dashboard-id :id} {:collection_id hidden-id}
                       :model/Card       {card-id :id} {:collection_id readable-id}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) readable-id)
          (let [rasta-id (mt/user->id :rasta)
                list!    #(mt/user-http-request :rasta :get 200 "pulse?creator_or_recipient=true")
                count-of (fn [n]
                           (let [readable (insert-subscriptions! n (mt/user->id :crowberto) readable-dashboard-id card-id rasta-id)
                                 hidden   (insert-subscriptions! n (mt/user->id :crowberto) hidden-dashboard-id card-id rasta-id)]
                             (list!)
                             {:readable readable
                              :hidden   hidden
                              :count    (events.tu/real-statement-count! list!)}))
                small    (count-of 10)
                large    (count-of 40)
                by-id    (m/index-by :id (list!))]
            (is (= (:count small) (:count large)))
            (doseq [id (concat (:readable small) (:readable large))]
              (is (seq (get-in by-id [id :cards]))))
            (doseq [id (concat (:hidden small) (:hidden large))]
              (is (= [] (get-in by-id [id :cards])))
              (is (nil? (get-in by-id [id :channels 0 :recipients]))))))))))

(deftest get-pulse-test
  (testing "GET /api/pulse/:id"
    (mt/with-temp [:model/Pulse pulse]
      (with-pulses-in-readable-collection! [pulse]
        (is (= (assoc (pulse-details pulse)
                      :can_write     true
                      :collection_id true)
               (-> (mt/user-http-request :rasta :get 200 (str "pulse/" (u/the-id pulse)))
                   (update :collection_id boolean))))))
    (testing "cannot normally fetch a pulse without collection permissions"
      (mt/with-temp [:model/Pulse pulse {:creator_id (mt/user->id :crowberto)}]
        (with-pulses-in-nonreadable-collection! [pulse]
          (mt/user-http-request :rasta :get 403 (str "pulse/" (u/the-id pulse))))))
    (testing "can fetch a pulse without collection permissions if you are the creator or a recipient"
      (mt/with-temp [:model/Pulse pulse {:creator_id (mt/user->id :rasta)}]
        (with-pulses-in-nonreadable-collection! [pulse]
          (mt/user-http-request :rasta :get 200 (str "pulse/" (u/the-id pulse)))))
      (mt/with-temp [:model/Pulse                 pulse {:creator_id (mt/user->id :crowberto)}
                     :model/PulseChannel          pc    {:pulse_id (u/the-id pulse)}
                     :model/PulseChannelRecipient _     {:pulse_channel_id (u/the-id pc)
                                                         :user_id          (mt/user->id :rasta)}]
        (with-pulses-in-nonreadable-collection! [pulse]
          (mt/user-http-request :rasta :get 200 (str "pulse/" (u/the-id pulse))))))))

(deftest send-test-pulse-delivery-failure-test
  (testing "POST /api/pulse/test answers 502 when the channel does not deliver (GDGT-3144)"
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Daily Sad Toucans"}
                   :model/Card      card              {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
        (with-redefs [channel/send! (fn [& _] (throw (ex-info "SMTP is down" {})))]
          (let [response (mt/user-http-request :crowberto :post 502 "pulse/test"
                                               {:name         (mt/random-name)
                                                :dashboard_id dashboard-id
                                                :cards        [{:id                (:id card)
                                                                :include_csv       false
                                                                :include_xls       false
                                                                :dashboard_card_id nil}]
                                                :channels     [{:enabled       true
                                                                :channel_type  "email"
                                                                :schedule_type "daily"
                                                                :schedule_hour 12
                                                                :schedule_day  nil
                                                                :recipients    [(mt/fetch-user :rasta)]}]})]
            (is (=? {:message         "Failed to deliver to channel/email"
                     :error-code      "notification/delivery-failed"
                     :failed-handlers [{:channel_type "channel/email"}]} response))
            (is (not-any? :message (:failed-handlers response)))))))))

(deftest send-test-pulse-test
  ;; see [[metabase-enterprise.advanced-config.api.pulse-test/test-pulse-endpoint-should-respect-email-domain-allow-list-test]]
  ;; for additional EE-specific tests
  (testing "POST /api/pulse/test"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/dataset sad-toucan-incidents
          (mt/with-temp [:model/Collection collection {}
                         :model/Dashboard {dashboard-id :id} {:name       "Daily Sad Toucans"
                                                              :collection_id (:id collection)
                                                              :parameters [{:name    "X"
                                                                            :slug    "x"
                                                                            :id      "__X__"
                                                                            :type    "category"
                                                                            :default 3}]}
                         :model/Card       card  {:dataset_query (mt/mbql-query incidents {:aggregation [[:count]]})}]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (api.card-test/with-cards-in-readable-collection! [card]
              (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                       (is (= {:ok true}
                                              (mt/user-http-request :rasta :post 200 "pulse/test"
                                                                    {:name          (mt/random-name)
                                                                     :dashboard_id  dashboard-id
                                                                     :cards         [{:id                (:id card)
                                                                                      :include_csv       false
                                                                                      :include_xls       false
                                                                                      :dashboard_card_id nil}]
                                                                     :channels      [{:enabled       true
                                                                                      :channel_type  "email"
                                                                                      :schedule_type "daily"
                                                                                      :schedule_hour 12
                                                                                      :schedule_day  nil
                                                                                      :recipients    [(mt/fetch-user :rasta)]}]
                                                                     :skip_if_empty false}))))]
                (is (= {:message [{"Daily Sad Toucans" true}
                                  pulse.test-util/png-attachment]
                        :message-type :attachments,
                        :recipients #{"rasta@metabase.com"}
                        :subject "Daily Sad Toucans"
                        :recipient-type nil}
                       (mt/summarize-multipart-single-email (-> channel-messages :channel/email first) #"Daily Sad Toucans")))))))))))

(deftest send-test-pulse-custom-subject-test
  (testing "POST /api/pulse/test sends the email with the channel's custom subject (#63305)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/with-temp [:model/Collection collection {}
                       :model/Dashboard  {dashboard-id :id} {:name "Daily Sad Toucans"
                                                             :collection_id (:id collection)}
                       :model/Card       card {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
          (api.card-test/with-cards-in-readable-collection! [card]
            (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                     (mt/user-http-request :rasta :post 200 "pulse/test"
                                                           {:name         (mt/random-name)
                                                            :dashboard_id dashboard-id
                                                            :cards        [{:id                (:id card)
                                                                            :include_csv       false
                                                                            :include_xls       false
                                                                            :dashboard_card_id nil}]
                                                            :channels     [(assoc daily-email-channel
                                                                                  :details    {:subject "Sad Toucans, Account A"}
                                                                                  :recipients [(mt/fetch-user :rasta)])]}))]
              (is (= "Sad Toucans, Account A"
                     (-> channel-messages :channel/email first :subject))))))))))

(deftest send-test-pulse-to-non-user-test
  (testing "a test email omits the unsubscribe link even when the request names another user's subscription"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/dataset sad-toucan-incidents
          (mt/with-temp [:model/Collection collection {}
                         :model/Dashboard {dashboard-id :id} {:name       "Unsaved Subscription Test"
                                                              :collection_id (:id collection)
                                                              :parameters [{:name    "X"
                                                                            :slug    "x"
                                                                            :id      "__X__"
                                                                            :type    "category"
                                                                            :default 3}]}
                         :model/Card       card  {:dataset_query (mt/mbql-query incidents {:aggregation [[:count]]})}
                         :model/Pulse      {pulse-id :id} {:creator_id (mt/user->id :crowberto)
                                                           :dashboard_id dashboard-id}]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
            (api.card-test/with-cards-in-readable-collection! [card]
              (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                       (is (= {:ok true}
                                              (mt/user-http-request :rasta :post 200 "pulse/test"
                                                                    {:id            pulse-id
                                                                     :name          (mt/random-name)
                                                                     :dashboard_id  dashboard-id
                                                                     :cards         [{:id                (:id card)
                                                                                      :include_csv       false
                                                                                      :include_xls       false
                                                                                      :dashboard_card_id nil}]
                                                                     :channels      [{:enabled       true
                                                                                      :channel_type  "email"
                                                                                      :schedule_type "daily"
                                                                                      :schedule_hour 12
                                                                                      :schedule_day  nil
                                                                                      :recipients    [{:email "nonuser@metabase.com"}]}]
                                                                     :skip_if_empty false}))))]
                (is (= {:message [{"Unsaved Subscription Test" true, "Unsubscribe" false}
                                  pulse.test-util/png-attachment]
                        :message-type :attachments,
                        :recipients #{"nonuser@metabase.com"}
                        :subject "Unsaved Subscription Test"
                        :recipient-type nil}
                       (mt/summarize-multipart-single-email (-> channel-messages :channel/email first) #"Unsaved Subscription Test" #"Unsubscribe")))))))))))

(deftest send-test-pulse-requires-dashboard-read-access-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Dashboard {dashboard-id :id} {:name "Confidential dashboard"}
                   :model/Card       card             {:dataset_query (lib/query (mt/metadata-provider)
                                                                                 (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
      (api.card-test/with-cards-in-readable-collection! [card]
        (is (empty?
             (pulse.test-util/with-captured-channel-send-messages!
               (mt/user-http-request :rasta :post 403 "pulse/test"
                                     {:name         "Preview"
                                      :dashboard_id dashboard-id
                                      :cards        [{:id                (:id card)
                                                      :include_csv       false
                                                      :include_xls       false
                                                      :dashboard_card_id nil}]
                                      :channels     [daily-email-channel]}))))))))

(deftest send-test-alert-with-http-channel-test
  (testing "POST /api/pulse/test send test alert to a http channel"
    (notification.tu/with-send-notification-sync
      (mt/with-temp-env-var-value! [mb-http-channel-allowed-networks "allow-all"]
        (let [requests (atom [])
              endpoint (channel.http-test/make-route
                        :post "/test"
                        (fn [req]
                          (swap! requests conj req)
                          {:status 200
                           :body   "ok"}))]
          (channel.http-test/with-server [url [endpoint]]
            (mt/with-temp
              [:model/Card    card    {:dataset_query (mt/mbql-query orders {:aggregation [[:count]]})}
               :model/Channel channel {:type    :channel/http
                                       :details {:url         (str url "/test")
                                                 :auth-method :none}}]
              (mt/user-http-request :rasta :post 200 "pulse/test"
                                    {:name            (mt/random-name)
                                     :cards           [{:id                (:id card)
                                                        :include_csv       false
                                                        :include_xls       false
                                                        :dashboard_card_id nil}]
                                     :channels        [{:enabled       true
                                                        :channel_type  "http"
                                                        :channel_id    (:id channel)
                                                        :schedule_type "daily"
                                                        :schedule_hour 12
                                                        :schedule_day  nil
                                                        :recipients    []}]
                                     :alert_condition "rows"})
              (is (=? {:body {:alert_creator_id   (mt/user->id :rasta)
                              :alert_creator_name "Rasta Toucan"
                              :alert_id           nil
                              :data               {:question_id   (:id card)
                                                   :question_name (mt/malli=? string?)
                                                   :question_url  (mt/malli=? string?)
                                                   :raw_data      {:cols ["count"], :rows [[18760]]},
                                                   :type          "question"
                                                   :visualization (mt/malli=? [:fn #(str/starts-with? % "data:image/png;base64,")])}
                              :type               "alert"}}
                      (first @requests))))))))))

(deftest send-test-pulse-validate-emails-test
  (testing (str "POST /api/pulse/test should call " `pulse-channel/validate-email-domains)
    (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues)}]
      (mt/with-dynamic-fn-redefs [pulse-channel/validate-email-domains (fn [& _]
                                                                         (throw (ex-info "Nope!" {:status-code 403})))]
        ;; make sure we validate raw emails whether they're part of `:details` or part of `:recipients` -- we
        ;; technically allow either right now
        (doseq [channel [{:details {:emails ["test@metabase.com"]}}
                         {:recipients [{:email "test@metabase.com"}]
                          :details    {}}]
                :let    [pulse-name   (mt/random-name)
                         request-body {:name          pulse-name
                                       :cards         [{:id                (u/the-id card)
                                                        :include_csv       false
                                                        :include_xls       false
                                                        :dashboard_card_id nil}]
                                       :channels      [(assoc channel
                                                              :enabled       true
                                                              :channel_type  "email"
                                                              :schedule_type "daily"
                                                              :schedule_hour 12
                                                              :schedule_day  nil)]
                                       :skip_if_empty false}]]
          (testing (format "\nchannel =\n%s" (u/pprint-to-str channel))
            (mt/with-fake-inbox
              (is (= "Nope!"
                     (mt/user-http-request :rasta :post 403 "pulse/test" request-body)))
              (is (not (contains? (set (keys (mt/regex-email-bodies (re-pattern pulse-name))))
                                  "test@metabase.com"))))))))))

(deftest send-test-pulse-native-query-default-parameters-test
  (testing "POST /api/pulse/test should work with a native query with default parameters"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query {:database (mt/id)
                                                              :type     :native
                                                              :native   {:query         "SELECT {{x}}"
                                                                         :template-tags {"x" {:id           "abc"
                                                                                              :name         "x"
                                                                                              :display-name "X"
                                                                                              :type         :number
                                                                                              :required     true}}}}}
                   :model/Dashboard {dashboard-id :id} {:name       "Daily Sad Toucans"
                                                        :parameters [{:name    "X"
                                                                      :slug    "x"
                                                                      :id      "__X__"
                                                                      :type    "category"
                                                                      :default 3}]}
                   :model/DashboardCard _ {:card_id            card-id
                                           :dashboard_id       dashboard-id
                                           :parameter_mappings [{:parameter_id "__X__"
                                                                 :card_id      card-id
                                                                 :target       [:variable [:template-tag "x"]]}]}]
      (mt/with-fake-inbox
        (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                 (is (= {:ok true}
                                        (mt/user-http-request :rasta :post 200 "pulse/test"
                                                              {:name          (mt/random-name)
                                                               :dashboard_id  dashboard-id
                                                               :cards         [{:id                card-id
                                                                                :include_csv       false
                                                                                :include_xls       false
                                                                                :dashboard_card_id nil}]
                                                               :channels      [{:enabled       true
                                                                                :channel_type  "email"
                                                                                :schedule_type "daily"
                                                                                :schedule_hour 12
                                                                                :schedule_day  nil
                                                                                :recipients    [(mt/fetch-user :rasta)]}]
                                                               :skip_if_empty false}))))]
          (is (= {:message [{"Daily Sad Toucans" true}
                            pulse.test-util/png-attachment]
                  :message-type :attachments,
                  :recipients #{"rasta@metabase.com"}
                  :subject "Daily Sad Toucans"
                  :recipient-type nil}
                 (mt/summarize-multipart-single-email (-> channel-messages :channel/email first) #"Daily Sad Toucans"))))))))

(deftest array-query-can-be-emailed-test
  (mt/test-drivers (mt/normal-drivers-with-feature :test/arrays)
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/native-query {:query (tx/native-array-query driver/*driver*)})}
                   :model/Dashboard {dashboard-id :id} {:name "Venues by Category"}
                   :model/DashboardCard _ {:card_id      card-id
                                           :dashboard_id dashboard-id}]
      (mt/with-fake-inbox
        (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                 (is (= {:ok true}
                                        (mt/user-http-request :rasta :post 200 "pulse/test"
                                                              {:name          (mt/random-name)
                                                               :dashboard_id  dashboard-id
                                                               :cards         [{:id                card-id
                                                                                :include_csv       false
                                                                                :include_xls       false}]
                                                               :channels      [{:channel_type  "email"
                                                                                :recipients    [(mt/fetch-user :rasta)]}]}))))]
          (is (= {:message [{"Venues by Category" true}
                            pulse.test-util/png-attachment]
                  :message-type :attachments,
                  :recipients #{"rasta@metabase.com"}
                  :subject "Venues by Category"
                  :recipient-type nil}
                 (mt/summarize-multipart-single-email (-> channel-messages :channel/email first) #"Venues by Category"))))))))

(deftest ^:parallel pulse-card-query-results-test
  (testing "viz-settings saved in the DB for a Card should be loaded"
    (is (some? (get-in (qp/process-query
                        (qp/userland-query
                         {:database (mt/id)
                          :type     :query
                          :query    {:source-table (mt/id :venues)
                                     :limit        1}
                          :middleware {:process-viz-settings? true
                                       :js-int-to-string?     false}}
                         {:executed-by (mt/user->id :rasta)
                          :context     :pulse
                          :card-id     1}))
                       [:data :viz-settings])))))

(deftest form-input-test
  (testing "GET /api/pulse/form_input"
    (mt/with-temporary-setting-values
      [channel.settings/slack-app-token "test-token"]
      (mt/with-temp [:model/Channel _ {:type :channel/http :details {:url "https://metabasetest.com" :auth-method "none"}}]
        (is (= {:channels {:email {:allows_recipients true
                                   :configured        false
                                   :name              "Email"
                                   :recipients        ["user" "email"]
                                   :schedules         ["hourly" "daily" "weekly" "monthly"]
                                   :type              "email"}
                           :http  {:allows_recipients false
                                   :configured        true
                                   :name              "Webhook"
                                   :schedules         ["hourly" "daily" "weekly" "monthly"]
                                   :type              "http"}
                           :slack {:allows_recipients false
                                   :configured        true
                                   :fields            [{:displayName "Post to"
                                                        :name        "channel"
                                                        :options     []
                                                        :required    true
                                                        :type        "select"}]
                                   :name             "Slack"
                                   :schedules        ["hourly" "daily" "weekly" "monthly"]
                                   :type             "slack"}}}
               (mt/user-http-request :rasta :get 200 "pulse/form_input")))))))

(deftest form-input-slack-test
  (testing "GET /api/pulse/form_input"
    (testing "Check that Slack channels come back when configured"
      (mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated
                                         (t/zoned-date-time)
                                         channel.settings/slack-app-token "test-token"
                                         channel.settings/slack-cached-channels-and-usernames
                                         {:channels [{:type "channel"
                                                      :name "foo"
                                                      :display-name "#foo"
                                                      :id "CAAS3DD9XND"}
                                                     {:type "channel"
                                                      :name "general"
                                                      :display-name "#general"
                                                      :id "C3MJRZ9EUVA"}
                                                     {:type "user"
                                                      :name "user1"
                                                      :id "U1DYU9W3WZ2"
                                                      :display-name "@user1"}]}]
        (is (= [{:name "channel", :type "select", :displayName "Post to",
                 :options [{:displayName "#foo"     :id "CAAS3DD9XND"}
                           {:displayName "#general" :id "C3MJRZ9EUVA"}
                           {:displayName "@user1"   :id "U1DYU9W3WZ2"}], :required true}]
               (-> (mt/user-http-request :rasta :get 200 "pulse/form_input")
                   (get-in [:channels :slack :fields]))))))
    (testing "Duplicate Slack channel display names are deduplicated"
      (mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated
                                         (t/zoned-date-time)
                                         channel.settings/slack-app-token "test-token"
                                         channel.settings/slack-cached-channels-and-usernames
                                         {:channels [{:type "channel"
                                                      :name "channel"
                                                      :display-name "#channel"
                                                      :id "C001"}
                                                     {:type "channel"
                                                      :name "channel"
                                                      :display-name "#channel"
                                                      :id "C002"}
                                                     {:type "channel"
                                                      :name "general"
                                                      :display-name "#general"
                                                      :id "C003"}]}]
        (is (= [{:displayName "#channel" :id "C001"}
                {:displayName "#general" :id "C003"}]
               (-> (mt/user-http-request :rasta :get 200 "pulse/form_input")
                   (get-in [:channels :slack :fields])
                   first
                   :options)))
        (is (apply distinct?
                   (map :displayName
                        (-> (mt/user-http-request :rasta :get 200 "pulse/form_input")
                            (get-in [:channels :slack :fields])
                            first
                            :options))))))
    (testing "Duplicate Slack channel IDs are deduplicated, keeping the first entry"
      (mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated
                                         (t/zoned-date-time)
                                         channel.settings/slack-app-token "test-token"
                                         channel.settings/slack-cached-channels-and-usernames
                                         {:channels [{:type "channel"
                                                      :name "old-name"
                                                      :display-name "#old-name"
                                                      :id "C001"}
                                                     {:type "channel"
                                                      :name "new-name"
                                                      :display-name "#new-name"
                                                      :id "C001"}
                                                     {:type "channel"
                                                      :name "general"
                                                      :display-name "#general"
                                                      :id "C003"}]}]
        (is (= [{:displayName "#old-name" :id "C001"}
                {:displayName "#general"  :id "C003"}]
               (-> (mt/user-http-request :rasta :get 200 "pulse/form_input")
                   (get-in [:channels :slack :fields])
                   first
                   :options)))))
    (testing "When slack is not configured, `form_input` returns no channels"
      (mt/with-temporary-setting-values [channel.settings/slack-app-token nil]
        (is (empty?
             (-> (mt/user-http-request :rasta :get 200 "pulse/form_input")
                 (get-in [:channels :slack :fields])
                 (first)
                 (:options))))))))

(deftest delete-subscription-test
  (testing "DELETE /api/pulse/:id/subscription"
    (mt/with-temp [:model/Pulse        {pulse-id :id}   {:name "Lodi Dodi" :creator_id (mt/user->id :crowberto)}
                   :model/PulseChannel {channel-id :id} {:pulse_id      pulse-id
                                                         :channel_type  "email"
                                                         :schedule_type "daily"
                                                         :details       {:emails ["user@example.com"]}}]
      (testing "Should be able to delete your own subscription"
        (mt/with-temp [:model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}]
          (is (= nil
                 (mt/user-http-request :rasta :delete 204 (str "pulse/" pulse-id "/subscription"))))))
      (testing "Users can't delete someone else's pulse subscription"
        (mt/with-temp [:model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}]
          (is (= "Not found."
                 (mt/user-http-request :lucky :delete 404 (str "pulse/" pulse-id "/subscription")))))))))

(deftest unsubscribe-without-collection-perms-test
  (testing "A recipient without collection perms can still list and unsubscribe from a subscription (#22473)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Dashboard    {dashboard-id :id} {}
                     :model/Pulse        {pulse-id :id} {:creator_id (mt/user->id :crowberto) :dashboard_id dashboard-id}
                     :model/PulseChannel {channel-id :id} {:pulse_id pulse-id :channel_type "email" :schedule_type "daily"}
                     :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}]
        (with-pulses-in-nonreadable-collection! [pulse-id]
          (is (some #(= pulse-id (:id %)) (mt/user-http-request :rasta :get 200 "pulse?creator_or_recipient=true")))
          (is (nil? (mt/user-http-request :rasta :delete 204 (str "pulse/" pulse-id "/subscription")))))))))

(deftest pulse-slack-channel-persists-channel-id-test
  (testing "PUT /api/pulse persists the immutable Slack channel_id alongside the channel display name (#...)"
    (mt/with-temp [:model/Pulse pulse {}
                   :model/Card  card  {}]
      (with-pulses-in-writeable-collection! [pulse]
        (api.card-test/with-cards-in-readable-collection! [card]
          (let [response (mt/user-http-request :rasta :put 200 (format "pulse/%d" (u/the-id pulse))
                                               {:name          "Slack Pulse"
                                                :cards         [{:id (u/the-id card) :include_csv false :include_xls false :dashboard_card_id nil}]
                                                :channels      [{:enabled       true
                                                                 :channel_type  "slack"
                                                                 :schedule_type "hourly"
                                                                 :recipients    []
                                                                 :details       {:channels "#work" :channel_id "C001"}}]})]
            (is (= {:channels "#work" :channel_id "C001"}
                   (-> response :channels first :details)))))))))

;; Subscription parameter overrides are an EE feature: the OSS `the-parameters` fallback ignores the
;; request's parameters and uses the dashboard defaults, so this can only pass with EE on the classpath.
;; The EE app-db jobs run this same file with EE available and cover the override behavior.
(deftest send-test-pulse-native-query-non-default-parameters-test
  (mt/when-ee-evailable
   (testing "POST /api/pulse/test uses the request's explicit parameter override, not the dashboard's persisted default (#18669)"
     (mt/with-premium-features #{:dashboard-subscription-filters}
       (let [mp    (mt/metadata-provider)
             query (lib/native-query mp "SELECT {{p}} AS val, 1 AS n")
             p-tag (m/find-first #(= (:name %) "p") (lib/template-tags query))
             query (lib/with-template-tags query {"p" (assoc p-tag :required true)})]
         (mt/with-temp [:model/Card {card-id :id} {:dataset_query query
                                                   :display "table"}
                        :model/Dashboard {dashboard-id :id} {:name       "Overridable Pulse"
                                                             :parameters [{:name    "P"
                                                                           :slug    "p"
                                                                           :id      "__P__"
                                                                           :type    "category"
                                                                           :default "default-val"}]}
                        :model/DashboardCard _ {:card_id            card-id
                                                :dashboard_id       dashboard-id
                                                :parameter_mappings [{:parameter_id "__P__"
                                                                      :card_id      card-id
                                                                      :target       [:variable [:template-tag "p"]]}]}]
           (mt/with-fake-inbox
             (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                      (is (= {:ok true}
                                             (mt/user-http-request :rasta :post 200 "pulse/test"
                                                                   {:name          (mt/random-name)
                                                                    :dashboard_id  dashboard-id
                                                                    :parameters    [{:id "__P__" :value "override-val"}]
                                                                    :cards         [{:id                card-id
                                                                                     :include_csv       false
                                                                                     :include_xls       false
                                                                                     :dashboard_card_id nil}]
                                                                    :channels      [{:enabled       true
                                                                                     :channel_type  "email"
                                                                                     :schedule_type "daily"
                                                                                     :schedule_hour 12
                                                                                     :schedule_day  nil
                                                                                     :recipients    [(mt/fetch-user :rasta)]}]
                                                                    :skip_if_empty false}))))
                   content (-> channel-messages :channel/email first :message first :content)]
               (is (=? {:channel/email [{:message [{:content string?}
                                                   {:content java.net.URL}]}]}
                       channel-messages)
                   "Pro tip: if channel-messages is empty check and make sure you've built static viz with `bun run build-static-viz`")
               (is (str/includes? content "override-val"))
               (is (not (str/includes? content "default-val")))))))))))

(deftest archive-pulse-after-dashboard-collection-move-test
  (testing "PUT /api/pulse/:id {archived: true} succeeds even after the pulse's dashboard moved to another collection (#17658)"
    (mt/with-temp [:model/Collection coll {}
                   :model/Dashboard  {dash-id :id} {}
                   :model/Pulse      {pulse-id :id} {:dashboard_id dash-id}]
      (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:collection_id (:id coll)})
      (is (true? (:archived (mt/user-http-request :crowberto :put 200 (str "pulse/" pulse-id) {:archived true})))))))

(deftest update-pulse-with-perm-checks!-validates-cards-test
  (testing "I3: a non-coercible :cards ref is a clean 400, not a 500. `update-pulse-with-perm-checks!` is
            called directly (e.g. from the agent API), not only through the PUT endpoint whose schema coerces
            :cards, so a bad ref must be rejected with a :status-code before check-card-read-permissions'
            (assert (integer? card-id)) / u/the-id can throw a status-less error that surfaces as a 500."
    (mt/with-current-user (mt/user->id :crowberto)
      (doseq [bad [["not-a-card-ref"] [{:not "a card"}] [42.5]]]
        (let [ex (try (pulse.api/update-pulse-with-perm-checks! Integer/MAX_VALUE {:cards bad})
                      nil
                      (catch clojure.lang.ExceptionInfo e e)
                      (catch Throwable e e))]
          (is (instance? clojure.lang.ExceptionInfo ex)
              (str "expected an ExceptionInfo (status-carrying), got " (some-> ex type) " for " (pr-str bad)))
          (is (= 400 (:status-code (ex-data ex)))
              (str "expected a 400 for a bad :cards ref " (pr-str bad))))))))

(def ^:private update-attempts
  "What a user tries when updating a pulse: a name for the attempt and the request body, built from the ids of the
  fixture."
  [[:rename           (fn [_] {:name "Renamed"})]
   [:archive          (fn [_] {:archived true})]
   [:add-recipient    (fn [{:keys [recipient-id new-recipient-id]}]
                        {:channels [{:enabled       true
                                     :channel_type  "email"
                                     :schedule_type "daily"
                                     :schedule_hour 8
                                     :recipients    [{:id recipient-id} {:id new-recipient-id}]}]})]
   [:remove-recipient (fn [_]
                        {:channels [{:enabled       true
                                     :channel_type  "email"
                                     :schedule_type "daily"
                                     :schedule_hour 8
                                     :recipients    []}]})]
   [:readable-card    (fn [{:keys [readable-card-id]}]
                        {:cards [{:id readable-card-id :include_csv false :include_xls false :dashboard_card_id nil}]})]
   [:unreadable-card  (fn [{:keys [unreadable-card-id]}]
                        {:cards [{:id unreadable-card-id :include_csv false :include_xls false :dashboard_card_id nil}]})]
   [:move-writable    (fn [{:keys [writable-collection-id]}]
                        {:collection_id writable-collection-id})]
   [:move-read-only   (fn [{:keys [read-only-collection-id]}]
                        {:collection_id read-only-collection-id})]])

(defn- do-with-update-fixture!
  "Call `(f ids)` with a pulse created by rasta in a collection All Users can write, one recipient, and the other
  collections and cards the attempts of [[update-attempts]] refer to."
  [f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/User       {other-id :id other-email :email} {}
                   :model/User       {new-recipient-id :id}       {}
                   :model/Collection {collection-id :id}          {}
                   :model/Collection {writable-collection-id :id} {}
                   :model/Collection {read-only-collection-id :id} {}
                   :model/Collection {hidden-collection-id :id}   {}
                   :model/Card       {readable-card-id :id}       {:collection_id collection-id}
                   :model/Card       {unreadable-card-id :id}     {:collection_id hidden-collection-id}
                   :model/Pulse      {pulse-id :id}               {:creator_id (mt/user->id :rasta)
                                                                   :collection_id collection-id
                                                                   :name "Original"}
                   :model/PulseChannel {channel-id :id}           {:pulse_id pulse-id
                                                                   :channel_type "email"
                                                                   :schedule_type "daily"
                                                                   :schedule_hour 8}
                   :model/PulseChannelRecipient _                 {:pulse_channel_id channel-id
                                                                   :user_id (mt/user->id :lucky)}]
      (auth-identity/set-password! other-id "p@ssw0rd-Test-1234")
      (doseq [id [collection-id writable-collection-id]]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) id))
      (perms/grant-collection-read-permissions! (perms-group/all-users) read-only-collection-id)
      (f {:pulse-id                pulse-id
          :recipient-id            (mt/user->id :lucky)
          :new-recipient-id        new-recipient-id
          :credentials             {:admin     (mt/user->credentials :crowberto)
                                    :creator   (mt/user->credentials :rasta)
                                    :recipient (mt/user->credentials :lucky)
                                    :other     {:username other-email :password "p@ssw0rd-Test-1234"}}
          :readable-card-id        readable-card-id
          :unreadable-card-id      unreadable-card-id
          :writable-collection-id  writable-collection-id
          :read-only-collection-id read-only-collection-id}))))

(deftest update-pulse-by-user-and-change-test
  (testing "PUT /api/pulse/:id: who may change what"
    (doseq [[user expected] {:admin     {:rename           200
                                         :archive          200
                                         :add-recipient    200
                                         :remove-recipient 200
                                         :readable-card    200
                                         :unreadable-card  200
                                         :move-writable    200
                                         :move-read-only   200}
                             :creator   {:rename           200
                                         :archive          200
                                         :add-recipient    200
                                         :remove-recipient 200
                                         :readable-card    200
                                         :unreadable-card  403
                                         :move-writable    200
                                         :move-read-only   403}
                             :recipient {:rename           403
                                         :archive          403
                                         :add-recipient    403
                                         :remove-recipient 403
                                         :readable-card    403
                                         :unreadable-card  403
                                         :move-writable    403
                                         :move-read-only   403}
                             :other     {:rename           403
                                         :archive          403
                                         :add-recipient    403
                                         :remove-recipient 403
                                         :readable-card    403
                                         :unreadable-card  403
                                         :move-writable    403
                                         :move-read-only   403}}
            [attempt body-fn] update-attempts]
      (testing (str (name user) " " (name attempt))
        (do-with-update-fixture!
         (fn [{:keys [pulse-id credentials] :as ids}]
           (mt/client (get credentials user) :put (get expected attempt) (str "pulse/" pulse-id)
                      (body-fn ids))))))))

(deftest update-pulse-recipients-without-subscription-permission-test
  (mt/when-ee-evailable
   (testing "PUT /api/pulse/:id: a user with the monitoring permission but not the subscription one"
     (mt/with-premium-features #{:advanced-permissions}
       (try
         (perms/revoke-application-permissions! (perms-group/all-users) :subscription)
         (perms/grant-application-permissions! (perms-group/all-users) :monitoring)
         (doseq [[attempt expected] {:rename           200
                                     :add-recipient    403
                                     :remove-recipient 200}
                 :let [body-fn (some (fn [[k f]] (when (= k attempt) f)) update-attempts)]]
           (testing (name attempt)
             (do-with-update-fixture!
              (fn [{:keys [pulse-id credentials] :as ids}]
                (mt/client (:creator credentials) :put expected (str "pulse/" pulse-id) (body-fn ids))))))
         (finally
           (perms/revoke-application-permissions! (perms-group/all-users) :monitoring)
           (perms/grant-application-permissions! (perms-group/all-users) :subscription)))))))

(deftest tenant-hidden-recipients-survive-update-test
  (mt/when-ee-evailable
   (testing "a tenant-scoped caller that reads a pulse and submits it back must not delete the
            recipients the read filter hid from it. The submitted :channels are authoritative
            (update-notification-channels! deletes anything absent), so every recipient hidden on
            read is merged back on write."
     (mt/with-premium-features #{:tenants}
       ;; Build the fixture as an admin: Pulse/PulseCard/PulseChannel writes run permission checks,
       ;; and this test is about the update path, not about who may create a subscription.
       (mt/with-current-user (mt/user->id :crowberto)
         (mt/with-temp [:model/Tenant {tenant-id :id}       {:name "PulseRT T1" :slug "pulse-rt-t1"}
                        :model/Tenant {other-tenant-id :id} {:name "PulseRT T2" :slug "pulse-rt-t2"}
                        :model/User   {caller-id :id}       {:tenant_id tenant-id}
                        :model/User   {same-id :id}         {:tenant_id tenant-id}
                        :model/User   {other-id :id}        {:tenant_id other-tenant-id}
                        :model/User   {internal-id :id}     {}
                        :model/Card   {card-id :id}         {}
                        :model/Pulse  {pulse-id :id}        {:name "Round trip"}
                        :model/PulseCard _                  {:pulse_id pulse-id :card_id card-id}
                        :model/PulseChannel {chan-id :id}   {:pulse_id      pulse-id
                                                             :channel_type  :email
                                                             :schedule_type :daily
                                                             :schedule_hour 12
                                                             :details       {}}]
           (doseq [uid [same-id other-id internal-id]]
             (t2/insert! :model/PulseChannelRecipient {:pulse_channel_id chan-id :user_id uid}))
           (let [recipient-ids #(t2/select-fn-set :user_id :model/PulseChannelRecipient
                                                  :pulse_channel_id chan-id)]
             (is (= #{same-id other-id internal-id} (recipient-ids))
                 "all three user recipients exist before the round trip")
             ;; The tenant caller must be able to write the pulse, otherwise the update 403s before
             ;; it ever reaches the recipient merge this test is about. Collection permissions are
             ;; orthogonal to the recipient filtering under test.
             (mt/with-dynamic-fn-redefs [mi/can-write? (constantly true)]
               (mt/with-current-user caller-id
                 (let [read-back (-> (models.pulse/retrieve-pulse pulse-id)
                                     models.pulse/maybe-filter-pulse-recipients)
                       visible   (->> read-back :channels (mapcat :recipients) (keep :id) set)]
                   (testing "the read filter hides the other-tenant and tenantless recipients"
                     (is (= #{same-id} visible)))
                   (testing "submitting what was read back preserves the hidden recipients"
                     (pulse.api/update-pulse-with-perm-checks! pulse-id (select-keys read-back [:channels]))
                     (is (= #{same-id other-id internal-id} (recipient-ids))
                         "hidden recipients must survive; if they are gone the read filter silently deleted them"))))))))))))

(deftest send-test-pulse-unfinished-schedule-test
  (testing "POST /api/pulse/test sends for a channel whose schedule is not filled in yet (#17657)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Dashboard  {dashboard-id :id} {:name "Daily Sad Toucans" :collection_id (:id collection)}
                     :model/Card       card {:dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection)
        (api.card-test/with-cards-in-readable-collection! [card]
          (let [channel-messages (pulse.test-util/with-captured-channel-send-messages!
                                   (mt/user-http-request :rasta :post 200 "pulse/test"
                                                         {:name         "Test pulse"
                                                          :dashboard_id dashboard-id
                                                          :cards        [{:id                (:id card)
                                                                          :include_csv       false
                                                                          :include_xls       false
                                                                          :dashboard_card_id nil}]
                                                          :channels     [(assoc daily-email-channel
                                                                                :schedule_type "weekly"
                                                                                :schedule_hour nil
                                                                                :schedule_day  "mon"
                                                                                :recipients    [(mt/fetch-user :rasta)])]}))]
            (is (= 1 (count (:channel/email channel-messages))))))))))
