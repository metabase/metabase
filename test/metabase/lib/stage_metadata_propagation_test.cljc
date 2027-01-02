(ns metabase.lib.stage-metadata-propagation-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.card :as lib.card]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.result-metadata :as result-metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.types.isa :as lib.types.isa]))

#?(:cljs
   (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(defn- col-by-alias
  [cols desired-or-source-alias]
  (m/find-first (fn [col]
                  (or (= (:lib/desired-column-alias col) desired-or-source-alias)
                      (= (:lib/source-column-alias col) desired-or-source-alias)
                      (= (:name col) desired-or-source-alias)))
                cols))

(defn- long-display-names
  [query]
  (mapv #(lib/display-name query -1 % :long) (lib/returned-columns query)))

(deftest ^:parallel nested-joins-replace-inner-join-prefix-test
  (let [base-mp     meta/metadata-provider
        inner-query (-> (lib/query base-mp (meta/table-metadata :orders))
                        (lib/join (-> (lib/join-clause
                                       (meta/table-metadata :products)
                                       [(lib/= (meta/field-metadata :orders :product-id)
                                               (meta/field-metadata :products :id))])
                                      (lib/with-join-alias "Sparrow")
                                      (lib/with-join-fields :none)))
                        (as-> $q
                              (let [vis         (lib/visible-columns $q)
                                    order-id    (m/find-first #(= (:id %) (meta/id :orders :id)) vis)
                                    prod-title  (m/find-first #(and (= (:lib/join-alias %) "Sparrow")
                                                                    (= (:name %) "TITLE"))
                                                              vis)
                                    prod-date   (-> (m/find-first #(and (= (:lib/join-alias %) "Sparrow")
                                                                        (= (:name %) "CREATED_AT"))
                                                                  vis)
                                                    (lib/with-temporal-bucket :month))
                                    people-name (m/find-first #(and (= (:fk-field-id %) (meta/id :orders :user-id))
                                                                    (= (:name %) "NAME"))
                                                              vis)]
                                (lib/with-fields $q [order-id prod-title prod-date people-name]))))
        inner-rm    (result-metadata/returned-columns inner-query)]
    (testing "premise: inner query carries explicit and implicit join prefixes"
      (is (= ["ID"
              "Sparrow → Title"
              "Sparrow → Created At: Month"
              "User → Name"]
             (long-display-names inner-query))))
    (doseq [card-type [:question :model]]
      (testing (str "joining a " (name card-type) " replaces inner join prefixes with the outer join alias")
        (let [mp          (lib.tu/mock-metadata-provider
                           base-mp
                           {:cards [{:id              10
                                     :name            "Finch Nest"
                                     :database-id     (meta/id)
                                     :type            card-type
                                     :dataset-query   inner-query
                                     :result-metadata inner-rm}]})
              card        (lib.metadata/card mp 10)
              outer-query (-> (lib/query mp (meta/table-metadata :orders))
                              (lib/with-fields [(meta/field-metadata :orders :id)])
                              (as-> $q
                                    (let [rhs (col-by-alias (lib/join-condition-rhs-columns $q card nil nil) "ID")]
                                      (lib/join $q (-> (lib/join-clause
                                                        card
                                                        [(lib/= (meta/field-metadata :orders :id) rhs)])
                                                       (lib/with-join-alias "Flock")
                                                       (lib/with-join-fields :all))))))]
          (is (= ["ID"
                  "Flock → ID"
                  "Flock → Title"
                  "Flock → Created At: Month"
                  "Flock → Name"]
                 (long-display-names outer-query)))
          (testing "appending another stage and re-bucketing keeps single outer prefix and replaces temporal unit"
            (let [stage-2 (-> outer-query
                              lib/append-stage
                              (as-> $q
                                    (let [cols      (lib/breakoutable-columns $q)
                                          flock-dt  (-> (col-by-alias cols "Flock__Sparrow__CREATED_AT")
                                                        (lib/with-temporal-bucket :year))
                                          flock-ttl (col-by-alias cols "Flock__Sparrow__TITLE")]
                                      (-> $q
                                          (lib/breakout flock-dt)
                                          (lib/breakout flock-ttl)
                                          (lib/aggregate (lib/count))))))]
              (is (= ["Flock → Created At: Year"
                      "Flock → Title"
                      "Count"]
                     (long-display-names stage-2))))))))))

(deftest ^:parallel rebucketing-and-rebinning-replace-previous-suffix-test
  (let [mp    meta/metadata-provider
        query (-> (lib/query mp (meta/table-metadata :orders))
                  (lib/breakout (-> (meta/field-metadata :orders :created-at)
                                    (lib/with-temporal-bucket :month)))
                  (lib/breakout (-> (meta/field-metadata :orders :total)
                                    (lib/with-binning {:strategy :num-bins, :num-bins 10})))
                  (lib/aggregate (lib/count))
                  lib/append-stage)]
    (testing "stage 1 refs carry neither :inherited-temporal-unit nor :lib/original-binning"
      (let [[created-col total-col] (lib/breakoutable-columns query)]
        (is (=? [:field {:inherited-temporal-unit (symbol "nil #_\"key is not present.\"")} "CREATED_AT"]
                (lib/ref created-col)))
        (is (=? [:field {:lib/original-binning (symbol "nil #_\"key is not present.\"")} "TOTAL"]
                (lib/ref total-col)))))
    (testing "re-bucketing and re-binning in stage 1 replace previous suffixes instead of stacking them"
      (let [stage-1 (let [[created-col total-col] (lib/breakoutable-columns query)]
                      (-> query
                          (lib/breakout (lib/with-temporal-bucket created-col :year))
                          (lib/breakout (lib/with-binning total-col {:strategy :num-bins, :num-bins 50}))
                          (lib/aggregate (lib/count))))]
        (is (= ["Created At: Year"
                "Total: 50 bins"
                "Count"]
               (long-display-names stage-1)))))
    (testing "extraction temporal unit keeps input column temporal for breakout-column while ref is :type/Integer"
      (let [created-col (meta/field-metadata :orders :created-at)
            extracted   (lib/with-temporal-bucket created-col :day-of-week)
            restored    (lib/with-temporal-bucket extracted nil)
            rebucketed  (lib/with-temporal-bucket extracted :quarter)
            bo-query    (lib/breakout (lib/query meta/metadata-provider (meta/table-metadata :orders)) extracted)
            bo-col      (lib/breakout-column bo-query (first (lib/breakouts bo-query)))]
        (is (= (:effective-type created-col) (:effective-type extracted)))
        (is (= :type/Integer (lib/type-of bo-query extracted)))
        (is (= :type/Integer (:effective-type (lib/options (lib/ref extracted)))))
        (is (lib.types.isa/temporal? bo-col))
        (is (= (:effective-type created-col) (:effective-type restored)))
        (is (= (:effective-type created-col) (:effective-type rebucketed)))))))

(deftest ^:parallel turning-question-into-model-preserves-display-names-test
  (let [base-mp    meta/metadata-provider
        base-query (-> (lib/query base-mp (meta/table-metadata :orders))
                       (lib/join (-> (lib/join-clause
                                      (meta/table-metadata :products)
                                      [(lib/= (meta/field-metadata :orders :product-id)
                                              (meta/field-metadata :products :id))])
                                     (lib/with-join-alias "Heron")
                                     (lib/with-join-fields :all)))
                       (lib/expression "Shifted At"
                                       (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                                             "America/New_York"
                                                             "UTC"))
                       (as-> $q
                             (let [vis       (lib/visible-columns $q)
                                   created   (-> (m/find-first #(= (:id %) (meta/id :orders :created-at)) vis)
                                                 (lib/with-temporal-bucket :month))
                                   total     (-> (m/find-first #(= (:id %) (meta/id :orders :total)) vis)
                                                 (lib/with-binning {:strategy :num-bins, :num-bins 10}))
                                   heron-cat (m/find-first #(and (= (:lib/join-alias %) "Heron")
                                                                 (= (:name %) "CATEGORY"))
                                                           vis)
                                   heron-prc (m/find-first #(and (= (:lib/join-alias %) "Heron")
                                                                 (= (:name %) "PRICE"))
                                                           vis)
                                   shifted   (-> (m/find-first #(= (:lib/expression-name %) "Shifted At") vis)
                                                 (lib/with-temporal-bucket :day))]
                               (-> $q
                                   (lib/breakout created)
                                   (lib/breakout total)
                                   (lib/breakout heron-cat)
                                   (lib/breakout shifted)
                                   (lib/aggregate (lib/max heron-prc))))))
        saved-rm   (result-metadata/returned-columns base-query)
        mp         (lib.tu/mock-metadata-provider
                    base-mp
                    {:cards [{:id              21
                              :name            "Bird Question"
                              :database-id     (meta/id)
                              :type            :question
                              :dataset-query   base-query
                              :result-metadata saved-rm}
                             {:id              22
                              :name            "Bird Model"
                              :database-id     (meta/id)
                              :type            :model
                              :dataset-query   base-query
                              :result-metadata saved-rm}]})
        q-card     (lib.metadata/card mp 21)
        m-card     (lib.metadata/card mp 22)]
    (testing "pass-through query on Question vs Model returns identical display names"
      (is (= ["Created At: Month"
              "Total: 10 bins"
              "Heron → Category"
              "Shifted At: Day"
              "Max of Heron → Price"]
             (long-display-names (lib/query mp q-card))
             (long-display-names (lib/query mp m-card)))))
    (testing "downstream re-bucketing and re-binning behave identically on Question and Model"
      (let [transform (fn [card]
                        (as-> (lib/query mp card) $q
                          (let [cols    (lib/breakoutable-columns $q)
                                created (lib/with-temporal-bucket (col-by-alias cols "CREATED_AT") :year)
                                total   (lib/with-binning (col-by-alias cols "TOTAL")
                                                          {:strategy :num-bins, :num-bins 50})
                                shifted (lib/with-temporal-bucket (col-by-alias cols "Shifted At") :month)]
                            (-> $q
                                (lib/breakout created)
                                (lib/breakout total)
                                (lib/breakout shifted)
                                (lib/aggregate (lib/count))))))]
        (is (= ["Created At: Year"
                "Total: 50 bins"
                "Shifted At: Month"
                "Count"]
               (long-display-names (transform q-card))
               (long-display-names (transform m-card))))))
    (testing "joining Question vs Model under an outer alias produces identical single-arrow names"
      (let [join-card (fn [card]
                        (-> (lib/query mp (meta/table-metadata :products))
                            (lib/with-fields [(meta/field-metadata :products :category)])
                            (as-> $q
                                  (let [rhs (col-by-alias (lib/join-condition-rhs-columns $q card nil nil)
                                                          "Heron__CATEGORY")]
                                    (lib/join $q (-> (lib/join-clause
                                                      card
                                                      [(lib/= (meta/field-metadata :products :category) rhs)])
                                                     (lib/with-join-alias "Rookery")
                                                     (lib/with-join-fields :all)))))))]
        (is (= ["Category"
                "Rookery → Created At: Month"
                "Rookery → Total: 10 bins"
                "Rookery → Category"
                "Rookery → Shifted At: Day"
                "Rookery → Max of Price"]
               (long-display-names (join-card q-card))
               (long-display-names (join-card m-card))))))))

(deftest ^:parallel model-custom-display-names-and-translated-suffixes-test
  (let [base-mp     meta/metadata-provider
        model-query (-> (lib/query base-mp (meta/table-metadata :orders))
                        (lib/join (-> (lib/join-clause
                                       (meta/table-metadata :products)
                                       [(lib/= (meta/field-metadata :orders :product-id)
                                               (meta/field-metadata :products :id))])
                                      (lib/with-join-alias "Products")
                                      (lib/with-join-fields :all)))
                        (as-> $q
                              (let [vis      (lib/visible-columns $q)
                                    created  (-> (m/find-first #(= (:id %) (meta/id :orders :created-at)) vis)
                                                 (lib/with-temporal-bucket :month))
                                    created2 (-> (m/find-first #(= (:id %) (meta/id :orders :created-at)) vis)
                                                 (lib/with-temporal-bucket :year))
                                    created3 (-> (m/find-first #(= (:id %) (meta/id :orders :created-at)) vis)
                                                 (lib/with-temporal-bucket :week))
                                    sub      (m/find-first #(= (:id %) (meta/id :orders :subtotal)) vis)
                                    prod-ttl (m/find-first #(and (= (:lib/join-alias %) "Products")
                                                                 (= (:name %) "TITLE"))
                                                           vis)
                                    prod-cat (m/find-first #(and (= (:lib/join-alias %) "Products")
                                                                 (= (:name %) "CATEGORY"))
                                                           vis)]
                                (-> $q
                                    (lib/breakout created)
                                    (lib/breakout created2)
                                    (lib/breakout created3)
                                    (lib/breakout sub)
                                    (lib/breakout prod-ttl)
                                    (lib/breakout prod-cat)
                                    (lib/aggregate (lib/count))))))
        renames     {"CREATED_AT"         "Keszites ideje: Honap"
                     "CREATED_AT_2"       "Keszites eve"
                     "CREATED_AT_3"       "Phase: Launch: Week"
                     "SUBTOTAL"           "Phase: Subtotal"
                     "Products__TITLE"    "Sparrow Title"
                     "Products__CATEGORY" "Avian → Category"}
        saved-rm    (mapv (fn [col]
                            (if-let [custom (get renames (:lib/desired-column-alias col))]
                              (-> col
                                  (assoc :display-name custom)
                                  (dissoc :lib/original-display-name :lib/original-join-display-name))
                              col))
                          (result-metadata/returned-columns model-query))
        mp          (lib.tu/mock-metadata-provider
                     base-mp
                     {:cards [{:id              31
                               :name            "Custom Bird Model"
                               :database-id     (meta/id)
                               :type            :model
                               :dataset-query   model-query
                               :result-metadata saved-rm}]})
        model-card  (lib.metadata/card mp 31)]
    (testing "Model's own underlying stage preserves exact user display names including colon-free renames"
      (let [underlying (lib.card/card->underlying-query mp model-card)]
        (is (= ["Keszites ideje: Honap"
                "Keszites eve"
                "Phase: Launch: Week"
                "Phase: Subtotal"
                "Sparrow Title"
                "Avian → Category"
                "Count"]
               (mapv :display-name (lib/returned-columns underlying))))))
    (testing "downstream re-bucketing peels translated or colon-containing bucketing suffixes cleanly"
      (let [downstream (as-> (lib/query mp model-card) $q
                         (let [cols (lib/breakoutable-columns $q)]
                           (-> $q
                               (lib/breakout (lib/with-temporal-bucket (col-by-alias cols "CREATED_AT") :year))
                               (lib/breakout (lib/with-temporal-bucket (col-by-alias cols "CREATED_AT_2") :quarter))
                               (lib/breakout (lib/with-temporal-bucket (col-by-alias cols "CREATED_AT_3") :year))
                               (lib/breakout (col-by-alias cols "SUBTOTAL"))
                               (lib/breakout (col-by-alias cols "Products__TITLE"))
                               (lib/breakout (col-by-alias cols "Products__CATEGORY"))
                               (lib/aggregate (lib/count)))))]
        (is (= ["Keszites ideje: Year"
                "Keszites eve: Quarter"
                "Phase: Launch: Year"
                "Phase: Subtotal"
                "Sparrow Title"
                "Avian → Category"
                "Count"]
               (long-display-names downstream)))))
    (testing "joining the Model under an outer alias prefixes cleared-join and custom-join columns with single arrow"
      (let [joined (-> (lib/query mp (meta/table-metadata :products))
                       (lib/with-fields [(meta/field-metadata :products :category)])
                       (as-> $q
                             (let [rhs (col-by-alias (lib/join-condition-rhs-columns $q model-card nil nil)
                                                     "Products__CATEGORY")]
                               (lib/join $q (-> (lib/join-clause
                                                 model-card
                                                 [(lib/= (meta/field-metadata :products :category) rhs)])
                                                (lib/with-join-alias "Rookery")
                                                (lib/with-join-fields :all))))))]
        (is (= ["Category"
                "Rookery → Keszites ideje: Month"
                "Rookery → Keszites eve: Year"
                "Rookery → Phase: Launch: Week"
                "Rookery → Phase: Subtotal"
                "Rookery → Sparrow Title"
                "Rookery → Category"
                "Rookery → Count"]
               (long-display-names joined)))))))

(deftest ^:parallel model-explicit-nil-overrides-and-live-visibility-test
  (let [base-mp     meta/metadata-provider
        model-query (-> (lib/query base-mp (meta/table-metadata :orders))
                        (lib/expression "PRODUCT_ID_EXPR" 1)
                        (as-> $q
                              (lib/with-fields $q [(meta/field-metadata :orders :product-id)
                                                   (meta/field-metadata :orders :tax)
                                                   (meta/field-metadata :orders :subtotal)
                                                   (lib/expression-ref $q "PRODUCT_ID_EXPR")])))
        saved-rm    (mapv (fn [col]
                            (case (:name col)
                              "PRODUCT_ID"
                              (assoc col
                                     :semantic-type nil
                                     :description   nil)

                              "PRODUCT_ID_EXPR"
                              (assoc col
                                     :id                 (meta/id :orders :product-id)
                                     :semantic-type      :type/FK
                                     :fk-target-field-id (meta/id :products :id)
                                     :description        "Expression override")

                              col))
                          (result-metadata/returned-columns model-query))
        live-mp     (lib.tu/mock-metadata-provider
                     base-mp
                     {:fields [(assoc (meta/field-metadata :orders :tax) :active false)
                               (assoc (meta/field-metadata :orders :subtotal) :visibility-type :sensitive)]
                      :cards  [{:id              41
                                :name            "Sanitized Orders Model"
                                :database-id     (meta/id)
                                :type            :model
                                :dataset-query   model-query
                                :result-metadata saved-rm}]})
        model-card  (lib.metadata/card live-mp 41)
        underlying  (lib.card/card->underlying-query live-mp model-card)
        stage-cols  (lib/returned-columns underlying)
        outer-query (lib/query live-mp model-card)]
    (testing "explicit nil semantic-type and description clear FK metadata and prevent implicit joins"
      (let [prod-col (col-by-alias stage-cols "PRODUCT_ID")]
        (is (nil? (:semantic-type prod-col)))
        (is (nil? (:fk-target-field-id prod-col)))
        (is (nil? (:description prod-col)))
        (is (empty? (filter #(= (:lib/source %) :source/implicitly-joinable)
                            (lib/visible-columns outer-query))))))
    (testing "non-field MBQL expression column refuses stale :id and :type/FK overrides while keeping :description"
      (let [expr-col (col-by-alias stage-cols "PRODUCT_ID_EXPR")
            tax-col  (col-by-alias stage-cols "TAX")]
        (is (= "Expression override" (:description expr-col)))
        (is (not= :type/FK (:semantic-type expr-col)))
        (is (nil? (:fk-target-field-id expr-col)))
        (is (not (contains? tax-col :fk-target-field-id)))))
    (testing "live Field :active false and :visibility-type :sensitive override stale saved Model result_metadata"
      (is (false? (:active (col-by-alias stage-cols "TAX"))))
      (is (= :sensitive (:visibility-type (col-by-alias stage-cols "SUBTOTAL"))))
      (is (= ["PRODUCT_ID" "PRODUCT_ID_EXPR"]
             (mapv :name (lib/visible-columns outer-query)))))))

(deftest ^:parallel expression-converted-timezone-only-on-temporal-results-test
  (let [mp    meta/metadata-provider
        query (-> (lib/query mp (meta/table-metadata :orders))
                  (lib/expression "Eastern Created"
                                  (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                                        "America/New_York"
                                                        "UTC"))
                  (lib/expression "Next Day Eastern"
                                  (lib/datetime-add [:expression
                                                     {:lib/uuid       "00000000-0000-0000-0000-000000000011"
                                                      :base-type      :type/DateTime
                                                      :effective-type :type/DateTime}
                                                     "Eastern Created"]
                                                    1
                                                    :day))
                  (lib/expression "Case With Default Eastern"
                                  (lib/case [[(lib/> (meta/field-metadata :orders :total) 10)
                                              (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                                                    "America/New_York"
                                                                    "UTC")]]
                                    (meta/field-metadata :orders :created-at)))
                  (lib/expression "Case Conflicting Zones"
                                  (lib/case [[(lib/> (meta/field-metadata :orders :total) 10)
                                              (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                                                    "America/New_York"
                                                                    "UTC")]]
                                    (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                                          "Asia/Seoul"
                                                          "UTC")))
                  (lib/expression "Year Eastern"
                                  (lib/get-year [:expression
                                                 {:lib/uuid       "00000000-0000-0000-0000-000000000012"
                                                  :base-type      :type/DateTime
                                                  :effective-type :type/DateTime}
                                                 "Eastern Created"]))
                  (update-in [:stages 0 :expressions]
                             conj
                             [:expression
                              {:lib/uuid            "00000000-0000-0000-0000-000000000013"
                               :lib/expression-name "Cyclic A"
                               :base-type           :type/DateTime
                               :effective-type      :type/DateTime}
                              "Cyclic B"]
                             [:expression
                              {:lib/uuid            "00000000-0000-0000-0000-000000000014"
                               :lib/expression-name "Cyclic B"
                               :base-type           :type/DateTime
                               :effective-type      :type/DateTime}
                              "Cyclic A"]))
        cols  (lib/returned-columns query)]
    (is (= "America/New_York" (:converted-timezone (col-by-alias cols "Eastern Created"))))
    (is (= "America/New_York" (:converted-timezone (col-by-alias cols "Next Day Eastern"))))
    (is (= "America/New_York" (:converted-timezone (col-by-alias cols "Case With Default Eastern"))))
    (is (nil? (:converted-timezone (col-by-alias cols "Case Conflicting Zones"))))
    (is (nil? (:converted-timezone (col-by-alias cols "Year Eastern"))))
    (is (nil? (:converted-timezone (col-by-alias cols "Cyclic A"))))))

(deftest ^:parallel three-level-nested-joins-and-inline-subquery-joins-test
  (let [base-mp   meta/metadata-provider
        m1-base   (lib/query base-mp (meta/table-metadata :orders))
        m1-vis    (lib/visible-columns m1-base 0 {:include-implicitly-joinable? true})
        fk-cat    (m/find-first #(and (= (:name %) "CATEGORY")
                                      (= (:fk-field-id %) (meta/id :orders :product-id)))
                                m1-vis)
        fk-title  (m/find-first #(and (= (:name %) "TITLE")
                                      (= (:fk-field-id %) (meta/id :orders :product-id)))
                                m1-vis)
        m1-query  (-> m1-base
                      (lib/join (-> (lib/join-clause
                                     (meta/table-metadata :products)
                                     [(lib/= (meta/field-metadata :orders :product-id)
                                             (meta/field-metadata :products :id))])
                                    (lib/with-join-alias "VendorProducts")
                                    (lib/with-join-fields [(meta/field-metadata :products :price)])))
                      (lib/with-fields [(meta/field-metadata :orders :id)
                                        (meta/field-metadata :orders :user-id)
                                        fk-cat
                                        fk-title]))
        m1-rm     (mapv (fn [col]
                          (case (:display-name col)
                            "Product → Title"        (-> col
                                                         (assoc :display-name "Item Title")
                                                         (dissoc :lib/original-display-name
                                                                 :lib/original-join-display-name))
                            "VendorProducts → Price" (-> col
                                                         (assoc :display-name "Supplier → Unit Cost")
                                                         (dissoc :lib/original-display-name
                                                                 :lib/original-join-display-name))
                            col))
                        (result-metadata/returned-columns m1-query))
        mp1       (lib.tu/mock-metadata-provider
                   base-mp
                   {:cards [{:id              101
                             :name            "Inner Model M1"
                             :database-id     (meta/id)
                             :type            :model
                             :dataset-query   m1-query
                             :result-metadata m1-rm}]})
        m1-card   (lib.metadata/card mp1 101)
        m1-uid    (col-by-alias (lib/returned-columns (lib/query mp1 m1-card)) "USER_ID")
        q2-query  (-> (lib/query mp1 (meta/table-metadata :people))
                      (lib/join (-> (lib/join-clause
                                     m1-card
                                     [(lib/= (meta/field-metadata :people :id) m1-uid)])
                                    (lib/with-join-alias "CustomerOrders")
                                    (lib/with-join-fields :all)))
                      (lib/with-fields [(meta/field-metadata :people :id)
                                        (meta/field-metadata :people :name)]))
        q2-rm     (result-metadata/returned-columns q2-query)
        mp2       (lib.tu/mock-metadata-provider
                   mp1
                   {:cards [{:id              102
                             :name            "Middle Question Q2"
                             :database-id     (meta/id)
                             :type            :question
                             :dataset-query   q2-query
                             :result-metadata q2-rm}]})
        q2-card   (lib.metadata/card mp2 102)
        q2-pid    (col-by-alias (lib/returned-columns (lib/query mp2 q2-card)) "ID")
        outer-q   (-> (lib/query mp2 (meta/table-metadata :reviews))
                      (lib/join (-> (lib/join-clause
                                     q2-card
                                     [(lib/= (meta/field-metadata :reviews :id) q2-pid)])
                                    (lib/with-join-alias "ReviewerOrders")
                                    (lib/with-join-fields :all)))
                      (lib/with-fields [(meta/field-metadata :reviews :id)]))
        outer-s2  (lib/append-stage outer-q)]
    (testing "3-level nested joins replace inner prefixes at every level without forming 2- or 3-arrow chains"
      (is (= ["ID" "User ID" "Product → Category" "Item Title" "Supplier → Unit Cost"]
             (long-display-names (lib/query mp1 m1-card))))
      (is (= ["ID" "Name"
              "CustomerOrders → ID" "CustomerOrders → User ID"
              "CustomerOrders → Category" "CustomerOrders → Item Title" "CustomerOrders → Unit Cost"]
             (long-display-names q2-query)))
      (is (= ["ID"
              "ReviewerOrders → ID" "ReviewerOrders → Name"
              "ReviewerOrders → ID" "ReviewerOrders → User ID"
              "ReviewerOrders → Category" "ReviewerOrders → Item Title" "ReviewerOrders → Unit Cost"]
             (long-display-names outer-q)
             (long-display-names outer-s2)))))
  (testing "inline multi-stage subquery join replaces inner join prefixes on both fields and aggregations"
    (let [mp        meta/metadata-provider
          inner-j-q (as-> (lib/query mp (meta/table-metadata :orders)) $q
                      (lib/join $q (-> (lib/join-clause
                                        (meta/table-metadata :products)
                                        [(lib/= (meta/field-metadata :orders :product-id)
                                                (meta/field-metadata :products :id))])
                                       (lib/with-join-alias "InnerProd")))
                      (let [vis   (lib/visible-columns $q 0 {:include-implicitly-joinable? false})
                            p-cat (m/find-first #(and (= (:name %) "CATEGORY")
                                                      (= (:lib/join-alias %) "InnerProd"))
                                                vis)
                            p-prc (m/find-first #(and (= (:name %) "PRICE")
                                                      (= (:lib/join-alias %) "InnerProd"))
                                                vis)]
                        (-> $q
                            (lib/breakout (meta/field-metadata :orders :user-id))
                            (lib/breakout p-cat)
                            (lib/aggregate (lib/sum p-prc)))))
          j-uid     (col-by-alias (lib/returned-columns inner-j-q) "USER_ID")
          sub-join  (-> (lib/query mp (meta/table-metadata :people))
                        (lib/join (-> (lib/join-clause inner-j-q [(lib/= (meta/field-metadata :people :id) j-uid)])
                                      (lib/with-join-alias "InlineStats")
                                      (lib/with-join-fields :all)))
                        (lib/with-fields [(meta/field-metadata :people :id)]))
          binned-3s (as-> (lib/append-stage inner-j-q) $q
                      (let [sum-col (col-by-alias (lib/breakoutable-columns $q 1) "sum")]
                        (-> $q
                            (lib/breakout 1 (lib/with-binning sum-col {:strategy :num-bins, :num-bins 10}))
                            (lib/aggregate 1 (lib/count))
                            lib/append-stage))
                      (let [sum-col-2 (col-by-alias (lib/breakoutable-columns $q 2) "sum")]
                        (-> $q
                            (lib/breakout 2 (lib/with-binning sum-col-2 {:strategy :num-bins, :num-bins 50}))
                            (lib/aggregate 2 (lib/count)))))]
      (is (= ["ID" "User ID" "Category" "Sum of Price"]
             (mapv #(lib/display-name sub-join 0 % :default) (lib/returned-columns sub-join))))
      (is (= ["ID" "InlineStats → User ID" "InlineStats → Category" "InlineStats → Sum of Price"]
             (long-display-names sub-join)))
      (is (= ["Sum of InnerProd → Price: 50 bins" "Count"]
             (long-display-names binned-3s))))))

(deftest ^:parallel temporal-extraction-and-duplicate-column-buckets-across-stages-test
  (let [mp          meta/metadata-provider
        created-col (meta/field-metadata :orders :created-at)
        total-col   (meta/field-metadata :orders :total)
        query       (-> (lib/query mp (meta/table-metadata :orders))
                        (lib/breakout (lib/with-temporal-bucket created-col :month))
                        (lib/breakout (lib/with-temporal-bucket created-col :day-of-week))
                        (lib/breakout (lib/with-binning total-col {:strategy :num-bins, :num-bins 10}))
                        (lib/breakout (lib/with-binning total-col {:strategy :num-bins, :num-bins 50}))
                        (lib/aggregate (lib/count))
                        lib/append-stage)
        s1-cols     (lib/breakoutable-columns query 1)
        c-month     (col-by-alias s1-cols "CREATED_AT")
        c-dow       (col-by-alias s1-cols "CREATED_AT_2")
        t-10        (col-by-alias s1-cols "TOTAL")
        t-50        (col-by-alias s1-cols "TOTAL_2")
        legacy-q    (-> (lib/query mp {:database (meta/id)
                                       :type     :query
                                       :query    {:source-table (meta/id :orders)
                                                  :breakout     [[:field (meta/id :orders :created-at)
                                                                  {:temporal-unit :day-of-week}]]
                                                  :aggregation  [[:count]]}})
                        lib/append-stage)
        legacy-s0   (first (lib/returned-columns legacy-q 0))
        legacy-s1   (col-by-alias (lib/breakoutable-columns legacy-q 1) "CREATED_AT")]
    (testing "same field broken out multiple times in stage 0 keeps independent types and buckets in stage 1"
      (is (seq (lib/available-temporal-buckets query 1 c-month)))
      (is (= :type/Integer (:effective-type c-dow)))
      (is (empty? (lib/available-temporal-buckets query 1 c-dow)))
      (let [stage-2 (-> query
                        (lib/breakout 1 (lib/with-temporal-bucket c-month :year))
                        (lib/breakout 1 c-dow)
                        (lib/breakout 1 (lib/with-binning t-10 {:strategy :num-bins, :num-bins 20}))
                        (lib/breakout 1 (lib/with-binning t-50 {:strategy :num-bins, :num-bins 100}))
                        (lib/aggregate 1 (lib/sum (col-by-alias s1-cols "count"))))]
        (is (= ["Created At: Year"
                "Created At: Day of week"
                "Total: 20 bins"
                "Total: 100 bins"
                "Sum of Count"]
               (long-display-names stage-2)))))
    (testing "converted legacy MBQL integer extraction resolves to :type/Integer and offers no buckets in stage 1"
      (is (= :type/Integer (:effective-type legacy-s0)))
      (is (= :type/DateTimeWithLocalTZ (:lib/original-effective-type legacy-s0)))
      (is (= "Created At: Day of week is Friday"
             (lib/display-name legacy-q 0 (lib/= legacy-s0 6))))
      (is (seq (lib/available-temporal-buckets legacy-q 0 legacy-s0)))
      (is (= :type/Integer (:effective-type legacy-s1)))
      (is (nil? (:lib/original-effective-type legacy-s1)))
      (is (= "Created At: Day of week is equal to 6"
             (lib/display-name legacy-q 1 (lib/= legacy-s1 6))))
      (is (empty? (lib/available-temporal-buckets legacy-q 1 legacy-s1))))))

(deftest ^:parallel coordinate-binning-and-nested-parent-fields-across-stages-and-models-test
  (let [mp        meta/metadata-provider
        lat-col   (meta/field-metadata :venues :latitude)
        lat-q     (as-> (lib/query mp (meta/table-metadata :venues)) $q
                    (lib/breakout $q (lib/with-binning lat-col {:strategy :bin-width, :bin-width 1.0}))
                    (lib/aggregate $q (lib/count))
                    (lib/append-stage $q)
                    (let [c (first (lib/breakoutable-columns $q 1))]
                      (-> $q
                          (lib/breakout 1 (lib/with-binning c {:strategy :bin-width, :bin-width 10.0}))
                          (lib/aggregate 1 (lib/count)))))
        lat-m-q   (lib/drop-stage lat-q)
        lat-m-rm  (mapv #(if (= (:name %) "LATITUDE")
                           (-> %
                               (assoc :display-name "Venue Lat: 1°")
                               (dissoc :lib/original-display-name))
                           %)
                        (result-metadata/returned-columns lat-m-q))
        lat-mp    (lib.tu/mock-metadata-provider
                   mp
                   {:cards [{:id              201
                             :name            "Venue Grid Model"
                             :database-id     (meta/id)
                             :type            :model
                             :dataset-query   lat-m-q
                             :result-metadata lat-m-rm}]})
        lat-outer (as-> (lib/query lat-mp (lib.metadata/card lat-mp 201)) $q
                    (let [c (col-by-alias (lib/breakoutable-columns $q) "LATITUDE")]
                      (-> $q
                          (lib/breakout (lib/with-binning c {:strategy :bin-width, :bin-width 5.0}))
                          (lib/aggregate (lib/count)))))]
    (testing "coordinate binning replaces degree suffix across stages and through a Model"
      (is (= ["Latitude: 10°" "Count"] (long-display-names lat-q)))
      (is (= ["Venue Lat: 5°" "Count"] (long-display-names lat-outer)))))
  (testing "nested :parent-id fields and fields whose own base display name contains a colon preserve their base path"
    (let [nested-mp (lib.tu/mock-metadata-provider
                     meta/metadata-provider
                     {:fields [{:id           9001
                                :table-id     (meta/id :orders)
                                :name         "profile"
                                :display-name "Profile"
                                :base-type    :type/Dictionary}
                               {:id           9002
                                :table-id     (meta/id :orders)
                                :name         "address"
                                :display-name "Address"
                                :base-type    :type/Dictionary
                                :parent-id    9001}
                               {:id           9003
                                :table-id     (meta/id :orders)
                                :name         "created"
                                :display-name "Created"
                                :base-type    :type/DateTime
                                :parent-id    9002}
                               {:id           9004
                                :table-id     (meta/id :orders)
                                :name         "placed_at"
                                :display-name "Time: Placed"
                                :base-type    :type/DateTime}]})
          leaf-col  (lib.metadata/field nested-mp 9003)
          colon-col (lib.metadata/field nested-mp 9004)
          nested-q  (as-> (lib/query nested-mp (lib.metadata/table nested-mp (meta/id :orders))) $q
                      (lib/breakout $q (lib/with-temporal-bucket leaf-col :month))
                      (lib/aggregate $q (lib/count))
                      (lib/append-stage $q)
                      (let [c (first (lib/breakoutable-columns $q 1))]
                        (-> $q
                            (lib/breakout 1 (lib/with-temporal-bucket c :year))
                            (lib/aggregate 1 (lib/count)))))
          model-q   (-> (lib/query nested-mp (lib.metadata/table nested-mp (meta/id :orders)))
                        (lib/breakout (lib/with-temporal-bucket colon-col :month))
                        (lib/breakout (meta/field-metadata :orders :subtotal))
                        (lib/aggregate (lib/count)))
          model-rm  (mapv (fn [col]
                            (case (:name col)
                              "placed_at" (-> col
                                              (assoc :display-name "Time: Placed")
                                              (dissoc :lib/original-display-name))
                              "SUBTOTAL"  (-> col
                                              (assoc :display-name "Revenue: Gross: USD")
                                              (dissoc :lib/original-display-name))
                              col))
                          (result-metadata/returned-columns model-q))
          model-mp  (lib.tu/mock-metadata-provider
                     nested-mp
                     {:cards [{:id              202
                               :name            "Protected Colon Model"
                               :database-id     (meta/id)
                               :type            :model
                               :dataset-query   model-q
                               :result-metadata model-rm}]})
          outer-q   (as-> (lib/query model-mp (lib.metadata/card model-mp 202)) $q
                      (let [cols (lib/breakoutable-columns $q)]
                        (-> $q
                            (lib/breakout (lib/with-temporal-bucket (col-by-alias cols "placed_at") :year))
                            (lib/breakout (lib/with-binning (col-by-alias cols "SUBTOTAL")
                                                            {:strategy :num-bins, :num-bins 20}))
                            (lib/aggregate (lib/count)))))
          spliced-q (as-> (lib/append-stage
                           (lib.card/card->underlying-query model-mp (lib.metadata/card model-mp 202))) $q
                      (let [cols (lib/breakoutable-columns $q 1)]
                        (-> $q
                            (lib/breakout 1 (lib/with-temporal-bucket (col-by-alias cols "placed_at") :year))
                            (lib/breakout 1 (lib/with-binning (col-by-alias cols "SUBTOTAL")
                                                              {:strategy :num-bins, :num-bins 20}))
                            (lib/aggregate 1 (lib/count)))))]
      (is (= "Profile: Address: Created: Month"
             (lib/display-name nested-q 0 (first (lib/returned-columns nested-q 0)) :long)))
      (is (= ["Profile: Address: Created: Year" "Count"]
             (long-display-names nested-q)))
      (is (= ["Time: Placed: Year" "Revenue: Gross: USD: 20 bins" "Count"]
             (long-display-names outer-q)
             (long-display-names spliced-q))))))

(deftest ^:parallel model-aggregations-native-model-fk-and-model-on-model-test
  (let [mp         meta/metadata-provider
        agg-base   (as-> (lib/query mp (meta/table-metadata :orders)) $q
                     (lib/join $q (-> (lib/join-clause
                                       (meta/table-metadata :products)
                                       [(lib/= (meta/field-metadata :orders :product-id)
                                               (meta/field-metadata :products :id))])
                                      (lib/with-join-alias "Supplier")))
                     (let [vis         (lib/visible-columns $q 0 {:include-implicitly-joinable? false})
                           sup-created (m/find-first #(and (= (:name %) "CREATED_AT")
                                                           (= (:lib/join-alias %) "Supplier"))
                                                     vis)
                           sup-price   (m/find-first #(and (= (:name %) "PRICE")
                                                           (= (:lib/join-alias %) "Supplier"))
                                                     vis)]
                       (-> $q
                           (lib/breakout (meta/field-metadata :orders :user-id))
                           (lib/breakout (lib/with-temporal-bucket sup-created :month))
                           (lib/aggregate (lib/sum sup-price))
                           (lib/aggregate (-> (lib/sum sup-price)
                                              (lib/with-expression-name "Total Supplier Spend"))))))
        agg-rm     (mapv (fn [col]
                           (if (= (:display-name col) "Total Supplier Spend")
                             (-> col
                                 (assoc :display-name "Renamed Revenue")
                                 (dissoc :lib/original-display-name :lib/long-display-name))
                             (dissoc col :lib/original-display-name :lib/long-display-name)))
                         (result-metadata/returned-columns agg-base))
        nat-rm     [{:name         "ID"
                     :display_name "Order #"
                     :base_type    :type/BigInteger
                     :id           (meta/id :orders :id)
                     :table_id     (meta/id :orders)}
                    {:name         "CREATED_AT"
                     :display_name "Ordered At"
                     :base_type    :type/DateTime
                     :id           (meta/id :orders :created-at)
                     :table_id     (meta/id :orders)}
                    {:name               "PRODUCT_ID"
                     :display_name       "Item FK"
                     :base_type          :type/Integer
                     :semantic_type      :type/FK
                     :id                 (meta/id :orders :product-id)
                     :table_id           (meta/id :orders)
                     :fk_target_field_id (meta/id :products :id)}]
        m1-q       (-> (lib/query mp (meta/table-metadata :orders))
                       (lib/breakout (meta/field-metadata :orders :total))
                       (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month))
                       (lib/aggregate (lib/count)))
        m1-rm      (mapv (fn [col]
                           (case (:name col)
                             "TOTAL"      (-> col
                                              (assoc :display-name "Inner Total")
                                              (dissoc :lib/original-display-name))
                             "CREATED_AT" (-> col
                                              (assoc :display-name "Inner Date: Month")
                                              (dissoc :lib/original-display-name))
                             col))
                         (result-metadata/returned-columns m1-q))
        mp1        (lib.tu/mock-metadata-provider
                    mp
                    {:cards [{:id              301
                              :name            "Supplier Agg Model"
                              :database-id     (meta/id)
                              :type            :model
                              :dataset-query   agg-base
                              :result-metadata agg-rm}
                             {:id              302
                              :name            "Native Orders Model"
                              :database-id     (meta/id)
                              :type            :model
                              :dataset-query   (lib/native-query mp "SELECT ID, CREATED_AT, PRODUCT_ID FROM ORDERS")
                              :result-metadata nat-rm}
                             {:id              303
                              :name            "Inner Model"
                              :database-id     (meta/id)
                              :type            :model
                              :dataset-query   m1-q
                              :result-metadata m1-rm}]})
        m301       (lib.metadata/card mp1 301)
        m302       (lib.metadata/card mp1 302)
        m303       (lib.metadata/card mp1 303)
        m2-q       (lib/query mp1 m303)
        m2-rm      (mapv (fn [col]
                           (if (= (:name col) "TOTAL")
                             (-> col (assoc :display-name "Outer Total") (dissoc :lib/original-display-name))
                             (dissoc col :lib/original-display-name)))
                         (result-metadata/returned-columns m2-q))
        mp2        (lib.tu/mock-metadata-provider
                    mp1
                    {:cards [{:id              304
                              :name            "Outer Model"
                              :database-id     (meta/id)
                              :type            :model
                              :dataset-query   m2-q
                              :result-metadata m2-rm}]})
        m304       (lib.metadata/card mp2 304)]
    (testing "unedited Model aggregation on joined column drops inner join prefix when joined, renamed keeps name"
      (is (= ["User ID" "Supplier → Created At: Month" "Sum of Supplier → Price" "Renamed Revenue"]
             (long-display-names (lib.card/card->underlying-query mp1 m301))
             (long-display-names (lib/query mp1 m301))))
      (let [m-uid  (col-by-alias (lib/returned-columns (lib/query mp1 m301)) "USER_ID")
            joined (-> (lib/query mp1 (meta/table-metadata :people))
                       (lib/join (-> (lib/join-clause m301 [(lib/= (meta/field-metadata :people :id) m-uid)])
                                     (lib/with-join-alias "Stats")
                                     (lib/with-join-fields :all)))
                       (lib/with-fields [(meta/field-metadata :people :id)]))]
        (is (= ["ID"
                "Stats → User ID"
                "Stats → Created At: Month"
                "Stats → Sum of Price"
                "Stats → Renamed Revenue"]
               (long-display-names joined)))))
    (testing "Native Model with mapped Field IDs and FK target supports implicit FK joins and multi-stage re-bucketing"
      (let [nat-s1 (as-> (lib/query mp1 m302) $q
                     (let [vis    (lib/visible-columns $q 0 {:include-implicitly-joinable? true})
                           ord-at (col-by-alias vis "CREATED_AT")
                           fk-cat (m/find-first #(and (= (:name %) "CATEGORY")
                                                      (= (:fk-field-id %) (meta/id :orders :product-id)))
                                                vis)]
                       (-> $q
                           (lib/breakout (lib/with-temporal-bucket ord-at :month))
                           (lib/breakout fk-cat)
                           (lib/aggregate (lib/count))
                           lib/append-stage)))
            nat-s2 (let [vis2 (lib/breakoutable-columns nat-s1 1)]
                     (-> nat-s1
                         (lib/breakout 1 (lib/with-temporal-bucket (col-by-alias vis2 "CREATED_AT") :year))
                         (lib/breakout 1 (col-by-alias vis2 "PRODUCTS__via__PRODUCT_ID__CATEGORY"))
                         (lib/aggregate 1 (lib/sum (col-by-alias vis2 "count")))))]
        (is (= ["Ordered At: Month" "Product → Category" "Count"]
               (mapv #(lib/display-name nat-s2 0 % :long) (lib/returned-columns nat-s2 0))))
        (is (= ["Ordered At: Year" "Product → Category" "Sum of Count"]
               (long-display-names nat-s2)))))
    (testing "Model built on another Model applies its own overrides and preserves inner Model decomposition"
      (is (= ["Outer Total" "Inner Date: Month" "Count"]
             (long-display-names (lib.card/card->underlying-query mp2 m304))
             (long-display-names (lib/query mp2 m304))))
      (let [q3 (as-> (lib/query mp2 m304) $q
                 (let [cols (lib/breakoutable-columns $q)]
                   (-> $q
                       (lib/breakout (col-by-alias cols "TOTAL"))
                       (lib/breakout (lib/with-temporal-bucket (col-by-alias cols "CREATED_AT") :year))
                       (lib/aggregate (lib/sum (col-by-alias cols "count"))))))]
        (is (= ["Outer Total" "Inner Date: Year" "Sum of Count"]
               (long-display-names q3)))))))

(deftest ^:parallel custom-expressions-with-colons-and-timezone-across-stages-test
  (let [mp    meta/metadata-provider
        query (as-> (lib/query mp (meta/table-metadata :orders)) $q
                (lib/expression $q "Ratio: Gross / Net"
                                (lib// (meta/field-metadata :orders :subtotal)
                                       (meta/field-metadata :orders :total)))
                (lib/expression $q "Shifted: Eastern"
                                (lib/convert-timezone (meta/field-metadata :orders :created-at)
                                                      "US/Eastern"
                                                      "UTC"))
                (let [vis (lib/visible-columns $q 0)]
                  (-> $q
                      (lib/breakout (lib/with-temporal-bucket (col-by-alias vis "Shifted: Eastern") :month))
                      (lib/breakout (col-by-alias vis "Ratio: Gross / Net"))
                      (lib/aggregate (-> (lib/count) (lib/with-expression-name "Orders: Total Count")))
                      (lib/aggregate (lib/sum (meta/field-metadata :orders :total)))))
                (lib/append-stage $q)
                (let [vis1 (lib/visible-columns $q 1)]
                  (-> $q
                      (lib/breakout 1 (lib/with-temporal-bucket (col-by-alias vis1 "Shifted: Eastern") :year))
                      (lib/breakout 1 (col-by-alias vis1 "Ratio: Gross / Net"))
                      (lib/aggregate 1 (lib/sum (col-by-alias vis1 "Orders: Total Count")))
                      (lib/aggregate 1 (lib/avg (col-by-alias vis1 "sum"))))))
        cols  (result-metadata/returned-columns query)]
    (is (= [["Shifted: Eastern: Year" "US/Eastern"]
            ["Ratio: Gross / Net" nil]
            ["Sum of Orders: Total Count" nil]
            ["Average of Sum of Total" nil]]
           (mapv (juxt :display-name :converted-timezone) cols)))))

(deftest ^:parallel stale-saved-ref-options-yield-to-live-previous-stage-metadata-test
  (let [mp          meta/metadata-provider
        query       (-> (lib/query mp (meta/table-metadata :orders))
                        (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :quarter))
                        (lib/breakout (lib/with-binning (meta/field-metadata :orders :total)
                                                        {:strategy :num-bins, :num-bins 50}))
                        (lib/aggregate (lib/count))
                        lib/append-stage
                        (update-in [:stages 1] assoc :fields
                                   [[:field {:lib/uuid                "00000000-0000-0000-0000-000000000021"
                                             :base-type               :type/DateTimeWithLocalTZ
                                             :effective-type          :type/DateTimeWithLocalTZ
                                             :inherited-temporal-unit :month}
                                     "CREATED_AT"]
                                    [:field {:lib/uuid             "00000000-0000-0000-0000-000000000022"
                                             :base-type            :type/Float
                                             :effective-type       :type/Float
                                             :lib/original-binning {:strategy :num-bins, :num-bins 10}}
                                     "TOTAL"]]))
        native-fb-q (-> (lib/native-query mp "SELECT CREATED_AT FROM ORDERS")
                        lib/append-stage
                        (update-in [:stages 1] assoc :fields
                                   [[:field {:lib/uuid                "00000000-0000-0000-0000-000000000023"
                                             :base-type               :type/DateTime
                                             :effective-type          :type/DateTime
                                             :inherited-temporal-unit :month}
                                     "CREATED_AT"]]))]
    (testing "resolved stage-1 refs take inherited bucketing and binning from stage 0 rather than stale ref options"
      (is (= ["Created At: Quarter" "Total: 50 bins"]
             (long-display-names query))))
    (testing "fallback metadata for unresolved native columns still preserves ref options"
      (is (= :month (:inherited-temporal-unit (first (lib/returned-columns native-fb-q 1))))))))
