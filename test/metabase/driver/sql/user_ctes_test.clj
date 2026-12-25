(ns ^:mb/driver-tests metabase.driver.sql.user-ctes-test
  "End-to-end compile + run tests for user-declared CTEs on the MBQL 5 query."
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as nb]
   [metabase.query-processor :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]))

(deftest ^:parallel assign-cte-names-walks-set-operation-branches-test
  (let [branch (fn [] (lib/append-stage (lib.tu/venues-query)))
        set-operation (lib/union-all [(branch) (branch)])]
    (testing "stages inside each set-operation branch get ::cte-name assigned"
      ;; Two branches × first compiled stage per branch = at least 2 named stages.
      (is (<= 2 (count (filter ::sql.qp/cte-name
                               (#'sql.qp/all-stages (#'sql.qp/assign-cte-names set-operation)))))))))

(deftest ^:parallel all-stages-collection-test
  (let [venues lib.tu/venues-query]
    (testing "top-level stages + their joins' stages"
      ;; 1 outer stage + 1 stage inside a join = 2 reachable stages.
      (let [q    (venues)
            j    (venues)
            join (lib/join-clause j
                                  [(lib/= (first (lib/orderable-columns q))
                                          (first (lib/orderable-columns j)))])
            q    (lib/join q join)]
        (is (= 2 (count (#'sql.qp/all-stages q))))))
    (testing "stages inside a CTE body"
      ;; wrap-as-cte makes an outer stage reading the CTE; the CTE body has 1 stage.
      (let [q (lib/wrap-as-cte (venues) "venues_cte")]
        (is (= 2 (count (#'sql.qp/all-stages q))))))
    (testing "stages inside a set-operation branch"
      ;; 0 outer stages (set-operation has no :stages) + 1 stage per branch = 2 reachable stages.
      (let [q (lib/union-all [(venues) (venues)])]
        (is (= 2 (count (#'sql.qp/all-stages q))))))))

(deftest ^:parallel all-user-ctes-collection-test
  (let [cte (fn [cte-name & {:keys [ctes stages set-operation]}]
              {:lib/type :mbql/cte
               :lib/uuid cte-name       ; unique in this test
               :cte-name cte-name
               :query    (cond-> {:lib/type :mbql/query}
                           stages        (assoc :stages stages)
                           ctes          (assoc :ctes ctes)
                           set-operation (assoc :set-operation set-operation))})
        q (fn [& {:keys [ctes stages set-operation]}]
            (cond-> {}
              ctes          (assoc :ctes ctes)
              stages        (assoc :stages stages)
              set-operation (assoc :set-operation set-operation)))
        all-user-ctes @#'sql.qp/all-user-ctes]
    (testing "flat list of top-level CTEs is discovered"
      (let [a (cte "a")
            b (cte "b")]
        (is (= #{"a" "b"}
               (set (map :cte-name (all-user-ctes (q :ctes [a b]))))))))
    (testing "CTEs nested inside another CTE's body are discovered"
      (let [inner (cte "inner")
            outer (cte "outer" :ctes [inner])]
        (is (= #{"inner" "outer"}
               (set (map :cte-name (all-user-ctes (q :ctes [outer]))))))))
    (testing "transitive nesting is discovered"
      (let [z (cte "z")
            y (cte "y" :ctes [z])
            x (cte "x" :ctes [y])]
        (is (= #{"z" "y" "x"}
               (set (map :cte-name (all-user-ctes (q :ctes [x]))))))))
    (testing "CTEs attached to joins in the top stages are discovered"
      (let [in-join (cte "in_join")
            stages  [{:joins [{:lib/type :mbql/join, :ctes [in-join]}]}]]
        (is (= ["in_join"]
               (mapv :cte-name (all-user-ctes (q :stages stages)))))))
    (testing "CTEs attached to joins inside a CTE body are discovered"
      (let [deep        (cte "deep")
            body-stages [{:joins [{:lib/type :mbql/join, :ctes [deep]}]}]
            parent      (cte "parent" :stages body-stages)]
        (is (= #{"deep" "parent"}
               (set (map :cte-name (all-user-ctes (q :ctes [parent]))))))))
    (testing "duplicate uuid reached via multiple paths appears once"
      (let [shared (cte "shared")
            branch (cte "branch" :ctes [shared]) ; shared via body of branch (deepest)
            stages [{:joins [{:lib/type :mbql/join, :ctes [shared]}]}]]
        (is (= #{"shared" "branch"}
               (set (map :cte-name (all-user-ctes (q :ctes [branch] :stages stages))))))))
    (testing "CTEs inside a set-operation branch's body are discovered"
      (let [in-branch (cte "in_branch")
            branch-1  (q :ctes [in-branch] :stages [{:source-cte "in_branch"}])
            branch-2  (q :stages [])]
        (is (= ["in_branch"]
               (mapv :cte-name
                     (all-user-ctes (q :set-operation {:op :union-all, :branches [branch-1 branch-2]})))))))))

(deftest ^:parallel wrap-as-cte-compile-and-run-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
    (let [mp     (mt/metadata-provider)
          venues (lib.metadata/table mp (mt/id :venues))
          base   (lib/query mp venues)
          query  (lib/wrap-as-cte base "venues_cte")]
      (testing "a single wrap-as-cte compiles to a WITH clause and runs correctly"
        (mt/with-native-query-testing-context query
          (let [native (-> query qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_venues_cte[\"`]?\s+AS" native)))
          (is (= (count (mt/rows (qp/process-query base)))
                 (count (mt/rows (qp/process-query query))))))))))

(deftest ^:parallel aggregation-in-cte-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
    (let [mp        (mt/metadata-provider)
          checkins  (lib.metadata/table mp (mt/id :checkins))
          base      (lib/query mp checkins)
          venue-id  (nb/find-col-with-spec base (lib/visible-columns base)
                                           (:display-name checkins) "Venue ID")
          counts    (-> base
                        (lib/breakout venue-id)
                        (lib/aggregate (lib/count))
                        (lib/wrap-as-cte "venue_counts"))
          count-col (nb/find-col-with-spec counts (lib/visible-columns counts)
                                           "venue_counts" "Count")
          popular   (lib/filter counts (lib/>= count-col 10))]
      (testing "a CTE body with breakout + aggregate, then filter on the aggregated column"
        (mt/with-native-query-testing-context popular
          (let [native (-> popular qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_venue_counts[\"`]?\s+AS" native))
            (is (re-find #"(?i)GROUP\s+BY" native))
            (is (re-find #"(?i)>=\s*10" native)))
          (let [rows (mt/rows (qp/process-query popular))]
            (is (every? #(>= (second %) 10) rows))))))))

(deftest ^:parallel join-cte-from-main-test
  (testing "the scope_actors pattern: main query FROMs venues, joins a CTE"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
      (let [mp        (mt/metadata-provider)
            venues    (lib.metadata/table mp (mt/id :venues))
            checkins  (lib.metadata/table mp (mt/id :checkins))
            ;; CTE body: distinct venue IDs that have at least one checkin
            cte-body  (let [base (lib/query mp checkins)
                            vid  (nb/find-col-with-spec base (lib/visible-columns base)
                                                        (:display-name checkins) "Venue ID")]
                        (-> base (lib/breakout vid)))
            cte-query (lib/wrap-as-cte cte-body "checked_in_venues")
            main      (lib/query mp venues)
            venue-id  (nb/find-col-with-spec main (lib/visible-columns main) (:display-name venues) "ID")
            cte-vid   (nb/find-col-with-spec cte-query (lib/visible-columns cte-query)
                                             "checked_in_venues" "Venue ID")
            joined    (lib/join main (-> (lib/join-clause cte-query [(lib/= venue-id cte-vid)])
                                         (lib/with-join-alias "c")))]
        (mt/with-native-query-testing-context joined
          (let [native (-> joined qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_checked_in_venues[\"`]?\s+AS" native))
            (is (re-find #"(?i)JOIN\s+[\"`]?checked_in_venues[\"`]?|JOIN\s*\(" native)))
          ;; test-data venues has 100 rows; every venue appears in checkins
          (is (= 100 (count (mt/rows (qp/process-query joined))))))))))

(deftest ^:parallel multi-stage-join-reads-cte-test
  (testing "a join with two stages, whose first stage reads a CTE, is declared after the CTE"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
      (let [mp        (mt/metadata-provider)
            venues    (lib.metadata/table mp (mt/id :venues))
            checkins  (lib.metadata/table mp (mt/id :checkins))
            cte-query (lib/wrap-as-cte (lib/query mp checkins) "checkins_cte")
            cte-vid   (nb/find-col-with-spec cte-query (lib/visible-columns cte-query) "checkins_cte" "Venue ID")
            counts    (as-> cte-query q
                        (lib/aggregate q (lib/count))
                        (lib/breakout q cte-vid)
                        (lib/append-stage q)
                        (lib/filter q (lib/>= (second (lib/visible-columns q)) 1)))
            main      (assoc (lib/query mp venues) :ctes (:ctes cte-query))
            venue-id  (nb/find-col-with-spec main (lib/visible-columns main) (:display-name venues) "ID")
            joined    (lib/join main (-> (lib/join-clause counts
                                                          [(lib/= venue-id (first (lib/returned-columns counts)))])
                                         (dissoc :ctes)
                                         (lib/with-join-alias "c")))]
        (mt/with-native-query-testing-context joined
          ;; test-data venues has 100 rows; every venue appears in checkins
          (is (= 100 (count (mt/rows (qp/process-query joined))))))))))

(deftest ^:parallel events-base-shape-test
  (testing "analysis shape: base CTE filters events, main query breakouts + aggregates"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
      (let [mp         (mt/metadata-provider)
            checkins   (lib.metadata/table mp (mt/id :checkins))
            ;; CTE body: events for a single user — "events_base" pattern
            cte-query  (let [base    (lib/query mp checkins)
                             user-id (nb/find-col-with-spec base (lib/visible-columns base)
                                                            (:display-name checkins) "User ID")]
                         (-> base
                             (lib/filter (lib/= user-id 1))
                             (lib/wrap-as-cte "events_base")))
            venue-id   (nb/find-col-with-spec cte-query (lib/visible-columns cte-query)
                                              "events_base" "Venue ID")
            aggregated (-> cte-query
                           (lib/breakout venue-id)
                           (lib/aggregate (lib/count)))]
        (mt/with-native-query-testing-context aggregated
          (let [native (-> aggregated qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_events_base[\"`]?\s+AS" native))
            (is (re-find #"(?i)GROUP\s+BY" native)))
          ;; test-data: user 1 has 31 checkins across 29 distinct venues. Coerce numeric columns so Oracle's
          ;; BigDecimal results compare equal to the integer expectations.
          (let [rows (mt/formatted-rows [int int] (qp/process-query aggregated))]
            (is (= 29 (count rows)))
            (is (= 31 (transduce (map second) + rows)))))))))

(deftest ^:parallel source-card-in-cte-body-test
  (testing "a CTE body that reads from a saved Card (source-card inside the CTE's query)"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
      (let [card-id   1
            base-mp   (mt/metadata-provider)
            venues    (lib.metadata/table base-mp (mt/id :venues))
            price     (nb/find-col-with-spec (lib/query base-mp venues)
                                             (lib/visible-columns (lib/query base-mp venues))
                                             (:display-name venues) "Price")
            card-q    (-> (lib/query base-mp venues)
                          (lib/filter (lib/= price 4)))
            mp        (lib/composed-metadata-provider
                       (lib.tu/mock-metadata-provider
                        {:cards [{:id            card-id
                                  :name          "price=4"
                                  :database-id   (mt/id)
                                  :dataset-query card-q}]})
                       base-mp)
            from-card (lib/query mp (lib.metadata/card mp card-id))
            cte-query (lib/wrap-as-cte from-card "card_cte")]
        (mt/with-native-query-testing-context cte-query
          (let [native (-> cte-query qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_card_cte[\"`]?\s+AS" native)))
          ;; test-data has 6 venues with price = 4
          (is (= 6 (count (mt/rows (qp/process-query cte-query))))))))))

(deftest ^:parallel remapped-column-in-cte-body-test
  (testing "a CTE body against a table with a remapped column still decorates results downstream"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
      (let [mp     (-> (mt/metadata-provider)
                       (lib.tu/remap-metadata-provider
                        (mt/id :venues :category_id)
                        (qp.test-util/field-values-from-def defs/test-data "categories" "name")))
            venues (lib.metadata/table mp (mt/id :venues))
            base   (lib/query mp venues)
            cte-q  (lib/wrap-as-cte base "venues_remapped")
            cat-id (nb/find-col-with-spec cte-q (lib/breakoutable-columns cte-q)
                                          "venues_remapped" "Category ID")
            counts (-> cte-q
                       (lib/breakout cat-id)
                       (lib/aggregate (lib/count)))]
        (mt/with-native-query-testing-context counts
          (let [result (qp/process-query counts)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_venues_remapped[\"`]?\s+AS"
                         (-> result :data :native_form :query)))
            ;; remap decorates the result with a third column carrying the display values
            (is (= 3 (count (:cols (:data result)))))
            (is (= "Category ID [internal remap]" (:name (nth (:cols (:data result)) 2))))
            ;; test-data's category_id = 2 is "American" and matches 8 venues. Normalize numeric types across
            ;; drivers — Oracle, for instance, returns BigDecimal for Long columns.
            (is (some #{[2 8 "American"]}
                      (mt/formatted-rows [int int str] result)))))))))

(deftest ^:parallel scope-actors-pattern-test
  (testing "two-CTE analytics shape: events_base + scope_actors derived from it, both referenced from main"
    (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
      (let [mp         (mt/metadata-provider)
            checkins   (lib.metadata/table mp (mt/id :checkins))
            ;; Build up through two wrap-as-cte calls, then switch source back to events_base and join scope_actors.
            with-sa    (-> (lib/query mp checkins)
                           (lib/wrap-as-cte "events_base"))
            events     (last (lib/ctes with-sa))
            user-id    (nb/find-col-with-spec with-sa (lib/breakoutable-columns with-sa)
                                              "events_base" "User ID")
            with-sa    (-> with-sa
                           (lib/breakout user-id)
                           (lib/aggregate (lib/count))
                           ;; new stage so the filter becomes HAVING on the grouped stage
                           lib/append-stage)
            count-col  (nb/find-col-with-spec with-sa (lib/filterable-columns with-sa)
                                              "Summaries" "Count")
            with-sa    (-> with-sa
                           (lib/filter (lib/>= count-col 70))
                           (lib/wrap-as-cte "scope_actors"))
            actors     (last (lib/ctes with-sa))
            ;; Main stage: reads events_base, joined to scope_actors by user_id.
            with-sa    (lib/with-source-cte with-sa events)
            sa-user-id (nb/find-col-with-spec with-sa (lib/returned-columns with-sa actors)
                                              "scope_actors" "User ID")
            eb-user-id (nb/find-col-with-spec with-sa (lib/filterable-columns with-sa)
                                              "events_base" "User ID")
            main       (lib/join with-sa (-> (lib/join-clause actors [(lib/= eb-user-id sa-user-id)])
                                             (lib/with-join-strategy :inner-join)))]
        (mt/with-native-query-testing-context main
          (let [native (-> main qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_events_base[\"`]?\s+AS" native))
            (is (re-find #"(?i)[\"`]?__mb_cte_scope_actors[\"`]?\s+AS" native)))
          ;; INNER JOIN with scope_actors restricts to checkins from users with >= 70 events.
          ;; In test-data, 9 of 15 users clear 70 checkins, contributing 677 of the 1000 total rows.
          (is (= 677 (count (mt/rows (qp/process-query main))))))))))

(deftest ^:parallel chained-wrap-as-cte-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
    (let [mp             (mt/metadata-provider)
          venues         (lib.metadata/table mp (mt/id :venues))
          base           (lib/query mp venues)
          price          (nb/find-col-with-spec base (lib/visible-columns base) (:display-name venues) "Price")
          price=4        (-> base (lib/filter (lib/= price 4)))
          cat            (nb/find-col-with-spec price=4 (lib/visible-columns price=4)
                                                (:display-name venues) "Category ID")
          cat=4          (-> price=4 (lib/filter (lib/= cat 4)))
          expensive      (-> price=4 (lib/wrap-as-cte "expensive"))
          price-then-cat (-> expensive
                             (lib/filter (lib/= (nb/find-col-with-spec
                                                 expensive (lib/visible-columns expensive)
                                                 "expensive" "Category ID")
                                                4))
                             (lib/wrap-as-cte "expensive_cat_4"))]
      (testing "two chained CTEs compile and the result matches the non-CTE equivalent"
        (mt/with-native-query-testing-context price-then-cat
          (let [native (-> price-then-cat qp/process-query :data :native_form :query)]
            (is (re-find #"(?i)WITH\s+[\"`]?__mb_cte_expensive[\"`]?" native))
            (is (re-find #"(?i)[\"`]?__mb_cte_expensive_cat_4[\"`]?\s+AS" native)))
          (is (= (count (mt/rows (qp/process-query cat=4)))
                 (count (mt/rows (qp/process-query price-then-cat))))))))))

(defn- row-count [query]
  (count (mt/rows (qp/process-query query))))

(deftest ^:parallel cte-named-like-a-table-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
    (testing "a CTE with the name of a table does not hide the table (QUE-1509)"
      (let [mp         (mt/metadata-provider)
            venues     (lib.metadata/table mp (mt/id :venues))
            categories (lib/query mp (lib.metadata/table mp (mt/id :categories)))]
        (testing "from the body of the CTE"
          (is (= 100 (row-count (lib/wrap-as-cte (lib/query mp venues) (:name venues))))))
        (testing "from a join"
          (let [query (lib/wrap-as-cte categories (:name venues))
                id    (nb/find-col-with-spec query (lib/visible-columns query) {:is-main-group true} "ID")]
            (is (= 100 (row-count (lib/join query (lib/join-clause
                                                   venues
                                                   [(lib/= id (lib.metadata/field mp (mt/id :venues :category_id)))]
                                                   :inner-join)))))))))))

(deftest ^:parallel cte-named-like-a-table-in-another-branch-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all], :+parent :sql})
    (testing "a CTE in one branch does not hide the table with its name from another branch (QUE-1509)"
      (let [mp     (mt/metadata-provider)
            venues (lib.metadata/table mp (mt/id :venues))
            ids    (fn [table-key]
                     (lib/with-fields (lib/query mp (lib.metadata/table mp (mt/id table-key)))
                       [(lib.metadata/field mp (mt/id table-key :id))]))]
        ;; 75 categories and 100 venues
        (is (= 175 (row-count (-> (lib/union-all [(lib/wrap-as-cte (ids :categories) (:name venues))
                                                  (ids :venues)])
                                  (lib/wrap-as-cte "both")))))))))

(deftest ^:parallel card-with-ctes-as-source-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :set-operations/union-all :left-join]
                                             :+parent   :sql})
    (testing "a query can read a card whose query declares CTEs (QUE-1512)"
      (let [base-mp    (mt/metadata-provider)
            venue-ids  (fn [mp n]
                         (let [venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                               id     (lib.metadata/field mp (mt/id :venues :id))]
                           (-> venues
                               (lib/with-fields [id])
                               (lib/filter (lib/< id n)))))
            chain      (reduce lib/wrap-as-cte (venue-ids base-mp 4) ["a" "b"])
            mp         (qp.test-util/metadata-provider-with-cards-for-queries base-mp [chain])
            read-card  #(lib/query %1 (lib.metadata/card %1 %2))
            mp         (lib.tu/mock-metadata-provider
                        mp
                        {:cards [{:id            2
                                  :name          "Card 2"
                                  :database-id   (mt/id)
                                  :dataset-query (lib/wrap-as-cte (read-card mp 1) "a")}]})
            card       (read-card mp 1)
            id         (comp first lib/returned-columns)
            join-on-id (fn [query joined]
                         (lib/join query (-> (lib/join-clause joined [(lib/= (id query) (id joined))] :inner-join)
                                             (lib/with-join-fields :none))))
            ids        #(sort (map first (mt/formatted-rows [int] (qp/process-query %))))]
        (doseq [[label query expected]
                [["as its source"                      card                                              [1 2 3]]
                 ["through another card"               (read-card mp 2)                                  [1 2 3]]
                 ["in a join"                          (join-on-id (venue-ids mp 6) card)                [1 2 3]]
                 ["twice"                              (join-on-id card card)                            [1 2 3]]
                 ["in a CTE named like the card's"     (lib/wrap-as-cte card "a")                        [1 2 3]]
                 (let [query (join-on-id (lib/wrap-as-cte (venue-ids mp 3) "a") card)]
                   ["joined to a CTE named like the card's" query                                        [1 2]])
                 (let [query (-> [card card (venue-ids mp 3)] lib/union-all (lib/wrap-as-cte "u"))
                       ids [1 1 1 2 2 2 3 3]]
                   ["in branches of a set-operation"     query                                           ids])]]
          (testing label
            (is (= expected (ids query)))))
        (testing "a card can be joined to a query that has the card's CTE with another body"
          ;; as when the query was made from a copy of the card's query
          (doseq [[n expected] {3 [1 2], 6 [1 2 3]}
                  :let [edited (assoc-in (lib/query mp chain) [:ctes 0 :query]
                                         (select-keys (venue-ids mp n) [:lib/type :stages]))]]
            (testing (str "that returns the venues with an ID below " n)
              (is (= expected (ids (join-on-id card edited))))
              (is (= expected (ids (join-on-id edited card)))))))))))

(deftest ^:parallel metric-on-card-with-ctes-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes], :+parent :sql})
    (testing "a query on a card whose query declares a CTE can use a metric on that card"
      (let [base-mp  (mt/metadata-provider)
            venues   (lib/query base-mp (lib.metadata/table base-mp (mt/id :venues)))
            with-cte (lib/wrap-as-cte venues "a")
            mp       (qp.test-util/metadata-provider-with-cards-for-queries base-mp [with-cte])
            metric   (lib/aggregate (lib/query mp (lib.metadata/card mp 1)) (lib/count))
            mp       (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id 2, :name "Venues", :type :metric, :database-id (mt/id), :dataset-query metric}]})
            query    (lib/aggregate (lib/query mp (lib.metadata/card mp 1)) (lib.metadata/metric mp 2))]
        (is (= [[100]] (mt/formatted-rows [int] (qp/process-query query))))))))
