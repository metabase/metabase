(ns metabase.notification.test-util-test
  (:require
   [clojure.test :refer [deftest is]]
   [metabase.channel.core :as channel]
   [metabase.notification.test-util :as notification.tu]))

(set! *warn-on-reflection* true)

(deftest with-captured-channel-send-ignores-other-threads-test
  (let [captured (notification.tu/with-captured-channel-send!
                   (let [t (Thread. ^Runnable #(channel/send! {:type :channel/email} {:from :other-thread}))]
                     (.start t)
                     (.join t))
                   (channel/send! {:type :channel/email} {:from :current-thread}))]
    (is (= {:channel/email [{:from :current-thread}]}
           captured))))
