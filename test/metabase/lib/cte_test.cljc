(ns metabase.lib.cte-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.cte :as lib.cte]
   [metabase.lib.test-util :as lib.tu]
   [metabase.util.malli.registry :as mr]))

(deftest ^:parallel cte-definition-schema-test
  (testing "a valid CTE definition validates"
    (is (mr/validate :metabase.lib.schema/cte-definition
                     {:lib/type :mbql/cte
                      :lib/uuid (str (random-uuid))
                      :cte-name "events_base"
                      :query    (lib.tu/venues-query)})))
  (testing "missing :cte-name is rejected"
    (is (not (mr/validate :metabase.lib.schema/cte-definition
                          {:lib/type :mbql/cte
                           :lib/uuid (str (random-uuid))
                           :query    (lib.tu/venues-query)})))))

(deftest ^:parallel ctes-schema-test
  (let [body (lib.tu/venues-query)
        a    {:lib/type :mbql/cte :lib/uuid (str (random-uuid)) :cte-name "a" :query body}
        a'   {:lib/type :mbql/cte :lib/uuid (str (random-uuid)) :cte-name "a" :query body}]
    (testing "an empty vector validates"
      (is (mr/validate :metabase.lib.schema/ctes [])))
    (testing "CTEs can have the same name"
      (is (mr/validate :metabase.lib.schema/ctes [a a'])))))

(deftest ^:parallel wrap-as-cte-test
  (let [wrapped (-> (lib.tu/venues-query) (lib/wrap-as-cte "events_base"))]
    (testing "the CTE is registered under its name"
      (is (= "events_base" (:cte-name (lib.tu/cte-by-name wrapped "events_base")))))
    (testing "stage 0 reads from the CTE by its minted uuid"
      (let [cte-uuid (:lib/uuid (lib.tu/cte-by-name wrapped "events_base"))]
        (is (= cte-uuid (-> wrapped :stages first :source-cte)))))
    (testing "the inner body is stripped of :ctes"
      (is (not (contains? (-> wrapped :ctes first :query) :ctes))))
    (testing "the result validates as a query"
      (is (mr/validate :metabase.lib.schema/query wrapped)))))

(deftest ^:parallel wrap-as-cte-carries-existing-ctes-test
  (testing "wrapping a query that already has CTEs keeps them on the outer and adds the new one"
    (let [twice (-> (lib.tu/venues-query)
                    (lib/wrap-as-cte "a")
                    (lib/wrap-as-cte "b"))]
      (is (= ["a" "b"] (mapv :cte-name (lib/ctes twice))))
      (testing "the new outer's stage 0 points at the new CTE"
        (is (= (:lib/uuid (lib.tu/cte-by-name twice "b"))
               (-> twice :stages first :source-cte)))))))

(deftest ^:parallel wrap-as-cte-repeated-name-test
  (testing "wrapping with a name that a CTE already has"
    (let [base    (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "b"])
          wrapped (lib/wrap-as-cte base "a")]
      (is (mr/validate :metabase.lib.schema/query wrapped))
      (testing "leaves the other CTEs as they are"
        (is (= (lib/ctes base)
               (butlast (lib/ctes wrapped)))))
      (testing "reads from the new CTE"
        (is (= (:lib/uuid (last (lib/ctes wrapped)))
               (-> wrapped :stages first :source-cte)))))))

(deftest ^:parallel with-source-cte-test
  (let [query   (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "a" "b"])
        [_ a]   (lib/ctes query)
        reads-a (assoc query :stages [{:lib/type :mbql.stage/mbql, :source-cte (:lib/uuid a)}])]
    (testing "reads from the given CTE and drops the later stages"
      (is (= reads-a
             (lib/with-source-cte query a)
             (lib/with-source-cte (lib/append-stage query) a))))
    (testing "the CTE can be given by its uuid"
      (is (= reads-a
             (lib/with-source-cte query (:lib/uuid a)))))
    (testing "a CTE that the query doesn't declare is rejected"
      (let [other-a (last (lib/ctes (lib/wrap-as-cte (lib.tu/venues-query) "a")))]
        (doseq [cte [other-a (:lib/uuid other-a)]]
          (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"does not declare this CTE"
                                (lib/with-source-cte query cte))))))))

(deftest ^:parallel join-declares-cte-with-outer-name-test
  (testing "a join can declare a CTE with the name of an outer CTE that another outer CTE reads"
    (let [query     (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "b"])
          other     (lib/wrap-as-cte (lib.tu/venues-query) "a")
          id-column (comp first lib/returned-columns)
          joined    (lib/join query (lib/join-clause other [(lib/= (id-column query) (id-column other))]))]
      (is (mr/validate :metabase.lib.schema/query joined))
      (is (= (concat (map :name (lib/returned-columns query))
                     (map :name (lib/returned-columns other)))
             (map (some-fn :lib/original-name :name) (lib/returned-columns joined)))))))

(deftest ^:parallel join-clause-carries-ctes-test
  (testing "lib/join-clause on a query with :ctes copies them to the resulting join"
    (let [wrapped (-> (lib.tu/venues-query) (lib/wrap-as-cte "a"))
          join    (lib/join-clause wrapped
                                   [(lib/= (lib.tu/field-clause :venues :id)
                                           (lib.tu/field-clause :venues :id))])]
      (is (= ["a"] (mapv :cte-name (:ctes join))))
      (is (= (-> wrapped :stages first :source-cte)
             (-> join :stages first :source-cte))))))

(deftest ^:parallel source-cte-mutually-exclusive-test
  (let [wrapped (-> (lib.tu/venues-query) (lib/wrap-as-cte "a"))
        stage0  (-> wrapped :stages first)]
    (testing "stage 0 with both :source-cte and :source-table is rejected"
      (is (not (mr/validate :metabase.lib.schema/query
                            (assoc-in wrapped [:stages 0] (assoc stage0 :source-table 1))))))))

(deftest ^:parallel join-to-cte-returned-columns-test
  (testing "a join that reads from a CTE returns the CTE's columns"
    (let [query  (lib/wrap-as-cte (lib.tu/venues-query) "v")
          cte    (last (lib/ctes query))
          id     #(first (filter (comp #{"ID"} :name) %))
          joined (lib/join query (lib/join-clause cte [(lib/= (id (lib/visible-columns query))
                                                              (id (lib/returned-columns query cte)))]))]
      (is (= (map :name (lib/returned-columns query cte))
             (map :name (lib/returned-columns joined -1 (first (lib/joins joined)))))))))

(deftest ^:parallel join-ctes-with-one-name-test
  (testing "CTEs with the same name can be joined in one stage"
    (let [query    (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "a"])
          id       (comp first lib/returned-columns)
          join-cte (fn [q cte]
                     (lib/join q (lib/join-clause cte [(lib/= (id query) (id query cte))])))
          joined   (reduce join-cte (assoc (lib.tu/venues-query) :ctes (:ctes query)) (lib/ctes query))]
      (is (mr/validate :metabase.lib.schema/query joined))
      (is (= ["a" "a_2"] (map :alias (lib/joins joined))))
      (testing "and each condition refers to its own join"
        (is (= [[nil "a"] [nil "a_2"]]
               (for [join (lib/joins joined)
                     :let [[[_= _opts lhs rhs]] (lib/join-conditions join)]]
                 [(lib/current-join-alias lhs) (lib/current-join-alias rhs)])))))))

(deftest ^:parallel transitive-cte-deps-of-changed-body-test
  (testing "a CTE has the dependencies of its current body, even after asking for those of the CTE with another body"
    (let [query         (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "b"])
          [a b]         (lib/ctes query)
          without-deps  (assoc b :query (:query a))]
      (is (= #{} (lib.cte/transitive-cte-deps query without-deps)))
      (is (= #{(:lib/uuid a)} (lib.cte/transitive-cte-deps query b))))))
