(ns metabase.app-db.custom-migrations.util-test
  (:require
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.scheduler :as qs]
   [metabase.app-db.custom-migrations.util :as custom-migrations.util]))

(deftest do-with-temp-schedule-shuts-down-on-throw-test
  (testing "the temporary scheduler is shut down when the function throws"
    (let [calls (atom [])]
      (with-redefs [qs/initialize (fn [] ::scheduler)
                    qs/started?   (fn [_] false)
                    qs/start      (fn [s] (swap! calls conj [:start s]))
                    qs/shutdown   (fn [s] (swap! calls conj [:shutdown s]))]
        (binding [custom-migrations.util/*allow-temp-scheduling* true]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                                (custom-migrations.util/with-temp-schedule! [_scheduler]
                                  (throw (ex-info "boom" {})))))))
      (is (= [[:start ::scheduler] [:shutdown ::scheduler]] @calls)))))
