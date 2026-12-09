(ns metabase.transforms.db-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.transforms.db :as transforms.db]))

(deftest app-db-now-test
  (testing "a zoned time on every app DB, MySQL included (GDGT-3610)"
    (let [now (transforms.db/app-db-now)]
      (is (instance? java.time.OffsetDateTime now))
      (is (t/before? (t/minus (t/instant) (t/minutes 5))
                     (t/instant now)
                     (t/plus (t/instant) (t/minutes 5)))))))
