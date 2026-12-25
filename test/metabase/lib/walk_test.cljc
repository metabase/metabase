(ns metabase.lib.walk-test
  (:require
   #?@(:clj  ([metabase.util.malli.fn :as mu.fn])
       :cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [are deftest is testing use-fixtures]]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.util :as lib.util]
   [metabase.lib.walk :as lib.walk]
   [metabase.lib.walk.util :as lib.walk.util]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(use-fixtures :each (fn [thunk]
                      ;;; disable schema enforcement so we don't need mega queries to test stuff here.
                      #?(:clj (binding [mu.fn/*enforce* false]
                                (thunk))
                         :cljs (thunk))))

(deftest ^:parallel walk-test
  (let [query {:stages [{:joins [{:stages [{:source-card 1}]}]}]}
        order (atom -1)]
    ;; Post-order: innermost stage, then the join body (single `:lib.walk/join` event), then the outer stage,
    ;; finally the root via `:lib.walk/root`.
    (is (= {:stages    [{:joins     [{:stages    [{:source-card 1
                                                   :path-type   :lib.walk/stage
                                                   :path        [:stages 0 :joins 0 :stages 0]
                                                   :order       0}]
                                      :path-type :lib.walk/join
                                      :path      [:stages 0 :joins 0]
                                      :order     1}]
                         :path-type :lib.walk/stage
                         :path      [:stages 0]
                         :order     2}]
            :path-type :lib.walk/root
            :path      []
            :order     3}
           (lib.walk/walk
            query
            (fn [_query path-type path stage-or-join]
              (assoc stage-or-join :path-type path-type, :path path, :order (swap! order inc))))))))

(deftest ^:parallel walk-stages-reversed-test
  (let [query {:stages [{:joins [{:stages [{:source-card 1}]}]}
                        {:joins [{:stages [{:source-table 3}
                                           {}]}
                                 {:stages [{:source-table 4}]}]}]}
        order (atom -1)]
    (is (= {:stages    [{:joins     [{:stages    [{:source-card 1
                                                   :path-type   :lib.walk/stage
                                                   :path        [:stages 0 :joins 0 :stages 0]
                                                   :order       6}]
                                      :path-type :lib.walk/join
                                      :path      [:stages 0 :joins 0]
                                      :order     7}]
                         :path-type :lib.walk/stage
                         :path      [:stages 0]
                         :order     8}
                        {:joins     [{:stages    [{:source-table 3
                                                   :path-type    :lib.walk/stage
                                                   :path         [:stages 1 :joins 0 :stages 0]
                                                   :order        3}
                                                  {:path-type    :lib.walk/stage
                                                   :path         [:stages 1 :joins 0 :stages 1]
                                                   :order        2}]
                                      :path-type :lib.walk/join
                                      :path      [:stages 1 :joins 0]
                                      :order     4}
                                     {:stages    [{:source-table 4
                                                   :path-type    :lib.walk/stage
                                                   :path         [:stages 1 :joins 1 :stages 0]
                                                   :order        0}]
                                      :path-type :lib.walk/join
                                      :path      [:stages 1 :joins 1]
                                      :order     1}]
                         :path-type :lib.walk/stage
                         :path      [:stages 1]
                         :order     5}]
            :path-type :lib.walk/root
            :path      []
            :order     9}
           (lib.walk/walk
            query
            (fn [_query path-type path stage-or-join]
              (assoc stage-or-join :path-type path-type, :path path, :order (swap! order inc)))
            {:reversed? true})))))

(deftest ^:parallel reduced-test
  (let [query             {:stages [{:joins [{:stages [{:source-card 1}]}]}]}
        nodes-visited (atom [])]
    (testing "Should return (reduced ...) value"
      (is (= ::has-source-card
             (lib.walk/walk
              query
              (fn [_query _path-type path stage-or-join]
                (swap! nodes-visited conj path)
                (when (:source-card stage-or-join)
                  (reduced ::has-source-card)))))))
    (testing "Should have only visited the first node since it returned a (reduced ...) value"
      (is (= [[:stages 0 :joins 0 :stages 0]]
             @nodes-visited)))))

(deftest ^:parallel reduce-walk-clauses-reduced-test
  (testing "reduce-walk-clauses short-circuits when the callback returns (reduced v)"
    (let [mp     meta/metadata-provider
          venues (lib.metadata/table mp (meta/id :venues))
          id     (fn [q] (first (filter #(= "ID" (:name %)) (lib/visible-columns q))))
          q      (-> (lib/query mp venues)
                     (as-> q (lib/filter q (lib/= (id q) 1)))
                     (as-> q (lib/filter q (lib/= (id q) 2))))]
      (is (true?
           (lib.walk/reduce-walk-clauses
            (fn [_ c] (if (= c 1) (reduced true) false))
            false
            q))))))

(deftest ^:parallel ignore-joins-in-native-stages-test
  (let [query {:stages [{:lib/type :mbql.stage/native
                         :joins    [{:stages [{:source-card 1}]}]}]}
        order (atom -1)]
    (is (= {:stages    [{:lib/type  :mbql.stage/native
                         :joins     [{:stages [{:source-card 1}]}]
                         :path-type :lib.walk/stage
                         :path      [:stages 0]
                         :order     0}]
            :path-type :lib.walk/root
            :path      []
            :order     1}
           (lib.walk/walk
            query
            (fn [_query path-type path stage-or-join]
              (assoc stage-or-join :path-type path-type, :path path, :order (swap! order inc))))))))

(deftest ^:parallel walk-ctes-on-query-test
  (testing "walks CTE body stages before main stages"
    (let [query {:ctes   [{:cte-name "a"
                           :query    {:stages [{:source-table 1}]}}]
                 :stages [{:source-cte "uuid-a"}]}
          visited (atom [])]
      (lib.walk/walk
       query
       (fn [_query path-type path _stage-or-join]
         (swap! visited conj [path-type path])
         nil))
      (is (= [[:lib.walk/stage    [:ctes 0 :query :stages 0]]
              [:lib.walk/cte-body [:ctes 0 :query]]
              [:lib.walk/stage    [:stages 0]]
              [:lib.walk/root    []]]
             @visited)))))

(deftest ^:parallel query-for-path-with-ctes-test
  (let [cte-body {:lib/type :mbql/query
                  :stages [{:lib/type :mbql.stage/mbql :source-table 42}]}
        mp meta/metadata-provider
        query {:lib/type :mbql/query
               :database 1
               :lib/metadata mp
               :ctes [{:lib/type :mbql/cte
                       :lib/uuid "u"
                       :cte-name "a"
                       :query cte-body}]
               :stages [{:lib/type :mbql.stage/mbql :source-cte "u"}]}]
    (testing "a CTE body's stage resolves to the CTE body + stage number; outer :database and :lib/metadata are inherited"
      (is (= {:query (assoc cte-body :database 1 :lib/metadata mp) :stage-number 0}
             (lib.walk/query-for-path query [:ctes 0 :query :stages 0]))))
    (testing "a main stage still resolves normally"
      (is (= {:query query :stage-number 0}
             (lib.walk/query-for-path query [:stages 0]))))))

(deftest ^:parallel query-for-path-with-ctes-on-join-test
  (testing ":ctes step on a join path resolves against the join's own :ctes"
    (let [mp        meta/metadata-provider
          venues    (lib.metadata/table mp (meta/id :venues))
          price     (fn [q] (first (filter #(= "PRICE" (:name %)) (lib/visible-columns q))))
          checkins  (lib.metadata/table mp (meta/id :checkins))
          v-filt    (as-> (lib/query mp venues) q (lib/filter q (lib/= (price q) 4)))
          main      (lib/wrap-as-cte (lib/query mp checkins) "x")
          join-body (lib/wrap-as-cte v-filt "a")
          joined    (lib/join main (lib/join-clause join-body [(lib/= 1 1)]))
          at-path   (lib.walk/query-for-path joined [:stages 0 :joins 0 :ctes 0 :query :stages 0])]
      (is (= (meta/id :venues)
             (-> at-path :query :stages (nth (:stage-number at-path)) :source-table))))))

(deftest ^:parallel walk-ctes-on-join-test
  (testing "walks CTEs on a join before the join's stages"
    (let [query {:stages [{:source-table 1
                           :joins [{:ctes   [{:cte-name "a"
                                              :query    {:stages [{:source-table 2}]}}]
                                    :stages [{:source-cte "uuid-a"}]}]}]}
          visited (atom [])]
      (lib.walk/walk
       query
       (fn [_query path-type path _stage-or-join]
         (swap! visited conj [path-type path])
         nil))
      (is (= [[:lib.walk/stage    [:stages 0 :joins 0 :ctes 0 :query :stages 0]]
              [:lib.walk/cte-body [:stages 0 :joins 0 :ctes 0 :query]]
              [:lib.walk/stage    [:stages 0 :joins 0 :stages 0]]
              [:lib.walk/join     [:stages 0 :joins 0]]
              [:lib.walk/stage    [:stages 0]]
              [:lib.walk/root    []]]
             @visited)))))

(deftest ^:parallel splice-at-point-test
  (is (= {:stages [{:n 0} {:n 1}        ; before
                   {:x 1} {:x 2} {:x 3} ; new stuff replacing {:n 2}
                   {:n 3} {:n 4}]}      ; after
         (#'lib.walk/splice-at-point
          {:stages [{:n 0} {:n 1} {:n 2} {:n 3} {:n 4}]}
          [:stages 2]
          [{:x 1}
           {:x 2}
           {:x 3}]))))

(deftest ^:parallel return-multiple-stages-test
  (testing "If walk fn returns multiple stages, splice them in to replace the stage. Subsequent calls should see correct path."
    (let [query {:stages [{:lib/type       :mbql.stage/mbql
                           :joins          [{:stages [{:lib/type    :mbql.stage/mbql
                                                       :source-card 1}]}]
                           :original-stage 0}
                          {:lib/type :mbql.stage/mbql, :original-stage 1}
                          {:lib/type :mbql.stage/mbql, :original-stage 2}]}]
      (testing "lib.walk/walk — the `:lib.walk/root` event falls through the cond's `:else` and assocs `:path []`"
        (is (= {:stages [{:lib/type       :mbql.stage/mbql
                          :joins          [{:stages [{:lib/type    :mbql.stage/mbql
                                                      :source-card 1
                                                      :path        [:stages 0 :joins 0 :stages 0]}]}]
                          :path           [:stages 0]
                          :original-stage 0}
                         {:lib/type :mbql.stage/mbql, :new-stage 0, :path [:stages 1]}
                         {:lib/type :mbql.stage/mbql, :new-stage 1, :path [:stages 1]}
                         {:lib/type :mbql.stage/mbql, :new-stage 2, :path [:stages 1]}
                         ;; should see the updated path
                         {:lib/type :mbql.stage/mbql, :original-stage 2, :path [:stages 4]}]
                :path   []}
               (lib.walk/walk
                query
                (fn [_query path-type path stage-or-join]
                  (cond
                    ;; ignore joins
                    (= path-type :lib.walk/join)
                    stage-or-join

                    ;; replace the second stage with multiple new stages
                    (= (last path) 1)
                    [{:lib/type :mbql.stage/mbql, :new-stage 0, :path path}
                     {:lib/type :mbql.stage/mbql, :new-stage 1, :path path}
                     {:lib/type :mbql.stage/mbql, :new-stage 2, :path path}]

                    :else
                    (assoc stage-or-join :path path)))))))
      (testing "lib.walk/walk-stages — only stage events, no query-like events, so no `:path` assoc on joins or root"
        (is (= {:stages [{:lib/type       :mbql.stage/mbql
                          :joins          [{:stages [{:lib/type    :mbql.stage/mbql
                                                      :source-card 1
                                                      :path        [:stages 0 :joins 0 :stages 0]}]}]
                          :path           [:stages 0]
                          :original-stage 0}
                         {:lib/type :mbql.stage/mbql, :new-stage 0, :path [:stages 1]}
                         {:lib/type :mbql.stage/mbql, :new-stage 1, :path [:stages 1]}
                         {:lib/type :mbql.stage/mbql, :new-stage 2, :path [:stages 1]}
                         {:lib/type :mbql.stage/mbql, :original-stage 2, :path [:stages 4]}]}
               (lib.walk/walk-stages
                query
                (fn [_query path stage]
                  (if (= (last path) 1)
                    [{:lib/type :mbql.stage/mbql, :new-stage 0, :path path}
                     {:lib/type :mbql.stage/mbql, :new-stage 1, :path path}
                     {:lib/type :mbql.stage/mbql, :new-stage 2, :path path}]
                    (assoc stage :path path))))))))))

(deftest ^:parallel return-multiple-joins-test
  (testing "If walk fn returns multiple stages, splice them in to replace the stage. Subsequent calls should see correct path."
    (let [query {:stages [{:lib/type :mbql.stage/mbql
                           :joins    [{:stages        [{:lib/type :mbql.stage/mbql}]
                                       :original-join 0}
                                      {:stages        [{:lib/type :mbql.stage/mbql}]
                                       :original-join 1}
                                      {:stages        [{:lib/type :mbql.stage/mbql}]
                                       :original-join 2}]}]}]
      (is (= {:stages [{:lib/type :mbql.stage/mbql
                        :joins    [{:stages        [{:lib/type :mbql.stage/mbql
                                                     :path     [:stages 0 :joins 0 :stages 0]}]
                                    :original-join 0
                                    :path          [:stages 0 :joins 0]}
                                   {:stages   [{:lib/type :mbql.stage/mbql}]
                                    :new-join 0
                                    :path     [:stages 0 :joins 1]}
                                   {:stages   [{:lib/type :mbql.stage/mbql}]
                                    :new-join 1
                                    :path     [:stages 0 :joins 1]}
                                   {:stages        [{:lib/type :mbql.stage/mbql
                                                     :path     [:stages 0 :joins 3 :stages 0]}]
                                    :original-join 2
                                    :path          [:stages 0 :joins 3]}]
                        :path     [:stages 0]}]
              :path   []}
             (lib.walk/walk
              query
              (fn [_query path-type path stage-or-join]
                (if (and (= path-type :lib.walk/join) (= path [:stages 0 :joins 1]))
                  [{:stages   [{:lib/type :mbql.stage/mbql}]
                    :new-join 0
                    :path     path}
                   {:stages   [{:lib/type :mbql.stage/mbql}]
                    :new-join 1
                    :path     path}]
                  (assoc stage-or-join :path path)))))))))

(deftest ^:parallel path-schema-test
  (are [path] (mr/validate ::lib.walk/path path)
    [:stages 0]
    [:stages 0 :joins 1]
    [:stages 0 :joins 1 :stages 0]
    [:stages 0 :joins 1 :stages 0 :joins 2]
    [:stages 0 :joins 1 :stages 0 :joins 2 :stages 0])
  (are [path] (not (mr/validate ::lib.walk/path path))
    []
    [:stages]
    [:stages 0 :stages 0]
    [:stages -1]
    [:stages 0 :joins]
    [:stages 0 :joins -1]
    [:stages 0 :joins 0 :joins 0]
    [:joins]
    [:joins 0]))

(deftest ^:parallel walk-clauses-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                  (lib/filter (lib/and
                               (lib/> (meta/field-metadata :venues :id) 50)
                               (lib/< (meta/field-metadata :venues :id) 60))))
        calls (atom [])]
    (is (=? {:stages [{:filters [[:and {}
                                  [:> {}
                                   [:field {} (meta/id :venues :id)]
                                   [:value {:lib/uuid "00000000-0000-0000-0000-000000000000"} 50]]
                                  [:< {}
                                   [:field {} (meta/id :venues :id)]
                                   60]]]}]}
            (lib.walk/walk-clauses
             query
             (fn [_query _path-type _stage-or-join-path clause]
               (swap! calls conj clause)
               (if (= clause 50)
                 [:value {:lib/uuid "00000000-0000-0000-0000-000000000000"} 50]
                 clause)))))
    (is (=? [;; recursing into `>`
             (meta/id :venues :id)
             [:field {} (meta/id :venues :id)]
             50
             [:> {}
              [:field {} (meta/id :venues :id)]
              [:value {:lib/uuid "00000000-0000-0000-0000-000000000000"} 50]]
             ;; recursing into `<`
             (meta/id :venues :id)
             [:field
              {}
              (meta/id :venues :id)]
             60
             [:< {}
              [:field
               {}
               (meta/id :venues :id)]
              60]
             ;; `:filters`
             [:and {}
              [:> {}
               [:field {} (meta/id :venues :id)]
               [:value {:lib/uuid "00000000-0000-0000-0000-000000000000"} 50]]
              [:< {}
               [:field {} (meta/id :venues :id)]
               60]]]
            @calls))))

(deftest ^:parallel walk-clauses-join-conditions-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                  (lib/join (meta/table-metadata :categories)))]
    (is (=? {:stages [{:joins [{:alias      "Categories"
                                :conditions [[:=
                                              {}
                                              [:field {} (meta/id :venues :category-id)]
                                              [:field {:join-alias "Categories"} (meta/id :categories :id)]]]}]}]}
            query))
    (is (=? {:stages [{:joins [{:alias      "Categories"
                                :conditions [[:=
                                              {}
                                              [:field {} "CATEGORY_ID"]
                                              [:field {:join-alias "Categories"} "ID"]]]}]}]}
            (lib.walk/walk-clauses
             query
             (fn [query _path-type _stage-or-join-path clause]
               (match/match-one clause
                 [:field opts id]
                 (let [col (lib.metadata/field query id)]
                   [:field (merge (select-keys col [:base-type]) opts) (:name col)])

                 _ nil)))))))

(deftest ^:parallel walk-clauses-identity-test
  (testing "If we don't update any clauses then we should return the original query"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                    (lib/filter (lib/and
                                 (lib/> (meta/field-metadata :venues :id) 50)
                                 (lib/< (meta/field-metadata :venues :id) 60))))]
      (doseq [f [(fn [_query _path-type _stage-or-join-path clause]
                   clause)
                 ;; check that we support `f` returning no clause (treat this the same as returning the original clause)
                 (constantly nil)]]
        (is (identical? query (lib.walk/walk-clauses query f)))))))

(deftest ^:parallel walk-clauses-case-test
  (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :checkins))
                  (lib/aggregate (lib/sum (lib/case [[(lib/between
                                                       (meta/field-metadata :checkins :date)
                                                       "2018-09-01"
                                                       "2018-09-30")
                                                      false]]
                                            false))))]
    (testing "No changes should return the original query (same object)"
      (is (identical? query
                      (lib.walk/walk-clauses query (constantly nil)))))
    (let [calls (atom [])]
      (is (=? [:SUM {}
               [:CASE {}
                [[[:BETWEEN {}
                   [:FIELD {} pos-int?]
                   "2018-09-01"
                   "2018-09-30"]
                  false]]
                false]]
              (-> query
                  (lib.walk/walk-clauses
                   (fn [_query _path-type _stage-or-join-path clause]
                     (swap! calls conj clause)
                     (when (vector? clause)
                       (update clause 0 (comp keyword u/upper-case-en name)))))
                  :stages
                  first
                  :aggregation
                  first)))
      (is (=? [;; sum => case => if-then-pairs => if expr (between) => field => arg
               (meta/id :checkins :date)
               ;; sum => case => if-then-pairs => if expr (between) => field
               [:field {} (meta/id :checkins :date)]
               ;; sum => case => if-then-pairs => if expr (between) => other args
               "2018-09-01"
               "2018-09-30"
               ;; sum => case => if-then-pairs => if expr (between)
               [:between {} [:FIELD {} (meta/id :checkins :date)] "2018-09-01" "2018-09-30"]
               ;; sum => case => if-then-pairs => then expr (false)
               false
               ;; sum => case => default
               false
               ;; sum => case
               [:case {}
                [[[:BETWEEN {}
                   [:FIELD {} pos-int?]
                   "2018-09-01"
                   "2018-09-30"]
                  false]]
                false]
               ;; sum
               [:sum {}
                [:CASE {}
                 [[[:BETWEEN {}
                    [:FIELD {} pos-int?]
                    "2018-09-01"
                    "2018-09-30"]
                   false]]
                 false]]]
              @calls)))))

(deftest ^:parallel walk-query-likes-test
  (testing "walk-query-likes visits every query-like in the tree, children before parents"
    (let [query {:ctes   [{:cte-name "c"
                           :query    {:set-operation
                                      {:op :union-all
                                       :branches [{:stages [{:source-table 1}]}
                                                  {:stages [{:source-table 2}]}]}}}]
                 :stages [{:source-cte "c"
                           :joins      [{:stages [{:source-table 3}]}]}]}
          visited (atom [])]
      (lib.walk/walk-query-likes query (fn [_ path] (swap! visited conj path) nil))
      (is (= [;; CTE body's branches visited before the CTE body itself.
              [:ctes 0 :query :set-operation :branches 0]
              [:ctes 0 :query :set-operation :branches 1]
              [:ctes 0 :query]
              ;; Join body visited before the outer.
              [:stages 0 :joins 0]
              []]
             @visited))))
  (testing "f returning a transformed query-like writes it back at its path"
    (let [query {:stages [{:source-table 1}]}]
      (is (= {:stages [{:source-table 1}]
              :tagged-root? true}
             (lib.walk/walk-query-likes query
                                        (fn [q path]
                                          (when (= path [])
                                            (assoc q :tagged-root? true))))))))
  (testing "(reduced v) short-circuits and returns v unwrapped"
    (let [query {:stages [{:source-table 1
                           :joins [{:stages [{:source-table 2}]}]}]}]
      (is (= :found
             (lib.walk/walk-query-likes query
                                        (fn [_ path]
                                          (when (= path [:stages 0 :joins 0])
                                            (reduced :found)))))))))

(deftest ^:parallel splice-queries-test
  (let [spliced  (reduce lib/wrap-as-cte (lib.tu/venues-query) ["a" "b"])
        checkins (lib/query meta/metadata-provider (meta/table-metadata :checkins))
        splice   (fn [query]
                   (lib.walk/splice-queries
                    query
                    (fn [_query _path stage]
                      (when (= (:source-table stage) (meta/id :checkins))
                        (update (lib.util/fresh-uuids-preserving-refs spliced)
                                :stages conj (dissoc stage :source-table))))))]
    (doseq [[label query cte-names]
            [["a stage of the query"           checkins                                             ["a" "b"]]
             ["the body of a CTE"              (lib/wrap-as-cte checkins "c")                       ["c" "a" "b"]]
             ["a CTE named like a spliced CTE" (lib/wrap-as-cte checkins "a")                       ["a" "a" "b"]]
             ["a joined query"                 (lib/join (lib.tu/venues-query)
                                                         (lib/join-clause checkins [(lib/= 1 1)]))  ["a" "b"]]
             ["the branches of a query"        (lib/union-all [checkins checkins])                  ["a" "b" "a" "b"]]]]
      (testing (str "the CTEs of a spliced query move to the root when it replaces " label)
        (let [result (splice query)]
          (is (mr/validate ::lib.schema/query result))
          (is (= cte-names (mapv :cte-name (lib/ctes result))))
          (is (not (contains? (lib.walk.util/all-source-table-ids result) (meta/id :checkins)))))))
    (testing "a query in which no stage is replaced does not change"
      (let [query (lib.tu/venues-query)]
        (is (= query (splice query)))))))
