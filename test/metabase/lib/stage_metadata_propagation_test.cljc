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
   [metabase.lib.test-util :as lib.tu]))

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
    (testing "extraction temporal unit updates effective-type to :type/Integer and unbucketing restores temporal type"
      (let [created-col (meta/field-metadata :orders :created-at)
            extracted   (lib/with-temporal-bucket created-col :day-of-week)
            restored    (lib/with-temporal-bucket extracted nil)
            rebucketed  (lib/with-temporal-bucket extracted :quarter)]
        (is (= :type/Integer (:effective-type extracted)))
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
      (let [expr-col (col-by-alias stage-cols "PRODUCT_ID_EXPR")]
        (is (= "Expression override" (:description expr-col)))
        (is (not= :type/FK (:semantic-type expr-col)))
        (is (nil? (:fk-target-field-id expr-col)))))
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
    (is (nil? (:converted-timezone (col-by-alias cols "Year Eastern"))))
    (is (nil? (:converted-timezone (col-by-alias cols "Cyclic A"))))))
