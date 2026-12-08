(ns ^:mb/driver-tests metabase.query-processor.field-visibility-test
  "Tests for behavior of fields with different visibility settings."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.field-visibility-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.field-visibility-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.sensitive-fields :as qp.sensitive-fields]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.util :as u]))

;; make sure that rows where visibility_type = details-only are included and properly marked up
(defn- venues-cols-from-query []
  (-> (mt/run-mbql-query venues
        {:order-by [[:asc $id]]
         :limit    1})
      mt/cols
      set))

(deftest details-only-fields-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "sanity check -- everything should be returned before making changes"
      (is (=? (m/index-by :id (qp.test-util/expected-cols :venues))
              (m/index-by :id (venues-cols-from-query)))))
    (testing ":details-only fields should not be returned in normal queries"
      (tu/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:visibility_type :details-only}
        (is (=? (m/index-by :id (for [col (qp.test-util/expected-cols :venues)]
                                  (if (= (mt/id :venues :price) (u/the-id col))
                                    (assoc col :visibility_type :details-only)
                                    col)))
                (m/index-by :id (venues-cols-from-query))))))))

(deftest ^:parallel sensitive-fields-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "Make sure :sensitive information fields are never returned by the QP"
      (is (=? {:cols (qp.test-util/expected-cols :users [:id :name :last_login])
               :rows [[1 "Plato Yeshua"]
                      [2 "Felipinho Asklepios"]
                      [3 "Kaneonuskatew Eiran"]
                      [4 "Simcha Yan"]
                      [5 "Quentin Sören"]
                      [6 "Shad Ferdynand"]
                      [7 "Conchúr Tihomir"]
                      [8 "Szymon Theutrich"]
                      [9 "Nils Gotam"]
                      [10 "Frans Hevel"]
                      [11 "Spiros Teofil"]
                      [12 "Kfir Caj"]
                      [13 "Dwight Gresham"]
                      [14 "Broen Olujimi"]
                      [15 "Rüstem Hebel"]]}
              ;; Filter out the timestamps from the results since they're hard to test :/
              (mt/format-rows-by
               [int identity]
               (qp.test-util/rows-and-cols
                (mt/run-mbql-query users
                  {:order-by [[:asc $id]]}))))))))

(deftest ^:parallel sensitive-field-explicit-ref-test
  (testing "an explicit :field ref to a :sensitive column is rejected, by ID and by name"
    (mt/with-current-user (mt/user->id :rasta)
      (doseq [[label field-ref] {"id ref"   [:field (mt/id :users :password) nil]
                                 "name ref" [:field "PASSWORD" {:base-type :type/Text}]}
              [clause-label query] {":fields"   (mt/mbql-query users {:fields [field-ref], :limit 1})
                                    ":filter"   (mt/mbql-query users {:fields [$id], :filter [:not-null field-ref], :limit 1})
                                    ":breakout" (mt/mbql-query users {:breakout [field-ref], :aggregation [[:count]]})
                                    ":order-by" (mt/mbql-query users {:fields [$id], :order-by [[:asc field-ref]], :limit 1})}]
        (testing (str label " in " clause-label)
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"not available for querying"
               (qp/process-query query))))))
    (testing "the error doesn't name the column, which an ID ref doesn't reveal"
      (mt/with-current-user (mt/user->id :rasta)
        (let [e (is (thrown? clojure.lang.ExceptionInfo
                             (qp/process-query
                              (mt/mbql-query users {:fields [[:field (mt/id :users :password) nil]], :limit 1}))))]
          (is (not (re-find #"(?i)password" (ex-message e))))
          (testing "but lists the column for the log, which the client doesn't get"
            (is (=? {:field-id   (mt/id :users :password)
                     :field-name "PASSWORD"
                     :table-id   (mt/id :users)
                     :log/keys   #{:field-id :field-name :table-id}}
                    (ex-data e)))))))
    (testing "an implicitly joined :sensitive column is rejected"
      (mt/with-current-user (mt/user->id :rasta)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"not available for querying"
             (qp/process-query
              (mt/mbql-query checkins {:fields [$user_id->users.password], :limit 1}))))))
    (testing "an explicitly joined :sensitive column is rejected"
      (mt/with-current-user (mt/user->id :rasta)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"not available for querying"
             (qp/process-query
              (mt/mbql-query checkins
                {:joins [{:source-table $$users
                          :alias        "u"
                          :condition    [:= $user_id &u.users.id]
                          :fields       [&u.users.password]}]
                 :limit 1}))))))
    (testing "an explicitly joined :sensitive column referenced from the outer stage is rejected"
      (mt/with-current-user (mt/user->id :rasta)
        (doseq [[clause-label query]
                {":fields"   (mt/mbql-query checkins
                               {:joins  [{:source-table $$users, :alias "u", :condition [:= $user_id &u.users.id], :fields :none}]
                                :fields [$id &u.users.password]
                                :limit  1})
                 ":filter"   (mt/mbql-query checkins
                               {:joins  [{:source-table $$users, :alias "u", :condition [:= $user_id &u.users.id], :fields :none}]
                                :fields [$id]
                                :filter [:starts-with &u.users.password "a"]
                                :limit  1})
                 ":order-by" (mt/mbql-query checkins
                               {:joins    [{:source-table $$users, :alias "u", :condition [:= $user_id &u.users.id], :fields :none}]
                                :fields   [$id]
                                :order-by [[:asc &u.users.password]]
                                :limit    1})}]
          (testing clause-label
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"not available for querying"
                 (qp/process-query query)))))))
    (testing "an ad-hoc parameter targeting a :sensitive column is rejected"
      (mt/with-current-user (mt/user->id :rasta)
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"not available for querying"
             (qp/process-query
              (assoc (mt/mbql-query users {:fields [$id], :limit 1})
                     :parameters [{:type   :string/starts-with
                                   :value  ["a"]
                                   :target [:dimension [:field (mt/id :users :password) nil]]}]))))))
    (testing "admins can still reference :sensitive columns"
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= 1 (count (mt/rows (qp/process-query
                                  (mt/mbql-query users {:fields [$password], :limit 1}))))))))))

(deftest ^:parallel sensitive-field-mapped-native-model-test
  (testing "a native model column mapped to a :sensitive field is still queryable, since the SQL selects it explicitly"
    (let [mp0 (mt/metadata-provider)
          mp1 (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
               [(lib/native-query mp0 "SELECT ID, PASSWORD FROM USERS ORDER BY ID")])
          mp  (lib.tu/merged-mock-metadata-provider
               mp1
               {:cards [{:id              1
                         :type            :model
                         :result-metadata (for [col (:result-metadata (lib.metadata/card mp1 1))]
                                            (cond-> col
                                              (= (:name col) "PASSWORD") (assoc :id (mt/id :users :password))))}]})]
      (qp.store/with-metadata-provider mp
        (mt/with-current-user (mt/user->id :rasta)
          (is (= [[1 "4be68cda-6fd5-4ba7-944e-2b475600bda5"]]
                 (mt/rows (qp/process-query (-> (lib/query mp (lib.metadata/card mp 1))
                                                (lib/limit 1)))))))))))

(deftest ^:parallel sensitive-field-hidden-in-model-query-test
  (testing "a model whose stored result_metadata still lists a field made :sensitive after creation drops that column (#45919)"
    (mt/test-drivers (mt/normal-drivers)
      (mt/dataset test-data
        ;; the model's result-metadata is computed while PASSWORD is still visible, then the field is flipped to
        ;; :sensitive -- reproducing a field made sensitive after the model was created
        (let [mp0     (mt/metadata-provider)
              base-mp (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                       [(lib/query mp0 (lib.metadata/table mp0 (mt/id :people)))])
              mp      (lib.tu/merged-mock-metadata-provider
                       base-mp
                       {:cards  [{:id 1, :type :model}]
                        :fields [{:id (mt/id :people :password), :visibility-type :sensitive}]})]
          (qp.store/with-metadata-provider mp
            (let [col-names (into #{}
                                  (map (comp u/lower-case-en :name))
                                  (mt/cols (qp/process-query (-> (lib/query mp (lib.metadata/card mp 1))
                                                                 (lib/limit 1)))))]
              (testing "the sensitive PASSWORD column is dropped"
                (is (not (contains? col-names "password"))))
              (testing "a normal column (EMAIL) is still returned"
                (is (contains? col-names "email"))))))))))

(defn- nested-fields-metadata-provider
  "A metadata provider with four Fields nested in the `users` table: two in the :sensitive PASSWORD column (one by
  `:parent-id`, one by `:nfc-path`), a retired one in PASSWORD, and one in the NAME column."
  []
  (let [mp0  (mt/metadata-provider)
        base (lib.metadata/field mp0 (mt/id :users :name))]
    (lib.tu/mock-metadata-provider
     mp0
     {:fields [(assoc base :id 1000001, :name "inner", :parent-id (mt/id :users :password))
               (assoc base :id 1000002, :name "PASSWORD → inner", :nfc-path ["PASSWORD" "inner"])
               (assoc base :id 1000003, :name "PASSWORD → old", :nfc-path ["PASSWORD" "old"]
                      :active false, :visibility-type :retired)
               (assoc base :id 1000004, :name "NAME → inner", :nfc-path ["NAME" "inner"])]})))

(deftest sensitive-field-nested-column-test
  (testing "a column nested in a :sensitive column is rejected, whatever its own visibility (SEC-1442)"
    (let [mp (nested-fields-metadata-provider)]
      (qp.store/with-metadata-provider mp
        (mt/with-current-user (mt/user->id :rasta)
          (doseq [[label id] {"nested by parent-id" 1000001
                              "nested by nfc-path"  1000002
                              "retired"             1000003}
                  :let [field-ref [:field id nil]]
                  [clause-label query] {":fields"   (mt/mbql-query users {:fields [field-ref], :limit 1})
                                        ":filter"   (mt/mbql-query users {:fields [$id], :filter [:not-null field-ref], :limit 1})
                                        ":breakout" (mt/mbql-query users {:breakout [field-ref], :aggregation [[:count]]})}]
            (testing (str label " in " clause-label)
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"not available for querying"
                   (qp/process-query (lib/query mp query))))))
          (testing "a column nested in a column that is not :sensitive is not rejected"
            (is (nil? (qp.sensitive-fields/check-query!
                       (lib/query mp (mt/mbql-query users {:fields [[:field 1000004 nil]], :limit 1})))))))))))

(deftest ^:parallel sensitive-field-nested-column-default-fields-test
  (testing "the default columns of a table leave out the columns nested in a :sensitive column (SEC-1442)"
    (let [mp       (nested-fields-metadata-provider)
          col-ids  (fn [query] (into #{} (keep :id) (lib/returned-columns query)))
          returned (col-ids (lib/query mp (lib.metadata/table mp (mt/id :users))))]
      (testing "nested by parent-id or by nfc-path"
        (is (not-any? returned [1000001 1000002])))
      (testing "a column nested in a column that is not :sensitive stays"
        (is (contains? returned 1000004)))
      (testing "with include-sensitive?, the nested columns are there"
        (is (every? (into #{} (map :id) (lib.metadata/active-fields mp (mt/id :users) {:include-sensitive? true}))
                    [1000001 1000002 1000004]))))))
