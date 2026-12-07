(ns ^:mb/driver-tests metabase.pulse.api.pulse-drivers-test
  "The tests from [[metabase.pulse.api.pulse-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.pulse.api.pulse-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.pulse.api.pulse-test]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]))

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
