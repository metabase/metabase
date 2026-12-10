(ns metabase.cmd.migrate-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.cmd.migrate :as cmd.migrate]
   [metabase.plugins.core :as plugins]
   [metabase.test :as mt]))

(deftest migrate-down-loads-plugins-test
  (testing "a migration down loads the plugins first, since what runs before a rollback can need a warehouse driver"
    (doseq [[direction expected] {"down"       [:plugins :migrate]
                                  "down-force" [:plugins :migrate]
                                  "up"         [:migrate]}]
      (testing direction
        (let [calls (atom [])]
          (mt/with-dynamic-fn-redefs [plugins/load-plugins! (fn [] (swap! calls conj :plugins))
                                      mdb/migrate!          (fn [& _] (swap! calls conj :migrate))]
            (cmd.migrate/migrate! direction))
          (is (= expected @calls)))))))
