(ns hooks.metabase.toucan.proven-write-test
  (:require
   [clj-kondo.core :as clj-kondo]
   [clojure.test :refer :all]))

(defn- findings!
  "`[type row]` of each finding of `types` for the source `forms` in the namespace `ns-sym`, linted with the project
  config, `:model/Crate` as the only proven model, written in `metabase.crate.db.write`, and `metabase.crate.db` as
  the only namespace that may open it. `forms` start on row 5."
  [ns-sym forms types]
  (with-in-str (str "(ns " ns-sym "
                      (:require [metabase.util.malli :as mu]
                                [metabase.util.recognitum :as u.rec]
                                [toucan2.core :as t2]))\n"
                    forms)
    (->> (clj-kondo/run! {:lint   ["-"]
                          :config [{:linters {:metabase/unproven-write {:models             {:model/Crate 'metabase.crate.db.write}
                                                                        :opening-namespaces #{'metabase.crate.db}}}}]})
         :findings
         (filter #(contains? types (:type %)))
         (map (juxt :type :row)))))

(deftest ^:synchronized unproven-write-test
  (testing "writes of a proven model outside its write namespace are reported, aliased or fully qualified, with or without columns"
    (is (= [[:metabase/unproven-write 5]
            [:metabase/unproven-write 6]
            [:metabase/unproven-write 7]]
           (findings! 'metabase.crate.db
                      "(defn put! [row] (t2/insert! :model/Crate row))
                       (defn rename! [id] (toucan2.core/update! :model/Crate id {:label \"a\"}))
                       (defn put-pk! [row] (t2/insert-returning-pk! [:model/Crate :id] row))"
                      #{:metabase/unproven-write}))))
  (testing "writes in the write namespace, in private functions and protocol methods, are not reported"
    (is (empty? (findings! 'metabase.crate.db.write
                           "(defn- put! [row] (t2/insert! :model/Crate row))
                            (defn ^:private put-all! [rows] (t2/insert! :model/Crate rows))
                            (mu/defn- put-one! [row] (t2/insert! :model/Crate row))
                            (def ^:private labels [\"a\"])
                            (extend-protocol u.rec/Write
                              String
                              (-write! [s] (t2/insert! :model/Crate {:label s})))"
                           #{:metabase/unproven-write}))))
  (testing "a public var in the write namespace is reported, from `defn`, `mu/defn` and `def`"
    (is (= [[:metabase/unproven-write 5]
            [:metabase/unproven-write 6]
            [:metabase/unproven-write 7]]
           (findings! 'metabase.crate.db.write
                      "(defn put! [row] (t2/insert! :model/Crate row))
                       (mu/defn put-one! [row] (t2/insert! :model/Crate row))
                       (def put-all! (fn [rows] (t2/insert! :model/Crate rows)))"
                      #{:metabase/unproven-write}))))
  (testing "an opening with a literal reason covers the writes inside it, and only those"
    (is (= [[:metabase/unproven-write 8]]
           (findings! 'metabase.crate.db
                      "(defn pause! [id]
                         (u.rec/with-unproven-write [:model/Crate] \"status only\"
                           (t2/update! :model/Crate :id id {:active false})))
                       (defn after! [row] (t2/insert! :model/Crate row))"
                      #{:metabase/unproven-write}))))
  (testing "an opening whose reason is not a literal string is reported"
    (is (= [[:metabase/unproven-write 5]]
           (findings! 'metabase.crate.db
                      "(defn pause! [id why] (u.rec/with-unproven-write [:model/Crate] why (t2/update! :model/Crate :id id {:active false})))"
                      #{:metabase/unproven-write}))))
  (testing "an opening in a production namespace outside `:opening-namespaces` is reported"
    (is (= [[:metabase/unproven-write 6]]
           (findings! 'metabase.crate.api
                      "(defn pause! [id]
                         (u.rec/with-unproven-write [:model/Crate] \"status only\"
                           (t2/update! :model/Crate :id id {:active false})))"
                      #{:metabase/unproven-write}))))
  (testing "an opening in a test namespace is not reported"
    (is (empty? (findings! 'metabase.crate.api-test
                           "(defn pause! [id]
                              (u.rec/with-unproven-write [:model/Crate] \"test setup\"
                                (t2/update! :model/Crate :id id {:active false})))"
                           #{:metabase/unproven-write}))))
  (testing "models outside the config, deletes, and reads are not reported"
    (is (empty? (findings! 'metabase.crate.db
                           "(defn other! [row] (t2/insert! :model/Pallet row))
                            (defn delete! [id] (t2/delete! :model/Crate :id id))
                            (defn crate [id] (t2/select-one :model/Crate :id id))"
                           #{:metabase/unproven-write}))))
  (testing "test namespaces are not checked"
    (is (empty? (findings! 'metabase.crate.models-test
                           "(defn put! [row] (t2/insert! :model/Crate row))"
                           #{:metabase/unproven-write})))))

(deftest ^:synchronized write-namespace-is-a-db-namespace-test
  (testing "a write outside the module's db namespaces is also a `<module>.db` finding"
    (is (= [[:metabase/t2-query-namespace 5]]
           (findings! 'metabase.notification.models
                      "(defn- put! [row] (t2/insert! :model/Crate row))"
                      #{:metabase/t2-query-namespace}))))
  (testing "the module's db.write namespace is a db namespace"
    (is (empty? (findings! 'metabase.notification.db.write
                           "(defn- put! [row] (t2/insert! :model/Pallet row))"
                           #{:metabase/t2-query-namespace})))))
