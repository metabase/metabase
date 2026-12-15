(ns ^:mb/driver-tests metabase-enterprise.sandbox.query-processor.middleware.sandboxing-drivers-test
  "The tests from [[metabase-enterprise.sandbox.query-processor.middleware.sandboxing-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-drivers-test]}
                                                            metabase.test.data/query          {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-drivers-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-drivers-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-test :as sandboxing-test]
   [metabase-enterprise.sandbox.test-util :as mt.tu]
   [metabase-enterprise.test :as met]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   [metabase.query-processor.test :as qp]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- parameterized-sql-with-join-sandbox-def
  "A SQL query for `CHECKINS` that only returns `ID` and `USER_ID`. It includes a join against `VENUES`."
  []
  (driver/with-driver (or driver/*driver* :h2)
    (assert (driver.u/supports? driver/*driver* :native-parameters (mt/db)))
    {:query (mt/native-query
             {:query
              (sandboxing-test/format-honeysql
               {:select [[(sandboxing-test/identifier :checkins :id)]
                         [(sandboxing-test/identifier :checkins :user_id)]
                         ;; these columns are ILLEGAL, you're NOT allowed to add columns not in the original table.
                         ;; We should complain loudly and then ignore them.
                         [(sandboxing-test/identifier :venues :name)]
                         [(sandboxing-test/identifier :venues :category_id)]]
                :from [[(sandboxing-test/identifier :checkins)]]
                :left-join [[(sandboxing-test/identifier :venues)]
                            [:= (sandboxing-test/identifier :checkins :venue_id) (sandboxing-test/identifier :venues :id)]]
                :where [:=
                        (sandboxing-test/identifier :checkins :user_id)
                        [:raw "{{user}}"]]
                :order-by [[(sandboxing-test/identifier :checkins :id) :asc]]})

              :template-tags
              {"user" {:name "user"
                       :display-name "User ID"
                       :type :number
                       :required true}}})
     :remappings {:user ["variable" ["template-tag" "user"]]}}))

(defn- venue-names-native-sandbox-def []
  (driver/with-driver (or driver/*driver* :h2)
    {:query (mt/native-query
             {:query
              (sandboxing-test/format-honeysql
               {:select [[(sandboxing-test/identifier :venues :id)]
                         [(sandboxing-test/identifier :venues :name)]]
                :from [[(sandboxing-test/identifier :venues)]]
                :order-by [[(sandboxing-test/identifier :venues :id) :asc]]})})}))

(defn- run-checkins-count-broken-out-by-price-query []
  (mt/format-rows-by
   [#(some-> % int) int]
   (mt/rows
    (mt/run-mbql-query checkins
      {:aggregation [[:count]]
       :order-by [[:asc $venue_id->venues.price]]
       :breakout [$venue_id->venues.price]}))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                END-TO-END TESTS                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; ->honeysql is not implemented for mongo
(defn- e2e-test-drivers []
  (into #{}
        (filter #(isa? driver/hierarchy % :sql))
        (mt/normal-drivers-with-feature :nested-queries)))

(deftest e2e-test-1
  (mt/test-drivers (e2e-test-drivers)
    (testing "Basic test around querying a table by a user with segmented only permissions and a GTAP question that is a native query"
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-native-sandbox-def)}, :attributes {"cat" 50}}
        (is (= [[10]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-test-2
  (mt/test-drivers (e2e-test-drivers)
    (testing "Basic test around querying a table by a user with segmented only permissions and a GTAP question that is MBQL"
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}, :attributes {"cat" 50}}
        (is (= [[10]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-test-3
  (mt/test-drivers (e2e-test-drivers)
    (testing (str "When processing a query that requires a user attribute and that user attribute isn't there, throw an "
                  "exception letting the user know it's missing")
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}, :attributes {"something_random" 50}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Query requires user attribute `cat`"
             (mt/run-mbql-query venues {:aggregation [[:count]]})))
        (sandboxing-test/fails-without-token (mt/run-mbql-query venues {:aggregation [[:count]]}))))))

(deftest e2e-test-4
  (mt/test-drivers (e2e-test-drivers)
    (testing (str "When processing a query that requires a user attribute and that user attribute is nil, throw an "
                  "exception letting the user know it's missing")
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}, :attributes {"cat" nil}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Query requires user attribute `cat`"
             (mt/run-mbql-query venues {:aggregation [[:count]]})))
        (sandboxing-test/fails-without-token (mt/run-mbql-query venues {:aggregation [[:count]]}))))))

(deftest e2e-test-5
  (mt/test-drivers (e2e-test-drivers)
    (testing "Another basic test, same as above, but with a numeric string that needs to be coerced"
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}, :attributes {"cat" "50"}}
        (is (= [[10]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-uncoerceable-attribute-fails-closed-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "uncoerceable user attribute does not silently drop the sandbox filter (#81821)"
      (testing "integer column"
        (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}, :attributes {"cat" "a"}}
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"User attribute `cat` value `a` cannot be coerced"
               (sandboxing-test/run-venues-count-query)))))
      (testing "float column"
        (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)
                                           :remappings {:cat ["variable" [:field (mt/id :venues :latitude) nil]]}}}
                          :attributes {"cat" "a"}}
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"User attribute `cat` value `a` cannot be coerced"
               (sandboxing-test/run-venues-count-query))))))))

(deftest e2e-unusable-attribute-value-fails-closed-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "a list, empty or blank user attribute throws instead of dropping the sandbox filter"
      (doseq [[sandbox-type sandbox-def] {"MBQL"   sandboxing-test/venues-category-mbql-gtap-def
                                          "native" sandboxing-test/venues-category-native-sandbox-def}
              [attr-value message]       {["50" "1"] #"User attribute `cat` must be a single value"
                                          []         #"Query requires user attribute `cat`"
                                          ""         #"Query requires user attribute `cat`"
                                          "  "       #"Query requires user attribute `cat`"}]
        (testing (format "%s sandbox, attribute %s" sandbox-type (pr-str attr-value))
          (met/with-gtaps! {:gtaps {:venues (sandbox-def)}, :attributes {"cat" attr-value}}
            ;; prod doesn't enforce function schemas, which would otherwise reject the list attribute first
            (mu/disable-enforcement
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   message
                   (sandboxing-test/run-venues-count-query))))))))
    (testing "a scalar attribute still returns only the sandboxed rows"
      (doseq [[sandbox-type sandbox-def] {"MBQL"   sandboxing-test/venues-category-mbql-gtap-def
                                          "native" sandboxing-test/venues-category-native-sandbox-def}
              attr-value                 ["50" 50]]
        (testing (format "%s sandbox, attribute %s" sandbox-type (pr-str attr-value))
          (met/with-gtaps! {:gtaps {:venues (sandbox-def)}, :attributes {"cat" attr-value}}
            (is (= [[10]]
                   (sandboxing-test/run-venues-count-query)))))))))

(deftest e2e-test-6
  (mt/test-drivers (e2e-test-drivers)
    (testing "Another basic test, this one uses a stringified float for the login attribute"
      (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)
                                         :remappings {:cat ["variable" [:field (mt/id :venues :latitude) nil]]}}}
                        :attributes {"cat" "34.1018"}}
        (is (= [[3]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-test-7
  (mt/test-drivers (e2e-test-drivers)
    (testing "Tests that users can have a different parameter name in their query than they have in their user attributes"
      (met/with-gtaps! {:gtaps {:venues {:query (:query (sandboxing-test/venues-category-native-sandbox-def))
                                         :remappings {:something.different ["variable" ["template-tag" "cat"]]}}}
                        :attributes {"something.different" 50}}
        (is (= [[10]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-test-8
  (mt/test-drivers (e2e-test-drivers)
    (testing "Make sure that you can still use a SQL-based GTAP without needing to have SQL read perms for the Database"
      (met/with-gtaps! {:gtaps {:venues (venue-names-native-sandbox-def)}}
        (is (= [[1 "Red Medicine"] [2 "Stout Burgers & Beers"]]
               (mt/formatted-rows
                [int str]
                (mt/run-mbql-query venues
                  {:limit 2, :order-by [[:asc [:field (mt/id :venues :id)]]]}))))
        (sandboxing-test/fails-without-token (mt/run-mbql-query venues
                                               {:limit 2, :order-by [[:asc [:field (mt/id :venues :id)]]]}))))))

(deftest e2e-test-9
  (mt/test-drivers (e2e-test-drivers)
    (testing "When no card_id is included in the GTAP, should default to a query against the table, with the GTAP criteria applied"
      (met/with-gtaps! {:gtaps {:venues (dissoc (sandboxing-test/venues-category-mbql-gtap-def) :query)}
                        :attributes {"cat" 50}}
        (is (= [[10]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-test-10
  (mt/test-drivers (e2e-test-drivers)
    (testing "Same test as above but make sure we coerce a numeric string correctly"
      (met/with-gtaps! {:gtaps {:venues (dissoc (sandboxing-test/venues-category-mbql-gtap-def) :query)}
                        :attributes {"cat" "50"}}
        (is (= [[10]]
               (sandboxing-test/run-venues-count-query)))
        (sandboxing-test/fails-without-token (sandboxing-test/run-venues-count-query))))))

(deftest e2e-test-11
  (mt/test-drivers (e2e-test-drivers)
    (testing "Admins always bypass sandboxes, even if they are in a sandboxed group"
      (met/with-gtaps-for-user! :crowberto {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}
                                            :attributes {"cat" 50}}
        (is (= [[100]]
               (sandboxing-test/run-venues-count-query)))
        (testing "this works the same without sandboxing enabled"
          (mt/with-premium-features #{}
            (= [[100]] (sandboxing-test/run-venues-count-query))))))))

(deftest e2e-test-12
  (mt/test-drivers (e2e-test-drivers)
    (testing "A non-admin impersonating an admin (i.e. when running a public or embedded question) should always bypass sandboxes (#30535)"
      (met/with-gtaps-for-user! :rasta {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}
                                        :attributes {"cat" 50}}
        (mt/with-test-user :rasta
          (request/as-admin
            (is (= [[100]]
                   (sandboxing-test/run-venues-count-query)))))
        (mt/with-premium-features #{}
          (testing "This works the same without sandboxing enabled"
            (mt/with-test-user :rasta
              (request/as-admin
                (= [[100]]
                   (sandboxing-test/run-venues-count-query))))))))))

(deftest e2e-test-13
  (mt/test-drivers (e2e-test-drivers)
    (testing "Users with view access to the related collection should bypass segmented permissions"
      (mt/with-temp-copy-of-db
        ;; with temp ok here since that's the only way to create a Collection
        #_{:clj-kondo/ignore [:discouraged-var]}
        (mt/with-temp [:model/Collection collection {}
                       :model/Card card {:collection_id (u/the-id collection)}]
          (mt/with-group [group]
            (mt/with-no-data-perms-for-all-users!
              (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
              (perms/grant-collection-read-permissions! group collection)
              (mt/with-test-user :rasta
                (binding [qp.perms/*card-id* (u/the-id card)]
                  (is (= 1
                         (count (mt/rows
                                 (qp/process-query {:database (mt/id)
                                                    :type :query
                                                    :query {:source-table (mt/id :venues)
                                                            :limit 1}})))))))
              (mt/with-premium-features #{}
                (testing "this works the same without sandboxing enabled"
                  (mt/with-test-user :rasta
                    (binding [qp.perms/*card-id* (u/the-id card)]
                      (is (= 1
                             (count (mt/rows
                                     (qp/process-query (mt/mbql-query venues {:limit 1})))))))))))))))))

(deftest ^:parallel e2e-test-14
  (mt/test-drivers (e2e-test-drivers)
    (testing (str "This test isn't covering a row level restrictions feature, but rather checking it it doesn't break "
                  "querying of a card as a nested query. Part of the row level perms check is looking at the table (or "
                  "card) to see if row level permissions apply. This was broken when it wasn't expecting a card and "
                  "only expecting resolved source-tables")
      (let [mp    (lib.tu/mock-metadata-provider
                   (mt/metadata-provider)
                   {:cards [{:id            1
                             :dataset-query (mt/mbql-query venues)}]})
            query (lib/query
                   mp
                   (mt/mbql-query nil
                     {:source-table "card__1"
                      :aggregation  [["count"]]}))]
        (mt/with-test-user :rasta
          (mt/with-native-query-testing-context query
            (is (= [[100]]
                   (mt/format-rows-by
                    [int]
                    (mt/rows (qp/process-query query)))))))
        (mt/with-premium-features #{}
          (testing "this works the same without sandboxing enabled"
            (mt/with-test-user :rasta
              (mt/with-native-query-testing-context query
                (is (= [[100]]
                       (mt/format-rows-by
                        [int]
                        (mt/rows (qp/process-query query)))))))))))))

;; Test that we can follow FKs to related tables and breakout by columns on those related tables. This test has
;; several things wrapped up which are detailed below

(defn- sandboxing-fk-drivers
  "Drivers to test row-level restrictions against foreign keys with."
  []
  (mt/normal-drivers-with-feature :nested-queries :left-join))

(defn- sandboxing-fk-sql-drivers
  "SQL drivers to test row-level restrictions against foreign keys with."
  []
  (into #{} (filter #(isa? driver/hierarchy % :sql)) (sandboxing-fk-drivers)))

(deftest e2e-fks-test
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing (str "1 - Creates a GTAP filtering question, looking for any checkins happening on or after 2014\n"
                  "2 - Apply the `user` attribute, looking for only our user (i.e. `user_id` =  5)\n"
                  "3 - Checkins are related to Venues, query for checkins, grouping by the Venue's price\n"
                  "4 - Order by the Venue's price to ensure a predictably ordered response")
      (met/with-gtaps! {:gtaps {:checkins (sandboxing-test/checkins-user-mbql-gtap-def)
                                :venues nil}
                        :attributes {"user" 5}}
        (is (= [[1 10] [2 36] [3 4] [4 5]]
               (run-checkins-count-broken-out-by-price-query)))
        (sandboxing-test/fails-without-token (run-checkins-count-broken-out-by-price-query))))))

(deftest e2e-fks-test-2
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing (str "Test that we're able to use a GTAP for an FK related table. For this test, the user has segmented "
                  "permissions on checkins and venues, so we need to apply a GTAP to the original table (checkins) in "
                  "addition to the related table (venues). This test uses a GTAP question for both tables")
      (met/with-gtaps! {:gtaps {:checkins (sandboxing-test/checkins-user-mbql-gtap-def)
                                :venues (sandboxing-test/venues-price-mbql-gtap-def)}
                        :attributes {"user" 5, "price" 1}}
        (is (= #{[nil 45] [1 10]}
               (set (run-checkins-count-broken-out-by-price-query))))
        (sandboxing-test/fails-without-token (run-checkins-count-broken-out-by-price-query))))))

(deftest e2e-fks-test-3
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing "Test that the FK related table can be a \"default\" GTAP, i.e. a GTAP where the `card_id` is nil"
      (met/with-gtaps! {:gtaps {:checkins (sandboxing-test/checkins-user-mbql-gtap-def)
                                :venues (dissoc (sandboxing-test/venues-price-mbql-gtap-def) :query)}
                        :attributes {"user" 5, "price" 1}}
        (is (= #{[nil 45] [1 10]}
               (set (run-checkins-count-broken-out-by-price-query))))
        (sandboxing-test/fails-without-token (run-checkins-count-broken-out-by-price-query))))))

(deftest e2e-fks-test-4
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing (str "Test that we have multiple FK related, segmented tables. This test has checkins with a GTAP "
                  "question with venues and users having the default GTAP and segmented permissions")
      (met/with-gtaps! {:gtaps {:checkins (sandboxing-test/checkins-user-mbql-gtap-def)
                                :venues (dissoc (sandboxing-test/venues-price-mbql-gtap-def) :query)
                                :users {:remappings {:user ["variable" [:field (mt/id :users :id) nil]]}}}
                        :attributes {"user" 5, "price" 1}}
        (is (= #{[nil "Quentin Sören" 45] [1 "Quentin Sören" 10]}
               (set
                (mt/format-rows-by
                 [#(when % (int %)) str int]
                 (mt/rows
                  (mt/run-mbql-query checkins
                    {:aggregation [[:count]]
                     :order-by [[:asc $venue_id->venues.price]]
                     :breakout [$venue_id->venues.price $user_id->users.name]}))))))
        (sandboxing-test/fails-without-token (mt/run-mbql-query checkins
                                               {:aggregation [[:count]]
                                                :order-by [[:asc $venue_id->venues.price]]
                                                :breakout [$venue_id->venues.price $user_id->users.name]}))))))

(deftest breakouts-test
  (mt/test-drivers (sandboxing-fk-sql-drivers)
    (testing "Make sure that if a GTAP is in effect we can still do stuff like breakouts (#229)"
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-native-sandbox-def)}
                        :attributes {"cat" 50}}
        (is (= [[1 6] [2 4]]
               (mt/format-rows-by
                [int int]
                (mt/rows
                 (mt/run-mbql-query venues
                   {:aggregation [[:count]]
                    :breakout [$price]})))))
        (sandboxing-test/fails-without-token (mt/run-mbql-query venues
                                               {:aggregation [[:count]]
                                                :breakout [$price]}))))))

(deftest sql-with-join-test
  (mt/test-drivers (into #{}
                         (filter #(driver.u/supports? % :parameterized-sql nil))
                         (sandboxing-fk-sql-drivers))
    (testing (str "If we use a parameterized SQL GTAP that joins a Table the user doesn't have access to, does it "
                  "still work? (EE #230) If we pass the query in directly without anything that would require nesting "
                  "it, it should work")
      (met/with-gtaps! {:gtaps      {:checkins (parameterized-sql-with-join-sandbox-def)}
                        :attributes {"user" 1}}
        (let [query (mt/mbql-query checkins
                      {:order-by [[:asc $id]]
                       :limit    2})]
          ;; should only return CHECKINS.ID and CHECKINS.DATE since that is all the sandbox returns
          (mt/with-native-query-testing-context query
            (is (= [[2 1]
                    [72 1]]
                   (mt/formatted-rows
                    [int int]
                    (qp/process-query query)))))
          (sandboxing-test/fails-without-token (mt/with-native-query-testing-context query
                                                 (qp/process-query query))))))))

(deftest sql-with-join-test-2
  (mt/test-drivers (into #{}
                         (filter #(driver.u/supports? % :parameterized-sql nil))
                         (sandboxing-fk-sql-drivers))
    (testing (str "If we use a parameterized SQL GTAP that joins a Table the user doesn't have access to, does it "
                  "still work? (EE #230) If we pass the query in directly without anything that would require nesting "
                  "it, it should work")
      (met/with-gtaps! {:gtaps {:checkins (parameterized-sql-with-join-sandbox-def)}
                        :attributes {"user" 1}}
        (is (= [[2 1]
                [72 1]]
               (mt/format-rows-by
                [int int]
                (mt/rows
                 (mt/run-mbql-query checkins
                   {:order-by [[:asc $id]]
                    :limit 2})))))
        (sandboxing-test/fails-without-token (mt/run-mbql-query checkins {:order-by [[:asc $id]]
                                                                          :limit 2}))))))

(deftest pivot-query-test
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing "Pivot table queries should work with sandboxed users (#14969)"
      (mt/dataset test-data
        (met/with-gtaps! {:gtaps (mt/$ids
                                   {:orders {:remappings {:user_id [:dimension $orders.user_id]}}
                                    :products {:remappings {:user_cat [:dimension $products.category]}}})
                          :attributes {:user_id 1, :user_cat "Widget"}}
          (data-perms/set-table-permission! &group (mt/id :people) :perms/create-queries :query-builder)
          (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
          ;; The query carries `:limit 5`. The multi-query path applies the limit per sub-query (each
          ;; grouping combination), so all six rows survive; the native `GROUPING SETS` path applies it
          ;; across the union of grouping sets and truncates the pivot-grouping=3 grand-total row. This
          ;; asymmetry is intentional (see `pivot-query-without-limit-test` below for the parity-checked
          ;; version), so opt this test out of the default parity check.
          (qp.pivot.test-util/without-pivot-parity-check
           (is (= (->> [["Twitter" nil 0 401.51]
                        ["Twitter" "Widget" 0 498.59]
                        [nil nil 1 401.51]
                        [nil "Widget" 1 498.59]
                        ["Twitter" nil 2 900.1]
                        [nil nil 3 900.1]]
                       (sort-by (let [nil-first? (mt/sorts-nil-first? driver/*driver* :type/Text)
                                      sort-str (fn [s]
                                                 (cond
                                                   (some? s) s
                                                   nil-first? "A"
                                                   :else "Z"))]
                                  (fn [[x y group]]
                                    [group (sort-str x) (sort-str y)]))))
                  (mt/formatted-rows
                   [str str int 2.0]
                   (qp.pivot/run-pivot-query
                    (mt/mbql-query orders
                      {:joins [{:source-table $$people
                                :fields :all
                                :condition [:= $user_id &P.people.id]
                                :alias "P"}]
                       :aggregation [[:sum $total]]
                       :breakout [&P.people.source
                                  $product_id->products.category]
                       :limit 5})))))))))))

(deftest pivot-query-without-limit-test
  (testing "Pivot table queries under sandboxing return identical results from the multi-query and native paths"
    (mt/test-drivers (sandboxing-fk-drivers)
      (met/with-gtaps! {:gtaps      (mt/$ids
                                      {:orders   {:remappings {:user_id  [:dimension $orders.user_id]}}
                                       :products {:remappings {:user_cat [:dimension $products.category]}}})
                        :attributes {:user_id 1, :user_cat "Widget"}}
        (data-perms/set-table-permission! &group (mt/id :people) :perms/create-queries :query-builder)
        (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
        (let [mp     (mt/metadata-provider)
              orders (lib.metadata/table mp (mt/id :orders))
              ;; Some drivers (e.g. Oracle, Vertica) prefix table names with "Test Data " — match the joined
              ;; "People" table/group with an optional prefix to stay portable. The "Product" group is an
              ;; implicit join and isn't prefixed.
              query  (-> (lib/query mp orders)
                         (lib.tu.notebook/add-join {:display-name #"(Test Data )?People"} "User ID" "ID")
                         (lib/aggregate (lib/count))
                         (lib.tu.notebook/add-breakout {:display-name #"(Test Data )?People"} "Source")
                         (lib.tu.notebook/add-breakout "Product" "Category")
                         (merge {:pivot-rows [0] :pivot-cols [1]}))]
          (is (=? {:status :completed}
                  (qp.pivot/run-pivot-query query))))))))

(deftest persistence-disabled-when-sandboxed-test
  (mt/test-drivers (mt/normal-drivers-with-feature :persist-models)
    (mt/dataset test-data
      ;; with-gtaps! creates a new copy of the database. So make sure to do that before anything else. Gets really
      ;; confusing when `(mt/id)` and friends change value halfway through the test
      (met/with-gtaps! {:gtaps {:products
                                {:remappings {:category
                                              ["dimension"
                                               [:field (mt/id :products :category)
                                                nil]]}}}}
        (mt/with-persistence-enabled! [persist-models!]
          ;; with temp ok here since I'm pretty sure `persist-models!` doesn't use Metadata Providers
          #_{:clj-kondo/ignore [:discouraged-var]}
          (mt/with-temp [:model/Card model {:type :model
                                            :dataset_query (mt/mbql-query
                                                             products
                                                             ;; note does not include the field we have to filter on. No way
                                                             ;; to use the sandbox filter on the cached table
                                                             {:fields [$id $price]})}]
            ;; persist model (as admin, so sandboxing is not applied to the persisted query)
            (mt/with-test-user :crowberto
              (persist-models!))
            (let [persisted-info (t2/select-one :model/PersistedInfo
                                                :database_id (mt/id)
                                                :card_id (:id model))]
              (is (= "persisted" (:state persisted-info))
                  "Model failed to persist")
              (is (string? (:table_name persisted-info)))
              (let [query (mt/mbql-query nil
                            ;; just generate a select count(*) from card__<id>
                            {:aggregation [:count]
                             :source-table (str "card__" (:id model))})
                    regular-result (mt/with-test-user :crowberto
                                     (qp/process-query query))
                    [sandboxed-result
                     sandboxed-sql]  (met/with-user-attributes! :rasta {"category" "Gizmo"}
                                       (mt/with-test-user :rasta
                                         ;; results don't include `:native_form` for a sandboxed user, so compile
                                         ;; the query separately to see which table it uses
                                         [(qp/process-query query)
                                          (:query (qp.compile/compile query))]))]
                (testing "Unsandboxed"
                  (testing "Sees full result set"
                    (is (= 200 (-> regular-result mt/rows ffirst))
                        "Expected 200 product results from cached, non-sandboxed results"))
                  (testing "Uses the cache table"
                    (is (str/includes? (-> regular-result :data :native_form :query)
                                       (:table_name persisted-info))
                        "Did not use the persisted model cache")))
                (testing "Sandboxed"
                  (testing "sees partial result"
                    (is (= 51 (-> sandboxed-result mt/rows ffirst))
                        "Sandboxed user got whole results instead of filtered"))
                  (testing "Does not use the cache table"
                    (is (not (str/includes? sandboxed-sql (:table_name persisted-info)))
                        "Erroneously used the persisted model cache")))))))))))

(deftest persistence-disabled-for-native-card-template-tag-when-sandboxed-test
  (testing "A native query referencing a persisted Model via a {{#N}} template tag must not use the persisted cache for a sandboxed user"
    (mt/test-drivers (mt/normal-drivers-with-feature :persist-models)
      (mt/dataset test-data
        ;; with-gtaps! creates a new copy of the database. So make sure to do that before anything else.
        (met/with-gtaps! {:gtaps {:products
                                  {:remappings {:category
                                                ["dimension"
                                                 [:field (mt/id :products :category)
                                                  nil]]}}}}
          (mt/with-persistence-enabled! [persist-models!]
            ;; with temp ok here since `persist-models!` doesn't use Metadata Providers
            #_{:clj-kondo/ignore [:discouraged-var]}
            (mt/with-temp [:model/Card model {:type          :model
                                              :dataset_query (mt/mbql-query
                                                               products
                                                               {:fields [$id $price]})}]
              ;; persist model (as admin, so sandboxing is not applied to the persisted query)
              (mt/with-test-user :crowberto
                (persist-models!))
              (let [persisted-info (t2/select-one :model/PersistedInfo
                                                  :database_id (mt/id)
                                                  :card_id (:id model))]
                (is (= "persisted" (:state persisted-info))
                    "Model failed to persist")
                ;; a sandboxed user has no native-query permissions, but only needs to be able to *read* a saved
                ;; native Card that references the persisted Model to hit this code path.
                (mt/with-temp [:model/Card card {:dataset_query
                                                 (lib/native-query (mt/metadata-provider)
                                                                   (format "SELECT count(*) FROM {{#%d}} AS m"
                                                                           (:id model)))}]
                  (let [run-card         #(mt/user-http-request % :post 202 (format "card/%d/query" (:id card)))
                        regular-result   (run-card :crowberto)
                        [sandboxed-result
                         sandboxed-sql]  (met/with-user-attributes! :rasta {"category" "Gizmo"}
                                           ;; results don't include `:native_form` for a sandboxed user, so compile
                                           ;; the Card's query separately to see which table it uses
                                           [(run-card :rasta)
                                            (mt/with-test-user :rasta
                                              (:query (qp.compile/compile (:dataset_query card))))])]
                    (testing "Unsandboxed"
                      (testing "Sees full result set"
                        (is (= 200 (-> regular-result mt/rows ffirst))))
                      (testing "Uses the cache table"
                        (is (str/includes? (-> regular-result :data :native_form :query)
                                           (:table_name persisted-info))
                            "Did not use the persisted model cache")))
                    (testing "Sandboxed"
                      (testing "sees partial result"
                        (is (= 51 (-> sandboxed-result mt/rows ffirst))
                            "Sandboxed user got whole results instead of filtered"))
                      (testing "Does not use the cache table"
                        (is (not (str/includes? sandboxed-sql (:table_name persisted-info)))
                            "Erroneously used the persisted model cache")))))))))))))

(deftest filter-by-column-sandboxing-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "Sandboxing with filtering by a column works for all supported drivers"
      (met/with-gtaps! {:gtaps {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}
                                :checkins {:remappings {:user ["variable" [:field (mt/id :checkins :user_id) nil]]
                                                        :venue ["variable" [:field (mt/id :checkins :venue_id) nil]]}}},
                        :attributes {:cat 10
                                     :user 1
                                     :venue 47}}
        (let [mp (mt/metadata-provider)
              venues (lib.metadata/table mp (mt/id :venues))
              venues-id (lib.metadata/field mp (mt/id :venues :id))
              venues-query (-> (lib/query mp venues)
                               (lib/order-by venues-id :asc))
              checkins (lib.metadata/table mp (mt/id :checkins))
              checkins-query (-> (lib/query mp checkins)
                                 (lib/aggregate (lib/count)))]
          (is (= [[34 "Beachwood BBQ & Brewing" 10 33.7701 -118.191 2]
                  [99 "Golden Road Brewing" 10 34.1505 -118.274 2]]
                 (->> venues-query
                      qp/process-query
                      (mt/formatted-rows [int str int 4.0 3.0 int]))))
          (is (= [[2]]
                 (->> checkins-query
                      qp/process-query
                      (mt/formatted-rows [int])))))))))

(deftest jwt-attributes-sandboxing-test
  (testing "Sandboxes should work the same whether attributes are set through jwt_attributes or login_attributes"
    (mt/test-drivers (mt/normal-drivers)
      (met/with-gtaps! {:gtaps {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}}}}
        (testing "with login_attributes"
          (met/with-user-attributes! :rasta {"cat" 50}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))
        (testing "with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))
        (testing "login_attributes override jwt_attributes when both present"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 40}
                                                                     :login_attributes {"cat" 50}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))))))

(deftest jwt-login-attributes-merge-test
  (testing "Verify attribute merging behavior between jwt_attributes and login_attributes"
    (mt/test-drivers (sandboxing-fk-drivers)
      (met/with-gtaps! {:gtaps {:checkins (sandboxing-test/checkins-user-mbql-gtap-def)
                                :venues (sandboxing-test/venues-price-mbql-gtap-def)}}
        (testing "attributes from different sources are properly merged"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"user" 5}
                                                                     :login_attributes {"price" 1}}
            (mt/with-test-user :rasta
              (is (= #{[nil 45] [1 10]}
                     (set (run-checkins-count-broken-out-by-price-query)))))))
        (testing "login_attributes take precedence for conflicting keys"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"user" 3, "price" 2}
                                                                     :login_attributes {"user" 5, "price" 1}}
            (mt/with-test-user :rasta
              (is (= #{[nil 45] [1 10]}
                     (set (run-checkins-count-broken-out-by-price-query)))))))))))

(deftest jwt-attributes-native-query-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "Native SQL GTAP queries work with jwt_attributes"
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-native-sandbox-def)}}
        (testing "Basic test with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))
        (testing "Numeric string coercion works with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" "50"}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))))))

(deftest jwt-attributes-missing-error-test
  (testing "Missing required attributes throw appropriate errors for both jwt_attributes and login_attributes"
    (mt/test-drivers (e2e-test-drivers)
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}}
        (testing "Missing attribute in jwt_attributes throws error"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"something_random" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"Query requires user attribute `cat`"
                   (mt/run-mbql-query venues {:aggregation [[:count]]}))))))
        (testing "Nil attribute in jwt_attributes throws error"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" nil}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"Query requires user attribute `cat`"
                   (mt/run-mbql-query venues {:aggregation [[:count]]}))))))))))

(deftest jwt-attributes-different-param-names-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "GTAP remapping with different parameter names works with jwt_attributes"
      (met/with-gtaps! {:gtaps {:venues {:query (:query (sandboxing-test/venues-category-native-sandbox-def))
                                         :remappings {:something.different ["variable" ["template-tag" "cat"]]}}}}
        (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"something.different" 50}
                                                                   :login_attributes {}}
          (mt/with-test-user :rasta
            (is (= [[10]]
                   (sandboxing-test/run-venues-count-query)))))))))

(deftest jwt-attributes-float-coercion-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "Float attribute values work correctly with jwt_attributes"
      (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)
                                         :remappings {:cat ["variable" [:field (mt/id :venues :latitude) nil]]}}}}
        (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" "34.1018"}
                                                                   :login_attributes {}}
          (mt/with-test-user :rasta
            (is (= [[3]]
                   (sandboxing-test/run-venues-count-query)))))))))

(deftest jwt-attributes-fk-relationships-test
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing "FK relationships and joins work correctly with jwt_attributes"
      (met/with-gtaps! {:gtaps {:checkins (sandboxing-test/checkins-user-mbql-gtap-def)
                                :venues (dissoc (sandboxing-test/venues-price-mbql-gtap-def) :query)
                                :users {:remappings {:user ["variable" [:field (mt/id :users :id) nil]]}}}
                        :attributes {"price" 1}}
        (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"user" 5}
                                                                   :login_attributes {"price" 1}}
          (mt/with-test-user :rasta
            (is (= #{[nil "Quentin Sören" 45] [1 "Quentin Sören" 10]}
                   (set
                    (mt/format-rows-by
                     [#(when % (int %)) str int]
                     (mt/rows
                      (mt/run-mbql-query checkins
                        {:aggregation [[:count]]
                         :order-by [[:asc $venue_id->venues.price]]
                         :breakout [$venue_id->venues.price $user_id->users.name]}))))))))))))

(deftest jwt-attributes-admin-bypass-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "Admins bypass sandboxes regardless of jwt_attributes or login_attributes"
      (met/with-gtaps-for-user! :crowberto {:gtaps {:venues (sandboxing-test/venues-category-mbql-gtap-def)}}
        (testing "Admin with jwt_attributes still bypasses sandbox"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :crowberto) {:jwt_attributes {"cat" 50}
                                                                         :login_attributes {}}
            (mt/with-test-user :crowberto
              (is (= [[100]]
                     (sandboxing-test/run-venues-count-query))))))))))

(deftest jwt-attributes-parameterized-sql-test
  (mt/test-drivers (into #{}
                         (filter #(driver.u/supports? % :parameterized-sql nil))
                         (sandboxing-fk-sql-drivers))
    (testing "Parameterized SQL GTAPs work with jwt_attributes"
      (met/with-gtaps! {:gtaps {:checkins (parameterized-sql-with-join-sandbox-def)}}
        (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"user" 1}
                                                                   :login_attributes {}}
          (mt/with-test-user :rasta
            (is (= [[2 1]
                    [72 1]]
                   (mt/format-rows-by
                    [int int identity int]
                    (mt/rows
                     (mt/run-mbql-query checkins
                       {:order-by [[:asc $id]]
                        :limit 2})))))))))))

(deftest jwt-attributes-attributes-only-gtap-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "Attributes-only GTAPs (no card_id) work with jwt_attributes"
      (met/with-gtaps! {:gtaps {:venues (dissoc (sandboxing-test/venues-category-mbql-gtap-def) :query)}}
        (testing "Basic attributes-only GTAP with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))
        (testing "Numeric string coercion with attributes-only GTAP"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" "50"}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (sandboxing-test/run-venues-count-query))))))))))

(deftest temporal-bucketing-and-binning-breakouts-test
  (testing "A sandboxed user can break out by a temporal bucket and a binned column, and gets the unsandboxed column metadata"
    (mt/test-drivers (into #{} (filter (mt/normal-drivers-with-feature :binning)) (e2e-test-drivers))
      (met/with-gtaps! {:gtaps      {:orders {:remappings {"user_id" ["variable" [:field (mt/id :orders :user_id) nil]]}}}
                        :attributes {"user_id" 1}}
        (let [mp       (mt/metadata-provider)
              query    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/count))
                           (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :year))
                           (lib/breakout (lib/with-binning (lib.metadata/field mp (mt/id :orders :total))
                                                           {:strategy :num-bins, :num-bins 10})))
              expected (mt/with-test-user :crowberto
                         (qp/process-query (lib/filter query (lib/= (lib.metadata/field mp (mt/id :orders :user_id)) 1))))
              result   (qp/process-query query)]
          (is (true? (-> result :data :is_sandboxed)))
          (is (seq (mt/rows expected)))
          (is (= (mt/rows expected)
                 (mt/rows result)))
          (is (= (map (juxt :display_name :unit (comp :num_bins :binning_info)) (mt/cols expected))
                 (map (juxt :display_name :unit (comp :num_bins :binning_info)) (mt/cols result)))))))))

(deftest sandboxing-throws-on-ee-without-token
  (mt/test-drivers (e2e-test-drivers)
    (testing "Basic test around querying a table by a user with segmented only permissions and a GTAP question that is a native query"
      (met/with-gtaps! {:gtaps {:venues (sandboxing-test/venues-category-native-sandbox-def)}, :attributes {"cat" 50}}
        (mt/with-premium-features #{}
          (is (thrown-with-msg? clojure.lang.ExceptionInfo sandboxing-test/sandboxing-disabled-error (sandboxing-test/run-venues-count-query))))))))

(def ^:private long-names-dataset
  (tx/dataset-definition
   "long-column-names"
   [["long_table"
     [{:field-name "column_name_with_an_incredibly_verbose_and_exceedingly_detailed_description_that_never_seems_to_end"
       :base-type  :type/Text}
      {:field-name "second_column_name_that_is_even_more_over_the_top_with_its_unnecessarily_expansive_wording"
       :base-type  :type/Text}]
     [["First row, first column" "First row, second column"]
      ["Second row, first column" "Second row, second column"]]]]))

(deftest long-native-query-names-sandboxed-basic-test
  (testing "Issue #66405: Sandboxing with native SQL query should work with long column names"
    (data/dataset long-names-dataset
      (met/with-gtaps! {:gtaps {:long_table {:query (mt/native-query {:query "SELECT * FROM LONG_TABLE"})}}}
        (is (=? {:status "completed"
                 :row_count 2}
                (mt/user-http-request :rasta :post 202 "dataset"
                                      (mt/mbql-query long_table {:limit 5}))))))))

(deftest long-native-query-names-sandboxed-row-filtering-test
  (testing "Issue #66405: with row filtering (verifies sandbox is actually applied)"
    (data/dataset long-names-dataset
      (met/with-gtaps! {:gtaps {:long_table {:query (mt/native-query {:query "SELECT * FROM LONG_TABLE WHERE LONG_TABLE.COLUMN_NAME_WITH_AN_INCREDIBLY_VERBOSE_AND_EXCEEDINGLY_DETAILED_DESCRIPTION_THAT_NEVER_SEEMS_TO_END LIKE 'First%'"})}}}
        (let [result (mt/user-http-request :rasta :post 202 "dataset"
                                           (mt/mbql-query long_table))]
          (is (=? {:status    "completed"
                   :row_count 1}
                  result))
          (is (= "First row, first column"
                 ;; The first column (index 0) is the auto-generated ID, the text column is at index 1
                 (-> result :data :rows first second))))))))

(deftest long-native-query-names-sandboxed-column-filtering-test
  (testing "Issue #66405: with column restriction (only returns subset of columns)"
    (data/dataset long-names-dataset
      (met/with-gtaps! {:gtaps {:long_table {:query (mt/native-query {:query "SELECT COLUMN_NAME_WITH_AN_INCREDIBLY_VERBOSE_AND_EXCEEDINGLY_DETAILED_DESCRIPTION_THAT_NEVER_SEEMS_TO_END FROM LONG_TABLE"})}}}
        (let [result (mt/user-http-request :rasta :post 202 "dataset"
                                           (mt/mbql-query long_table))]
          (is (=? {:status    "completed"
                   :row_count 2}
                  result))
          ;; Should only have 1 column (the long-named one), not 2 text columns + ID
          (is (= 1 (count (-> result :data :cols))))
          (is (= [["First row, first column"]
                  ["Second row, first column"]]
                 (-> result :data :rows))))))))

(deftest long-native-query-names-sandboxed-attribute-test
  (testing "Issue #66405: with attribute-based sandbox (no query, just remappings)"
    (data/dataset long-names-dataset
      (met/with-gtaps! {:gtaps      {:long_table {:remappings {:col1 ["variable" [:field (data/id :long_table :column_name_with_an_incredibly_verbose_and_exceedingly_detailed_description_that_never_seems_to_end) nil]]}}}
                        :attributes {:col1 "First row, first column"}}
        (let [result (mt/user-http-request :rasta :post 202 "dataset"
                                           (mt/mbql-query long_table))]
          (is (=? {:status    "completed"
                   :row_count 1}
                  result))
          (is (= ["First row, first column" "First row, second column"]
                 (->> result :data :rows first (drop 1)))))))))

(defn- select-star-native-sandbox-def [table-key]
  {:query (lib/native-query (mt/metadata-provider)
                            (sandboxing-test/format-honeysql {:select [:*], :from [[(sandboxing-test/identifier table-key)]]}))})

(deftest join-native-sandbox-with-empty-result-metadata-test
  (testing "A native sandbox card with empty result metadata should return columns (#74173)"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:nested-queries :left-join :inner-join]})
      (met/with-gtaps! {:gtaps {:categories (select-star-native-sandbox-def :categories)
                                :venues     (select-star-native-sandbox-def :venues)}}
        (let [card-id (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :categories))
              mp      (lib.tu/merged-mock-metadata-provider
                       (mt/metadata-provider)
                       {:cards [{:id card-id, :result-metadata []}]})
              categories         (lib.metadata/table mp (mt/id :categories))
              venues             (lib.metadata/table mp (mt/id :venues))
              category-id        (lib.metadata/field mp (mt/id :categories :id))
              venues-id          (lib.metadata/field mp (mt/id :venues :id))
              venues-category-id (lib.metadata/field mp (mt/id :venues :category_id))
              query   (-> (lib/query mp categories)
                          (lib/join (-> (lib/join-clause venues [(lib/= category-id venues-category-id)])
                                        (lib/with-join-strategy :inner-join)
                                        (lib/with-join-alias "Venues")))
                          (lib/order-by (lib/with-join-alias venues-id "Venues"))
                          (lib/limit 2))]
          (mt/with-native-query-testing-context query
            (is (= [[4 "Asian" 1 "Red Medicine" 4 10.0646 -165.374 3]
                    [11 "Burger" 2 "Stout Burgers & Beers" 11 34.0996 -118.329 2]]
                   (mt/formatted-rows [int str int str int 4.0 4.0 int]
                                      (qp/process-query query))))))))))

(deftest unix-timestamp-coercion-with-mbql-sandbox-test
  (testing "UNIX timestamp coercion should be applied when querying through an MBQL sandbox (#69867)"
    (mt/test-drivers (e2e-test-drivers)
      ;; Use venues.price (an integer column) and temporarily give it a UNIX timestamp coercion strategy.
      ;; With coercion applied, price values (1-4) become timestamps near the Unix epoch.
      ;; Without coercion, they come back as raw integers.
      (met/with-gtaps! {:gtaps      {:venues {:query (mt/mbql-query venues)}}
                        :attributes {}}
        (tu/with-temp-vals-in-db :model/Field (mt/id :venues :price)
                                 {:coercion_strategy :Coercion/UNIXSeconds->DateTime
                                  :effective_type    :type/Instant}
          (let [result (mt/run-mbql-query venues {:limit 1, :order-by [[:asc $id]]})]
            ;; venues.price for venue 1 is 3; with coercion this becomes 1970-01-01T00:00:03Z
            ;; The native_form SQL should contain a timestamp coercion expression
            (is (string? (-> result mt/rows first last))
                "Price column should be coerced to a timestamp string, not returned as a raw integer")))))))

(deftest unix-timestamp-coercion-with-native-sandbox-test
  (testing "UNIX timestamp coercion should be applied when querying through a native SQL sandbox (#69867)"
    (mt/test-drivers (e2e-test-drivers)
      ;; Use venues.price (an integer column) and temporarily give it a UNIX timestamp coercion strategy.
      ;; With coercion applied, price values (1-4) become timestamps near the Unix epoch.
      ;; Without coercion, they come back as raw integers.
      (met/with-gtaps! {:gtaps      {:venues {:query (mt/native-query
                                                      {:query (sandboxing-test/format-honeysql
                                                               {:select   [:*]
                                                                :from     [[(sandboxing-test/identifier :venues)]]
                                                                :order-by [[(sandboxing-test/identifier :venues :id) :asc]]})})}}
                        :attributes {}}
        (tu/with-temp-vals-in-db :model/Field (mt/id :venues :price)
                                 {:coercion_strategy :Coercion/UNIXSeconds->DateTime
                                  :effective_type    :type/Instant}
          (let [result (mt/run-mbql-query venues {:limit 1, :order-by [[:asc $id]]})]
            ;; BUG (#69867): With a native SQL sandbox, the coercion is NOT applied.
            (is (string? (-> result mt/rows first last))
                "Price column should be coerced to a timestamp string, not returned as a raw integer")))))))

(deftest unix-timestamp-coercion-with-native-sandbox-and-multiple-stages-test
  (testing "UNIX timestamp coercion should be applied when querying through a native SQL sandbox (#69867)"
    (mt/test-drivers (e2e-test-drivers)
      ;; Use venues.price (an integer column) and temporarily give it a UNIX timestamp coercion strategy.
      ;; With coercion applied, price values (1-4) become timestamps near the Unix epoch.
      ;; Without coercion, they come back as raw integers.
      (testing "and a multi-stage query should apply coercion exactly once (no double-coercion)"
        (met/with-gtaps! {:gtaps      {:venues {:query (mt/native-query
                                                        {:query (sandboxing-test/format-honeysql
                                                                 {:select   [:*]
                                                                  :from     [[(sandboxing-test/identifier :venues)]]
                                                                  :order-by [[(sandboxing-test/identifier :venues :id) :asc]]})})}}
                          :attributes {}}
          (tu/with-temp-vals-in-db :model/Field (mt/id :venues :price)
                                   {:coercion_strategy :Coercion/UNIXSeconds->DateTime
                                    :effective_type    :type/Instant}
            ;; A 2-stage query: inner stage selects from venues, outer stage wraps it.
            ;; With sandboxing this becomes 3 levels deep. Coercion must be applied only in the
            ;; innermost stage (closest to the table), not re-applied in outer stages.
            ;; If double-coerced, the value would be wildly wrong (treating a timestamp as seconds
            ;; and adding it to epoch again).
            (let [mp     (mt/metadata-provider)
                  base   (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                             (lib/order-by (lib.metadata/field mp (mt/id :venues :id)))
                             (lib/limit 1)
                             lib/append-stage)
                  field  (lib.metadata/field mp (mt/id :venues :price))
                  price  (m/find-first #(= (:name field) (:name %))
                                       (lib/filterable-columns base))
                  query  (lib/filter base (lib/< price "2037-12-31"))
                  [row]  (-> query qp/process-query mt/rows)]
              ;; price=3 → coerced once → "1970-01-01T00:00:03Z"
              ;; price=3 → coerced twice → would be an enormous date or an error
              (is (string? (last row))
                  "Price column should be coerced to a timestamp string")
              (is (str/starts-with? (last row) "1970-01-01")
                  "Price should be coerced exactly once, producing a date near the Unix epoch"))))))))

(deftest explicit-fields-not-exposed-by-sandbox-card-test
  (testing "a query selecting a field that the sandbox card does not expose still runs (#66617)"
    (mt/test-drivers #{:h2}
      (met/with-gtaps! {:gtaps      {:venues {:remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}
                                              :query      (mt.tu/restricted-column-query (mt/id))}}
                        :attributes {"cat" 50}}
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                        (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))
                                          (lib.metadata/field mp (mt/id :venues :name))
                                          (lib.metadata/field mp (mt/id :venues :price))]))]
          (is (= [:id :name]
                 (->> (qp/process-query query)
                      mt/cols
                      (map (comp keyword u/lower-case-en :name)))))
          (is (= 2 (count (first (mt/rows (qp/process-query query)))))))))))
