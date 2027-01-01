(ns metabase.filters.ask-ai.clauses-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.filters.ask-ai.clauses :as ask-ai.clauses]
   [metabase.filters.test-util :as filters.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]))

(def ^:private now
  (t/zoned-date-time 2026 12 21 15 30 0 0 "UTC"))

(defn- filter-clauses [columns answer]
  (ask-ai.clauses/filter-clauses columns (filters.tu/model-answer answer) now))

(def ^:private boolean-mp
  "Venues with a Price column of type boolean, since the test metadata has no boolean column."
  (lib.tu/merged-mock-metadata-provider
   meta/metadata-provider
   {:fields [{:id (meta/id :venues :price), :base-type :type/Boolean, :effective-type :type/Boolean}]}))

(defn- prompt-columns []
  (let [query (lib/query meta/metadata-provider (meta/table-metadata :venues))
        by-id (fn [field] (lib/find-matching-column query 0 (lib/ref (meta/field-metadata :venues field))
                                                    (lib/filterable-columns query 0)))]
    [{:key "c0", :column (by-id :name), :kind :string, :name "Name", :table "Venues"
      :operators ["=" "!=" "contains" "is-empty"], :values ["Red Medicine" "Stout Burgers & Beers"]
      :values-complete? true}
     {:key "c1", :column (by-id :latitude), :kind :coordinate, :name "Latitude", :table "Venues"
      :operators ["=" ">" "between"]}
     {:key "c2", :column (by-id :category-id), :kind :number, :name "Category ID", :table "Venues"
      :operators ["=" "<" "between" "not-null"]}]))

(defn- clauses [& filters]
  (filter-clauses (prompt-columns) {:filters (vec filters)}))

(defn- error-data [thunk]
  (try (thunk) nil (catch clojure.lang.ExceptionInfo e (assoc (ex-data e) :message (ex-message e)))))

(defn- parts
  "The parts of `clause` as the filter bar reads them back with `Lib.expressionParts`."
  [clause]
  (let [{:keys [operator args options]} (lib/expression-parts (lib/query meta/metadata-provider
                                                                         (meta/table-metadata :venues))
                                                              0
                                                              clause)]
    [operator (vec (rest args)) options]))

(deftest ^:parallel equals-with-many-values-stays-equals-test
  (testing "the filter bar reads back only `=`, so several values stay one `=` clause and don't become `in`"
    (let [[clause] (clauses {:column "c0" :operator "=" :values ["Red Medicine" "Stout Burgers & Beers"]})]
      (is (=? [:= {} [:field {} (meta/id :venues :name)] "Red Medicine" "Stout Burgers & Beers"] clause))
      (is (=? [:= ["Red Medicine" "Stout Burgers & Beers"] {:case-sensitive (symbol "nil #_\"key is not present.\"")}]
              (parts clause))))))

(deftest ^:parallel known-values-take-the-list-spelling-test
  (testing "a value takes the spelling of the list, once, and a value that a complete list lacks is left out"
    (is (=? [[:= {} [:field {} (meta/id :venues :name)] "Red Medicine"]]
            (clauses {:column "c0" :operator "=" :values ["red medicine" "Unknown Place" "Red Medicine"]}))))
  (testing "a value takes every spelling of the list that it equals with case ignored, in any order of the list"
    (doseq [known [["Red Medicine" "red medicine"] ["red medicine" "Red Medicine"]]
            value ["Red Medicine" "red medicine" "RED MEDICINE"]]
      (testing (pr-str known value)
        (let [[[_ _ _ & values]] (filter-clauses (assoc-in (prompt-columns) [0 :values] known)
                                                 {:filters [{:column "c0" :operator "=" :values [value]}]})]
          (is (= #{"Red Medicine" "red medicine"} (set values)))))))
  (testing "a cut list keeps a value that it lacks"
    (is (=? [[:= {} [:field {} (meta/id :venues :name)] "Red Medicine" "Unknown Place"]]
            (filter-clauses (assoc-in (prompt-columns) [0 :values-complete?] false)
                            {:status  "ok"
                             :filters [{:column "c0" :operator "=" :values ["red medicine"
                                                                            "Unknown Place"]}]}))))
  (testing "a partial operator keeps its value as written"
    (is (=? [[:contains {} [:field {} (meta/id :venues :name)] "burger"]]
            (clauses {:column "c0" :operator "contains" :values ["burger"]})))))

(deftest ^:parallel partial-operators-are-case-insensitive-test
  (testing "the filter bar shows a pill only for a clause that is not case-sensitive"
    (let [[clause] (clauses {:column "c0" :operator "contains" :values ["Burger"]})]
      (is (=? [:contains ["Burger"] {:case-sensitive false}] (parts clause))))))

(deftest ^:parallel number-values-are-parsed-test
  (is (=? [[:between {} [:field {} (meta/id :venues :category-id)] 2 4.5]
           [:< {} [:field {} (meta/id :venues :category-id)] -3]
           [:> {} [:field {} (meta/id :venues :latitude)] 10.25]]
          (clauses {:column "c2" :operator "between" :values ["2" "4.5"]}
                   {:column "c2" :operator "<" :values ["-3"]}
                   {:column "c1" :operator ">" :values ["10.25"]}))))

(deftest ^:parallel big-number-keeps-its-digits-test
  (is (=? [[:= {} [:field {} (meta/id :venues :category-id)]
            [:value {:base-type :type/BigInteger} "12345678901234567891"]]]
          (clauses {:column "c2" :operator "=" :values ["12345678901234567891"]}))))

(deftest ^:parallel operators-without-values-test
  (is (=? [[:is-empty {} [:field {} (meta/id :venues :name)]]
           [:not-null {} [:field {} (meta/id :venues :category-id)]]]
          (clauses {:column "c0" :operator "is-empty" :values []}
                   {:column "c2" :operator "not-null" :values []}))))

(deftest ^:parallel boolean-operators-test
  (let [query  (lib/query boolean-mp (meta/table-metadata :venues))
        column (lib/find-matching-column query 0 (lib/ref (meta/field-metadata :venues :price))
                                         (lib/filterable-columns query 0))
        columns [{:key "c0", :column column, :kind :boolean, :name "Price", :table "Venues"
                  :operators ["true" "false" "is-null"]}]]
    (is (=? [[:= {} [:field {} (meta/id :venues :price)] true]
             [:= {} [:field {} (meta/id :venues :price)] false]
             [:is-null {} [:field {} (meta/id :venues :price)]]]
            (filter-clauses columns {:status  "ok"
                                     :filters [{:column "c0" :operator "true" :values []}
                                               {:column "c0" :operator "false" :values []}
                                               {:column "c0" :operator "is-null" :values []}]})))))

(deftest ^:parallel rejected-test
  (testing "the model's reason is the message, cut to 300 characters"
    (is (= {:status-code 422, :error-code "rejected", :message "No column has a color."}
           (error-data #(filter-clauses (prompt-columns) {:status "rejected", :filters []
                                                          :reason " No column has a color. "}))))
    (is (= 300 (count (:message (error-data #(filter-clauses
                                              (prompt-columns)
                                              {:status "rejected", :filters [], :reason (apply str (repeat 400 "x"))})))))))
  (testing "an answer that names words which no filter expresses is rejected, whatever its status"
    (is (= {:status-code 422, :error-code "rejected", :message "Ask AI could not turn this request into filters."}
           (error-data #(filter-clauses (prompt-columns)
                                        {:filters     [{:column "c0" :operator "=" :values ["Red Medicine"]}]
                                         :not_covered ["closed"]})))))
  (testing "no reason, or no filters, gives a fixed message"
    (is (= "Ask AI could not turn this request into filters."
           (:message (error-data #(filter-clauses (prompt-columns) {:status "rejected", :filters []})))
           (:message (error-data #(clauses)))))))

(deftest ^:parallel invalid-filter-test
  (doseq [[description a-filter] {"an unknown column"                      {:column "c9" :operator "=" :values ["x"]}
                                  "an operator not offered"                {:column "c0" :operator "starts-with" :values ["R"]}
                                  "too few values for between"             {:column "c2" :operator "between" :values ["1"]}
                                  "a value for is-empty"                   {:column "c0" :operator "is-empty" :values ["x"]}
                                  "no value for ="                         {:column "c0" :operator "=" :values []}
                                  "a number value with a unit"             {:column "c2" :operator "<" :values ["30 USD"]}
                                  "a number value in a Java form"          {:column "c2" :operator "<" :values ["5d"]}
                                  "a number value that is NaN"             {:column "c2" :operator "<" :values ["NaN"]}
                                  "only values that a complete list lacks" {:column "c0" :operator "!=" :values ["Nowhere"]}}]
    (testing description
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Some of these filters could not be created"
                            (clauses {:column "c0" :operator "=" :values ["Red Medicine"]} a-filter)))
      (is (= {:status-code 422, :error-code "invalid_filters"}
             (try (clauses a-filter) (catch clojure.lang.ExceptionInfo e (ex-data e))))))))

(defn- logic-clauses [logic & filters]
  (filter-clauses (prompt-columns) {:filters (vec filters), :logic logic}))

(deftest ^:parallel logic-test
  (let [red   {:column "c0" :operator "=" :values ["Red Medicine"]}
        low   {:column "c2" :operator "<" :values ["2"]}
        north {:column "c1" :operator ">" :values ["40"]}]
    (testing "each part of a top-level and is a clause of its own, so the filter bar shows it as a pill"
      (is (=? [[:= {} [:field {} (meta/id :venues :name)] "Red Medicine"]
               [:or {}
                [:< {} [:field {} (meta/id :venues :category-id)] 2]
                [:> {} [:field {} (meta/id :venues :latitude)] 40]]]
              (logic-clauses "0 and (1 or 2)" red low north))))
    (testing "a top-level or is one clause"
      (is (=? [[:or {}
                [:and {}
                 [:= {} [:field {} (meta/id :venues :name)] "Red Medicine"]
                 [:< {} [:field {} (meta/id :venues :category-id)] 2]]
                [:> {} [:field {} (meta/id :venues :latitude)] 40]]]
              (logic-clauses "0 and 1 or 2" red low north))))
    (testing "the filter bar reads an or clause back as a group"
      (let [[clause] (logic-clauses "0 or 1" red low)]
        (is (= :or (:operator (lib/expression-parts (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                                    0
                                                    clause))))))
    (testing "a blank or invalid logic fails the request and never falls back to and"
      (doseq [logic ["" " " "0 or 1" "0 or 1 or 1" "0 xor 1 or 2"]]
        (is (= {:status-code 422, :error-code "invalid_filters"
                :message     "Some of these filters could not be created with the columns of this question."}
               (error-data #(logic-clauses logic red low north))))))))

(deftest ^:parallel date-filters-test
  (let [query   (lib/query meta/metadata-provider (meta/table-metadata :checkins))
        date    (lib/find-matching-column query 0 (lib/ref (meta/field-metadata :checkins :date))
                                          (lib/filterable-columns query 0))
        columns [{:key "c0", :column date, :kind :date, :name "Date", :table "Checkins"
                  :operators ["previous" "more-than-ago" "between"]}]]
    (testing "a date filter becomes the clause of its date operator"
      (is (=? [[:time-interval {} [:field {} (meta/id :checkins :date)] -45 :day]
               [:< {} [:field {} (meta/id :checkins :date)] "1986-12-21"]]
              (filter-clauses columns {:filters [{:column "c0" :operator "previous" :values ["45" "day"]}
                                                 {:column "c0" :operator "more-than-ago" :values ["40" "year"]}]}))))
    (testing "a date value that doesn't fit its operator fails the request"
      (doseq [a-filter [{:column "c0" :operator "previous" :values ["45"]}
                        {:column "c0" :operator "previous" :values ["45" "fortnight"]}
                        {:column "c0" :operator "between" :values ["2025-01-01" "later"]}]]
        (is (= {:status-code 422, :error-code "invalid_filters"
                :message     "Some of these filters could not be created with the columns of this question."}
               (error-data #(filter-clauses columns {:filters [a-filter]}))))))))
