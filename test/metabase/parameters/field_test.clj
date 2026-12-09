(ns ^:mb/driver-tests metabase.parameters.field-test
  (:require
   [clojure.test :refer :all]
   [metabase.parameters.field :as parameters.field]
   [metabase.parameters.field.search-values-query :as search-values-query]
   [metabase.query-processor.timeseries-test.util :as tqpt]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:parallel search-values-test
  (testing "make sure `search-values` works on with our various drivers"
    (mt/test-drivers (mt/normal-drivers)
      (is (= [[1 "Red Medicine"]
              [10 "Fred 62"]]
             (mt/format-rows-by
              [int str]
              (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :venues :id))
                                              (t2/select-one :model/Field :id (mt/id :venues :name))
                                              "Red"
                                              nil)))))))

(deftest ^:parallel search-values-test-2
  (testing "make sure `search-values` works on with our various drivers"
    (tqpt/test-timeseries-drivers
      (is (= (sort-by first [["139" "Red Medicine"]
                             ["148" "Fred 62"]
                             ["308" "Fred 62"]
                             ["375" "Red Medicine"]
                             ["396" "Fred 62"]
                             ["589" "Fred 62"]
                             ["648" "Fred 62"]
                             ["72" "Red Medicine"]
                             ["977" "Fred 62"]])
             (->> (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :checkins :id))
                                                  (t2/select-one :model/Field :id (mt/id :checkins :venue_name))
                                                  "Red"
                                                  nil)
                  ;; Druid JDBC returns id as int and non-JDBC as str. Also ordering is different. Following lines
                  ;; mitigate that.
                  (mapv #(update % 0 str))
                  (sort-by first)))))))

(deftest ^:parallel search-values-test-3
  (testing "make sure limit works"
    (mt/test-drivers (mt/normal-drivers)
      (is (= [[1 "Red Medicine"]]
             (mt/format-rows-by
              [int str]
              (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :venues :id))
                                              (t2/select-one :model/Field :id (mt/id :venues :name))
                                              "Red"
                                              1)))))))

(deftest ^:parallel search-values-with-field-same-as-search-field-test
  (testing "make sure it also works if you use the same Field twice"
    (mt/test-drivers (mt/normal-drivers)
      (is (= [["Fred 62"] ["Red Medicine"]]
             (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :venues :name))
                                             (t2/select-one :model/Field :id (mt/id :venues :name))
                                             "Red"
                                             nil))))))

(deftest ^:parallel search-values-with-field-same-as-search-field-test-2
  (testing "make sure it also works if you use the same Field twice"
    (tqpt/test-timeseries-drivers
      (is (= [["Fred 62"] ["Red Medicine"]]
             (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :checkins :venue_name))
                                             (t2/select-one :model/Field :id (mt/id :checkins :venue_name))
                                             "Red"
                                             nil))))))

(deftest search-values-with-field-and-search-field-is-fk-test
  (testing "searching on a PK field should work (#32985)"
    ;; normally PKs are ids so it's not possible to do search, because search are for text fields only
    ;; but with a special setup you can have a PK that is text. In this case we should be able to search for it
    (mt/with-discard-model-updates! [:model/Field]
      ;; Ngoc: users.name is a FK to categories.name ?
      ;; I know this is weird but this test doesn't need to make sense
      ;; A real use case is : you have a user.email as text => set email as PK
      ;; Another field review.email => you set it up so that it's a FK to user.email
      ;; And the desired behavior is you can search for review.email, where the query
      ;; should query for email from user.email
      (t2/update! :model/Field :id (mt/id :categories :name) {:semantic_type :type/PK})
      (t2/update! :model/Field :id (mt/id :users :name) {:semantic_type      :type/FK
                                                         :has_field_values   "search"
                                                         :fk_target_field_id (mt/id :categories :name)})
      (is (= [["African"]]
             (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :users :name))
                                             (t2/select-one :model/Field :id (mt/id :users :name))
                                             "African"
                                             nil))))))

(deftest search-values-canceled-query-is-a-warning-test
  (testing "a search query canceled by a statement timeout logs at warn, other failures at error (GHY-4958)"
    (let [search (fn [ex]
                   (mt/with-dynamic-fn-redefs [search-values-query/search-values-query (fn [& _] (throw ex))]
                     (mt/with-log-messages-for-level [messages [metabase.parameters.field :warn]]
                       (is (= [] (parameters.field/search-values (t2/select-one :model/Field :id (mt/id :venues :id))
                                                                 (t2/select-one :model/Field :id (mt/id :venues :name))
                                                                 "Red")))
                       (mapv :level (messages)))))]
      (is (= [:warn]
             (search (ex-info "Error reducing result rows"
                              {}
                              (ex-info "Error executing query: ERROR: canceling statement due to statement timeout"
                                       {:query/query-canceled? true})))))
      (is (= [:error]
             (search (ex-info "Error executing query: Code: 47. DB::Exception: Identifier cannot be resolved" {})))))))

(deftest search-values-from-field-id-reports-more-values-at-cap-test
  (mt/test-driver :h2
    (testing "fetch without query that fills field-search cap reports more values (#76143)"
      (mt/with-test-user :rasta
        (let [{:keys [values has_more_values]} (parameters.field/search-values-from-field-id (mt/id :people :name) nil)]
          (is (= 1000 (count values)))
          (is (true? has_more_values)))))
    (testing "fetch without query below field-search cap reports no more values"
      (mt/with-test-user :rasta
        (let [{:keys [values has_more_values]} (parameters.field/search-values-from-field-id (mt/id :categories :name) nil)]
          (is (< (count values) 1000))
          (is (false? has_more_values)))))))

(deftest search-values-from-field-id-has-more-values-at-limit-test
  (mt/test-driver :h2
    (mt/with-test-user :rasta
      (let [categories-name (mt/id :categories :name)
            more?           (fn [search]
                              (:has_more_values (search categories-name nil)))]
        (testing "premise: CATEGORIES.NAME has 75 values"
          (is (= 75 (count (:values (parameters.field/search-values-from-field-id categories-name nil))))))
        (testing "a field with exactly as many values as the limit has no more values (#89575)"
          (with-redefs [parameters.field/default-max-field-search-limit 75]
            (is (false? (more? parameters.field/search-values-from-field-id)))
            (is (false? (more? parameters.field/search-values-from-field-id-strict)))))
        (testing "a field with one value more than the limit returns the limit and reports more values"
          (with-redefs [parameters.field/default-max-field-search-limit 74]
            (is (=? {:values #(= 74 (count %)), :has_more_values true}
                    (parameters.field/search-values-from-field-id categories-name nil)))
            (is (=? {:values #(= 74 (count %)), :has_more_values true}
                    (parameters.field/search-values-from-field-id-strict categories-name nil)))))))))
