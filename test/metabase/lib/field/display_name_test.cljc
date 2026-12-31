(ns metabase.lib.field.display-name-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.field.display-name :as lib.field.display-name]))

(deftest ^:parallel remove-replaced-bucket-name-test
  (let [names (fn [col temporal-unit binning]
                ((juxt :display-name :lib/original-display-name)
                 (lib.field.display-name/remove-replaced-bucket-name col temporal-unit binning)))
        month {:display-name "Created At: Month", :lib/original-display-name "Created At: Month", :inherited-temporal-unit :month}
        bins  {:display-name "Total: 10 bins", :lib/original-display-name "Total", :lib/original-binning {:strategy :num-bins, :num-bins 10}}]
    (testing "a new unit or binning replaces the earlier one"
      (is (= ["Created At" "Created At"] (names month :year nil)))
      (is (= ["Total" "Total"] (names bins nil {:strategy :num-bins, :num-bins 50}))))
    (testing "the earlier one stays without a new one"
      (is (= ["Created At: Month" "Created At: Month"] (names month nil nil) (names month :default nil)))
      (is (= ["Total: 10 bins" "Total"] (names bins nil nil))))))
