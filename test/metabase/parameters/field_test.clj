(ns ^:mb/driver-tests metabase.parameters.field-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.field :as parameters.field]
   [metabase.parameters.field.search-values-query :as search-values-query]
   [metabase.query-processor.core :as qp]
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

(defn- orders-user-ids-and-people-names
  "The distinct values of `orders.user_id`, and the name of every person by id."
  []
  (let [mp     (mt/metadata-provider)
        people (lib.metadata/table mp (mt/id :people))]
    [(into #{} (map first) (mt/rows (qp/process-query
                                     (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                         (lib/breakout (lib.metadata/field mp (mt/id :orders :user_id)))))))
     (into {} (mt/rows (qp/process-query
                        (-> (lib/query mp people)
                            (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))
                                              (lib.metadata/field mp (mt/id :people :name))])))))]))

(deftest fk-field-values-come-from-fk-column-test
  (mt/test-driver :h2
    (testing "the values of an FK Field remapped to its target's name are the FK column's own, named from the target
              (#85213)"
      (let [[user-ids id->name] (orders-user-ids-and-people-names)
            field-id            (mt/id :orders :user_id)
            no-orders-name      (id->name (first (remove user-ids (sort (keys id->name)))))
            column-values?      (fn [values]
                                  (and (= 1000 (count values))
                                       (every? (fn [[id label]]
                                                 (and (contains? user-ids id)
                                                      (= (id->name id) label)))
                                               values)))]
        (testing "premise: more people have orders than the 1000-value cap, and some people have none"
          (is (< 1000 (count user-ids)))
          (is (string? no-orders-name)))
        (mt/with-test-user :rasta
          (doseq [search [#'parameters.field/search-values-from-field-id
                          #'parameters.field/search-values-from-field-id-strict]]
            (testing (str search)
              (let [{:keys [values has_more_values]} (search field-id nil)]
                (is (column-values? values))
                (is (true? has_more_values)))
              (testing "searching the name of a person without orders finds no value missing from the column"
                (is (every? (comp user-ids first) (:values (search field-id no-orders-name)))))))
          (testing "field->values"
            (mt/with-temp-vals-in-db :model/Field field-id {:has_field_values "list"}
              (let [{:keys [values has_more_values]} (parameters.field/field->values
                                                      (t2/select-one :model/Field :id field-id))]
                (is (column-values? values))
                (is (true? has_more_values))))))))))
