(ns metabase.lib.set-operation-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.cte :as lib.cte]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.util.malli.registry :as mr]))

(defn- venues [] (lib.tu/venues-query))

(deftest ^:parallel set-operation-schema-test
  (let [valid (lib/union-all [(venues) (venues)])]
    (testing "a query with :set-operation validates"
      (is (mr/validate :metabase.lib.schema/query valid)))
    (testing "a query with both :stages and :set-operation is rejected"
      (is (not (mr/validate :metabase.lib.schema/query
                            (assoc (venues) :set-operation (:set-operation valid))))))
    (testing "a query with neither :stages nor :set-operation is rejected"
      (is (not (mr/validate :metabase.lib.schema/query (dissoc valid :set-operation)))))
    (testing "an unknown :op is rejected"
      (is (not (mr/validate :metabase.lib.schema/query
                            (assoc-in valid [:set-operation :op] :interpose)))))
    (testing "an empty branches list is rejected"
      (is (not (mr/validate :metabase.lib.schema/query
                            (assoc-in valid [:set-operation :branches] [])))))))

(deftest ^:parallel set-operation-construction-test
  (testing "lib/set-operation builds a valid union-all"
    (let [q (lib/set-operation :union-all [(venues) (venues)])]
      (is (mr/validate :metabase.lib.schema/query q))
      (is (= :union-all (-> q :set-operation :op)))
      (is (= 2 (count (-> q :set-operation :branches))))))
  (testing "sugar: lib/union-all and lib/union"
    (is (= :union-all (-> (lib/union-all [(venues) (venues)]) :set-operation :op)))
    (is (= :union     (-> (lib/union     [(venues) (venues)]) :set-operation :op))))
  (testing "a single branch validates"
    (is (mr/validate :metabase.lib.schema/query (lib/set-operation :union-all [(venues)]))))
  (testing "branches on different databases are rejected"
    (let [other (assoc (venues) :database 99999)]
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"(?i)same database"
                            (lib/set-operation :union-all [(venues) other])))))
  (testing "branches with different column counts are rejected"
    (is (thrown-with-msg?
         #?(:clj Exception :cljs js/Error) #"(?i)same number of columns"
         (lib/set-operation :union-all
                            [(venues)
                             (-> (venues)
                                 (lib/with-fields [(lib/ref (first (lib/returned-columns (venues))))]))])))))

(deftest ^:parallel set-operation-effective-type-equality-test
  (testing "branches whose columns differ in :effective-type at some position are rejected"
    (let [venues-q    (venues)
          venues-cols (lib/returned-columns venues-q)
          id-col      (m/find-first #(= (:name %) "ID") venues-cols)
          name-col    (m/find-first #(= (:name %) "NAME") venues-cols)
          original    (-> venues-q (lib/with-fields [(lib/ref id-col)   (lib/ref name-col)]))
          alt         (-> venues-q (lib/with-fields [(lib/ref name-col) (lib/ref id-col)]))]
      ;; Mismatch at position 0: original is Integer (ID), alt is Text (NAME).
      (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"(?i)effective[- ]type"
                            (lib/set-operation :union-all [original alt]))))))

(deftest ^:parallel set-operation-returned-columns-test
  (testing "names and effective-types come from the first branch"
    (let [q      (lib/union-all [(venues) (venues)])
          cols   (lib/returned-columns q)
          src    (lib/returned-columns (venues))
          cat-id (first (filter #(= "CATEGORY_ID" (:name %)) cols))]
      (is (= (map :name src) (map :name cols)))
      (is (= (map :effective-type src) (map :effective-type cols)))
      (testing ":fk-target-field-id is forwarded when every branch agrees"
        (is (some? (:fk-target-field-id cat-id))))))
  (testing "FK is dropped when the branches disagree"
    ;; Branch 1: CATEGORY_ID read directly from venues carries :fk-target-field-id.
    ;; Branch 2: an expression that aliases CATEGORY_ID doesn't carry FK metadata.
    (let [v1       (venues)
          v2       (venues)
          cat1     (m/find-first #(= (:name %) "CATEGORY_ID") (lib/returned-columns v1))
          cat2     (m/find-first #(= (:name %) "CATEGORY_ID") (lib/returned-columns v2))
          direct   (lib/with-fields v1 [(lib/ref cat1)])
          with-exp (-> v2 (lib/expression "cat_ref" (lib/ref cat2)))
          via-expr (lib/with-fields with-exp [(lib/expression-ref with-exp "cat_ref")])
          q        (lib/union-all [direct via-expr])
          cat-id   (first (lib/returned-columns q))]
      (is (nil? (:fk-target-field-id cat-id))))))

(deftest ^:parallel set-operation-returns-schema-valid-columns-test
  (testing "returned columns validate against the schema even when branch-0's columns have a `:lib/source`
            that the agreement rule would otherwise preserve on a `:source/set-operation` column"
    ;; Each branch factory produces one projected column with a `:lib/source` whose per-source validator
    ;; (see `src/metabase/lib/schema/metadata.cljc`) restricts a key to that source. If the set-operation kept the
    ;; source-coupled key the validator would reject the result.
    (let [join-branch    (fn []
                           (let [v      (venues)
                                 j      (lib/join-clause v [(lib/= (first (lib/orderable-columns v))
                                                                   (first (lib/orderable-columns v)))])
                                 joined (lib/join v (lib/with-join-alias j "V2"))
                                 jcol   (m/find-first #(= :source/joins (:lib/source %))
                                                      (lib/visible-columns joined))]
                             (lib/with-fields joined [jcol])))
          expr-branch    (fn []
                           (let [q    (lib/expression (venues) "x" (lib/+ 1 1))
                                 ecol (m/find-first #(= :source/expressions (:lib/source %))
                                                    (lib/visible-columns q))]
                             (lib/with-fields q [ecol])))
          implicit-branch (fn []
                            (let [v    (venues)
                                  icol (m/find-first #(= :source/implicitly-joinable (:lib/source %))
                                                     (lib/visible-columns v))]
                              (lib/with-fields v [icol])))]
      (doseq [[kind branch-fn] {:source/joins                join-branch
                                :source/expressions          expr-branch
                                :source/implicitly-joinable  implicit-branch}]
        (testing kind
          (is (seq (lib/returned-columns (lib/union-all [(branch-fn) (branch-fn)])))))))))

(deftest ^:parallel set-operation-original-ref-style-test
  (testing ":lib/original-ref-style-for-result-metadata-purposes tracks :id presence on the result column"
    (let [project-col (fn [col-name]
                        (let [q (venues)]
                          (lib/with-fields q [(m/find-first #(= (:name %) col-name)
                                                            (lib/returned-columns q))])))]
      (testing "all branches use id-refs on different fields → :id disagrees and is dropped → marker is :name"
        (let [col (first (lib/returned-columns
                          (lib/union-all [(project-col "CATEGORY_ID") (project-col "PRICE")])))]
          (is (nil? (:id col)))
          (is (= :original-ref-style/name
                 (:lib/original-ref-style-for-result-metadata-purposes col)))))
      (testing "branches agree on :id → :id is kept → marker is :id"
        (let [col (first (lib/returned-columns (lib/union-all [(project-col "ID") (project-col "ID")])))]
          (is (some? (:id col)))
          (is (= :original-ref-style/id
                 (:lib/original-ref-style-for-result-metadata-purposes col))))))))

(deftest ^:parallel pipeline-op-rejection-test
  (let [set-operation-query (lib/union-all [(venues) (venues)])
        venues-col (first (lib/returned-columns (venues)))]
    (testing "pipeline builders throw on a set-operation query"
      (doseq [[op f] {:aggregate     #(lib/aggregate     set-operation-query (lib/count))
                      :breakout      #(lib/breakout      set-operation-query venues-col)
                      :filter        #(lib/filter        set-operation-query (lib/= venues-col 1))
                      :order-by      #(lib/order-by      set-operation-query venues-col)
                      :limit         #(lib/limit         set-operation-query 10)
                      :append-stage  #(lib/append-stage  set-operation-query)
                      :join-clause   #(lib/join-clause   set-operation-query [(lib/= venues-col 1)])}]
        (testing op
          (is (thrown-with-msg? #?(:clj Exception :cljs js/Error) #"(?i)wrap"
                                (f))))))))

(deftest ^:parallel wrap-as-cte-set-operation-test
  (testing "wrap-as-cte accepts a set-operation query and produces a pipeline outer reading the CTE"
    (let [set-operation-query (lib/union-all [(venues) (venues)])
          wrapped  (lib/wrap-as-cte set-operation-query "events")]
      (is (mr/validate :metabase.lib.schema/query wrapped))
      (is (= "events" (:cte-name (lib/cte-by-name wrapped "events"))))
      (is (= (:lib/uuid (lib/cte-by-name wrapped "events"))
             (-> wrapped :stages first :source-cte)))
      (testing "the CTE body is the set-operation query"
        (is (= :union-all
               (-> (lib/cte-by-name wrapped "events") :query :set-operation :op)))))))

(deftest ^:parallel transitive-cte-deps-descends-into-branches-test
  (testing "transitive-cte-deps descends into set-operation branches to find :source-cte refs"
    ;; Build a lib-valid shape where each branch reads from a CTE named "a" declared on the branch itself.
    ;; (lib/wrap-as-cte declares + reads atomically, so the "a" CTE ends up per-branch rather than at
    ;; the outer level — but the invariant under test is still exercised: without branch descent,
    ;; source-cte-uuids would miss the :source-cte refs that live inside the branches' stages.)
    (let [categories-q (lib/query meta/metadata-provider (meta/table-metadata :categories))
          branch-1     (lib/wrap-as-cte categories-q "a")
          branch-2     (lib/wrap-as-cte categories-q "a")
          outer        (-> (lib/union-all [branch-1 branch-2])
                           (lib/wrap-as-cte "both"))
          both-cte     (lib/cte-by-name outer "both")
          branch-a-uuids (set (for [b (-> both-cte :query :set-operation :branches)
                                    cte (:ctes b)]
                                (:lib/uuid cte)))
          deps          (lib.cte/transitive-cte-deps outer both-cte)]
      (is (mr/validate :metabase.lib.schema/query outer))
      (is (= branch-a-uuids deps)))))
