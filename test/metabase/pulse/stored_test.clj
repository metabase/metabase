(ns metabase.pulse.stored-test
  (:require
   [clojure.test :refer :all]
   [metabase.pulse.stored :as stored]
   [recognitum.core :as rec]))

(defn- passes? [draft]
  (true? (rec/check draft rec/every)))

(deftest ^:parallel not-null-columns-refuse-nil-test
  (testing "a column the app DB declares NOT NULL refuses nil in a row value"
    (testing "control: a card row with a card id"
      (is (passes? (stored/card-row-draft {:card_id 1 :position 0}))))
    (testing "a card row without a card id"
      (is (not (passes? (stored/card-row-draft {:card_id nil :position 0})))))
    (let [channel {:channel_type "email" :schedule_type "hourly" :enabled true :recipients []}
          pulse   {:creator_id 1 :name "A subscription" :cards [] :channels [channel]}
          row     (fn [p] (::stored/pulse (stored/stored-pulse-draft p)))
          channel-row (fn [c] (::stored/channel (first (::stored/channels (stored/stored-pulse-draft
                                                                           (assoc pulse :channels [c]))))))]
      (testing "control: a subscription row and a channel row"
        (is (passes? (row pulse)))
        (is (passes? (channel-row channel))))
      (testing "a subscription row without a creator"
        (is (not (passes? (row (assoc pulse :creator_id nil))))))
      (testing "a channel row whose enabled flag is nil"
        (is (not (passes? (channel-row (assoc channel :enabled nil)))))))))
