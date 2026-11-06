(ns hooks.metabase.toucan.proven-write-test
  (:require
   [clj-kondo.core :as clj-kondo]
   [clj-kondo.hooks-api :as hooks]
   [clojure.test :refer :all]
   [hooks.metabase.util.recognitum.malli :as recognitum.malli]))

(defn- findings!
  "`[type row]` of each finding of `types` for the source `forms` in the namespace `ns-sym`, linted with the project
  config and `:model/Crate` as the only proven model. `forms` start on row 8."
  [ns-sym forms types]
  (with-in-str (str "(ns " ns-sym "
                      (:require [metabase.util.recognitum.malli :as mrec]
                                [recognitum.core :as rec]
                                [toucan2.core :as t2]))
                     (rec/defproven Crate [label]
                       rec/checks
                       (label [] (string? label)))\n"
                    forms)
    (->> (clj-kondo/run! {:lint   ["-"]
                          :config [{:linters {:metabase/unproven-write {:models #{:model/Crate}}}}]})
         :findings
         (filter #(contains? types (:type %)))
         (map (juxt :type :row)))))

(deftest ^:synchronized unproven-write-test
  (testing "writes of a proven model outside a gate are reported, aliased or fully qualified, with or without columns"
    (is (= [[:metabase/unproven-write 8]
            [:metabase/unproven-write 9]
            [:metabase/unproven-write 10]]
           (findings! 'metabase.crate.models
                      "(defn put! [row] (t2/insert! :model/Crate row))
                       (defn rename! [id] (toucan2.core/update! :model/Crate id {:label \"a\"}))
                       (defn put-pk! [row] (t2/insert-returning-pk! [:model/Crate :id] row))"
                      #{:metabase/unproven-write}))))
  (testing "writes inside a gate, one arity or several, a single value or a sequence, are not reported"
    (is (empty? (findings! 'metabase.crate.models
                           "(mrec/defn put!
                              \"Puts `row`.\"
                              [row :- Crate]
                              (t2/insert-returning-pk! :model/Crate {:label (::label row)}))
                            (mrec/defn put-all!
                              ([rows :- [:sequential Crate]] (put-all! rows 1))
                              ([rows :- [:sequential Crate] _n]
                               (t2/insert! :model/Crate (map #(hash-map :label (::label %)) rows))))"
                           #{:metabase/unproven-write}))))
  (testing "an `mrec/defn` without a recognitum-typed parameter is not a gate"
    (is (= [[:metabase/unproven-write 8]]
           (findings! 'metabase.crate.models
                      "(mrec/defn rename! [id] (t2/update! :model/Crate id {:label \"a\"}))"
                      #{:metabase/unproven-write}))))
  (testing "a gate does not cover a write after it"
    (is (= [[:metabase/unproven-write 9]]
           (findings! 'metabase.crate.models
                      "(mrec/defn put! [row :- Crate] (t2/insert! :model/Crate {:label (::label row)}))
                       (defn put-plain! [row] (t2/insert! :model/Crate row))"
                      #{:metabase/unproven-write}))))
  (testing "models outside the set, deletes, reads, and an ignored write are not reported"
    (is (empty? (findings! 'metabase.crate.models
                           "(defn other! [row] (t2/insert! :model/Pallet row))
                            (defn delete! [id] (t2/delete! :model/Crate :id id))
                            (defn crate [id] (t2/select-one :model/Crate :id id))
                            (defn pause! [id]
                              ;; status only
                              #_{:clj-kondo/ignore [:metabase/unproven-write]}
                              (t2/update! :model/Crate :id id {:active false}))"
                           #{:metabase/unproven-write}))))
  (testing "test namespaces are not checked"
    (is (empty? (findings! 'metabase.crate.models-test
                           "(defn put! [row] (t2/insert! :model/Crate row))"
                           #{:metabase/unproven-write})))))

(deftest ^:synchronized gated-write-namespace-test
  (testing "a gate is no exception to the `<module>.db` rule: a gated write outside the db namespaces is reported"
    (is (= [[:metabase/t2-query-namespace 8]]
           (findings! 'metabase.notification.models
                      "(mrec/defn put! [row :- Crate] (t2/insert! :model/Crate {:label (::label row)}))"
                      #{:metabase/t2-query-namespace}))))
  (testing "the same gate under the module's db namespace is not"
    (is (empty? (findings! 'metabase.notification.db.write
                           "(mrec/defn put! [row :- Crate] (t2/insert! :model/Crate {:label (::label row)}))"
                           #{:metabase/t2-query-namespace :metabase/unproven-write})))))

(deftest ^:parallel gate?-test
  (are [expected form] (= expected (recognitum.malli/gate? (hooks/parse-string form)))
    true  "(mrec/defn f [x :- Crate] x)"
    true  "(mrec/defn f \"doc\" [x :- [:sequential Crate]] x)"
    true  "(mrec/defn f [x :- metabase.crate.models.Crate] x)"
    true  "(mrec/defn f ([x] x) ([x y :- Crate] y))"
    false "(mrec/defn f [x] x)"
    false "(mrec/defn f ([x] x) ([x y] y))"
    false "(mrec/defn f [x :- ms/PositiveInt] x)"
    false "(mrec/defn f [x :- [:sequential :int]] x)"))
