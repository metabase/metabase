(ns hooks.metabase.toucan.proven-write-test
  (:require
   [clj-kondo.core :as clj-kondo]
   [clojure.test :refer :all]))

(defn- findings!
  "`[type row]` of each `:metabase/unproven-write` finding for the source `forms` in the namespace `ns-sym`, linted
  with the project config and `metabase.crate.db` as the only namespace that may open a proven model. `forms` start on
  row 5."
  [ns-sym forms]
  (with-in-str (str "(ns " ns-sym "
                      (:require [metabase.util.malli :as mu]
                                [metabase.util.recognitum :as u.rec]
                                [toucan2.core :as t2]))\n"
                    forms)
    (->> (clj-kondo/run! {:lint   ["-"]
                          :config [{:linters {:metabase/unproven-write {:opening-namespaces #{'metabase.crate.db}}}}]})
         :findings
         (filter #(= :metabase/unproven-write (:type %)))
         (map (juxt :type :row)))))

(deftest ^:synchronized unproven-write-test
  (testing "an opening with a literal reason in an opening namespace is not reported"
    (is (empty? (findings! 'metabase.crate.db
                           "(defn pause! [id]
                              (u.rec/with-unproven-write [:model/Crate] \"status only\"
                                (t2/update! :model/Crate :id id {:active false})))"))))
  (testing "an opening whose reason is not a literal string is reported"
    (is (= [[:metabase/unproven-write 5]]
           (findings! 'metabase.crate.db
                      "(defn pause! [id why] (u.rec/with-unproven-write [:model/Crate] why (t2/update! :model/Crate :id id {:active false})))"))))
  (testing "an opening in a production namespace outside `:opening-namespaces` is reported"
    (is (= [[:metabase/unproven-write 6]]
           (findings! 'metabase.crate.api
                      "(defn pause! [id]
                         (u.rec/with-unproven-write [:model/Crate] \"status only\"
                           (t2/update! :model/Crate :id id {:active false})))"))))
  (testing "an opening in a test namespace is not reported"
    (is (empty? (findings! 'metabase.crate.api-test
                           "(defn pause! [id]
                              (u.rec/with-unproven-write [:model/Crate] \"test setup\"
                                (t2/update! :model/Crate :id id {:active false})))")))))
