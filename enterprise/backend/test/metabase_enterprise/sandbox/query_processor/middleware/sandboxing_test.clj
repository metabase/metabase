(ns ^:mb/driver-tests metabase-enterprise.sandbox.query-processor.middleware.sandboxing-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-test]}
                                                            metabase.test.data/query          {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase-enterprise.sandbox.query-processor.middleware.sandboxing-test]}}}}}}
  (:require
   [clojure.core.async :as a]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [medley.core :as m]
   [metabase-enterprise.sandbox.query-processor.middleware.sandboxing :as sandboxing]
   [metabase-enterprise.sandbox.test-util :as mt.tu]
   [metabase-enterprise.test :as met]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.util :as driver.u]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.lib.util :as lib.util]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.cache-test :as cache-test]
   [metabase.query-processor.middleware.permissions :as qp.perms]
   [metabase.query-processor.middleware.process-userland-query-test :as process-userland-query-test]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.pivot :as qp.pivot]
   [metabase.query-processor.pivot.test-util :as qp.pivot.test-util]
   [metabase.query-processor.preprocess :as qp.preprocess]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.streaming.test-util :as streaming.test-util]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.util :as qp.util]
   [metabase.query-processor.util.add-alias-info :as add]
   [metabase.request.core :as request]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def sandboxing-disabled-error #"Sandboxing is a paid feature")

(defn- identifier
  ([table-key]
   (qp.store/with-metadata-provider (mt/id)
     (sql.qp/->honeysql (or driver/*driver* :h2)
                        (lib.metadata/table (qp.store/metadata-provider) (mt/id table-key)))))

  ([table-key field-key]
   (let [field-id (mt/id table-key field-key)
         field-name (t2/select-one-fn :name :model/Field :id field-id)]
     (qp.store/with-metadata-provider (mt/id)
       (sql.qp/->honeysql
        (or driver/*driver* :h2)
        [:field {:lib/uuid          (str (random-uuid))
                 ::add/source-table (mt/id table-key)
                 ::add/source-alias field-name
                 ::add/desired-alias field-name}
         field-id])))))

(defn- venues-category-mbql-gtap-def []
  {:query (mt/mbql-query venues)
   :remappings {:cat ["variable" [:field (mt/id :venues :category_id) nil]]}})

(defn- venues-price-mbql-gtap-def []
  {:query (mt/mbql-query venues)
   :remappings {:price ["variable" [:field (mt/id :venues :price) nil]]}})

(defn- checkins-user-mbql-gtap-def []
  {:query (mt/mbql-query checkins {:filter [:> $date "2014-01-01"]})
   :remappings {:user ["variable" [:field (mt/id :checkins :user_id) nil]]}})

(defn- format-honeysql [honeysql]
  (let [add-top-1000 (fn [honeysql]
                       (-> honeysql
                           (dissoc :select)
                           (assoc :select-top (into [[:inline 1000]] (:select honeysql)))))
        honeysql (cond-> honeysql
                   (= driver/*driver* :sqlserver)
                   add-top-1000

                   ;; SparkSQL has to have an alias source table (or at least our driver is written as if it has to
                   ;; have one.) HACK
                   (= driver/*driver* :sparksql)
                   (update :from (fn [[table]]
                                   [[table [(sql.qp/->honeysql
                                             :sparksql
                                             (h2x/identifier :table-alias @(resolve 'metabase.driver.sparksql/source-table-alias)))]]])))]
    (first (sql.qp/format-honeysql driver/*driver* honeysql))))

(defn- venues-category-native-sandbox-def []
  (driver/with-driver (or driver/*driver* :h2)
    (assert (driver.u/supports? driver/*driver* :native-parameters (mt/db)))
    {:query (mt/native-query
             {:query
              (format-honeysql
               {:select [:*]
                :from [[(identifier :venues)]]
                :where [:=
                        (identifier :venues :category_id)
                        [:raw "{{cat}}"]]
                :order-by [[(identifier :venues :id) :asc]]})

              :template_tags
              {:cat {:name "cat" :display_name "cat" :type "number" :required true}}})
     :remappings {:cat ["variable" ["template-tag" "cat"]]}}))

(defn- parameterized-sql-with-join-sandbox-def
  "A SQL query for `CHECKINS` that only returns `ID` and `USER_ID`. It includes a join against `VENUES`."
  []
  (driver/with-driver (or driver/*driver* :h2)
    (assert (driver.u/supports? driver/*driver* :native-parameters (mt/db)))
    {:query (mt/native-query
             {:query
              (format-honeysql
               {:select [[(identifier :checkins :id)]
                         [(identifier :checkins :user_id)]
                         ;; these columns are ILLEGAL, you're NOT allowed to add columns not in the original table.
                         ;; We should complain loudly and then ignore them.
                         [(identifier :venues :name)]
                         [(identifier :venues :category_id)]]
                :from [[(identifier :checkins)]]
                :left-join [[(identifier :venues)]
                            [:= (identifier :checkins :venue_id) (identifier :venues :id)]]
                :where [:=
                        (identifier :checkins :user_id)
                        [:raw "{{user}}"]]
                :order-by [[(identifier :checkins :id) :asc]]})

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
              (format-honeysql
               {:select [[(identifier :venues :id)]
                         [(identifier :venues :name)]]
                :from [[(identifier :venues)]]
                :order-by [[(identifier :venues :id) :asc]]})})}))

(defn- run-venues-count-query []
  (mt/format-rows-by
   [int]
   (mt/rows
    (mt/run-mbql-query venues {:aggregation [[:count]]}))))

(defn- run-checkins-count-broken-out-by-price-query []
  (mt/format-rows-by
   [#(some-> % int) int]
   (mt/rows
    (mt/run-mbql-query checkins
      {:aggregation [[:count]]
       :order-by [[:asc $venue_id->venues.price]]
       :breakout [$venue_id->venues.price]}))))

(defn- apply-row-level-permissions [query]
  (-> (lib/query (mt/metadata-provider) query)
      (#'sandboxing/apply-sandboxing)))

(deftest middleware-test
  (testing "Make sure the middleware does the correct transformation given the GTAPs we have"
    (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                              :venues (dissoc (venues-price-mbql-gtap-def) :query)}
                      :attributes {"user" 5, "price" 1}}
      (testing "Should add a filter for attributes-only GTAP"
        (is (=? (mt/$ids checkins
                  {:stages [{:source-table $$checkins
                             :fields [[:field {} %id]
                                      [:field {} %date]
                                      [:field {} %user_id]
                                      [:field {} %venue_id]]
                             :filters [;; This still gets :default bucketing! auto-bucket-datetimes
                                       ;; puts :day bucketing on both parts of this filter, since it's
                                       ;; matching a YYYY-mm-dd string. Then optimize-temporal-clauses
                                       ;; sees that the
                                       ;; :type/Date column already has :day
                                       ;; granularity, and switches both to :default
                                       [:>
                                        {}
                                        [:field {:temporal-unit :default} %date]
                                        [:absolute-datetime {} #t "2014-01-01" :default]]
                                       [:=
                                        {}
                                        [:field {} %user_id]
                                        [:value
                                         {:base-type :type/Integer
                                          :semantic-type :type/FK
                                          :database-type "INTEGER"}
                                         5]]]
                             ::sandboxing/sandbox? true
                             :query-permissions/sandboxed-table $$checkins}
                            {:joins [{:stages [{:source-table $$venues
                                                :fields [[:field {} %venues.id]
                                                         [:field {} %venues.name]
                                                         [:field {} %venues.category_id]
                                                         [:field {} %venues.latitude]
                                                         [:field {} %venues.longitude]
                                                         [:field {} %venues.price]]
                                                :filters [[:=
                                                           {}
                                                           [:field {} %venues.price]
                                                           [:value
                                                            {:base-type :type/Integer
                                                             :semantic-type :type/Category
                                                             :database-type "INTEGER"}
                                                            1]]]
                                                ::sandboxing/sandbox? true
                                                :query-permissions/sandboxed-table $$venues}]
                                      :alias "v"
                                      :strategy :left-join
                                      :conditions [[:=
                                                    {}
                                                    [:field {} %venue_id]
                                                    [:field {:join-alias "v"} %venues.id]]]}]
                             :aggregation [[:count {}]]}]

                   ::sandboxing/original-metadata [{:base_type :type/Integer
                                                    :semantic_type :type/Quantity
                                                    :name          "count"
                                                    :display_name  "Count"
                                                    :source        :aggregation
                                                    :field_ref     [:aggregation 0]}]})
                (apply-row-level-permissions
                 (mt/mbql-query checkins
                   {:aggregation [[:count]]
                    :joins [{:source-table $$venues
                             :alias "v"
                             :strategy :left-join
                             :condition [:= $venue_id &v.venues.id]}]}))))))))

(defn- sandboxed-tables
  [query]
  (let [acc (volatile! [])]
    (walk/postwalk
     (fn [form]
       (when (and (map? form) (::sandboxing/sandbox? form))
         (vswap! acc conj (:query-permissions/sandboxed-table form)))
       form)
     (#'sandboxing/apply-sandboxing query))
    @acc))

(deftest sandboxing-applies-inside-cte-body-and-set-operation-branch-test
  (testing "sandboxing descends into CTE bodies and set-operation branches"
    (met/with-gtaps! {:gtaps {:venues (venues-price-mbql-gtap-def)}
                      :attributes {"price" 1}}
      (let [mp       (mt/metadata-provider)
            venues   (lib.metadata/table mp (mt/id :venues))
            checkins (lib.metadata/table mp (mt/id :checkins))
            just-id  (fn [t]
                       (let [q (lib/query mp t)]
                         (lib/with-fields q [(lib.tu.notebook/find-col-with-spec
                                              q (lib/visible-columns q) (:display-name t) "ID")])))]
        (testing "a sandboxed table referenced inside a CTE body gets the sandbox applied"
          (is (= [(mt/id :venues)]
                 (sandboxed-tables (lib/wrap-as-cte (lib/query mp venues) "v_cte")))))
        (testing "a sandboxed table referenced inside a set-operation branch gets the sandbox applied"
          (is (= [(mt/id :venues)]
                 (sandboxed-tables (lib/wrap-as-cte (lib/union-all [(just-id venues) (just-id checkins)])
                                                    "events")))))))))

(defn- venues-query-sandbox-def
  "A sandbox on VENUES that reads them with `query`, and returns those whose PRICE equals the user's login attribute
  `price`, which is 1."
  [query]
  {:gtaps      {:venues {:query      query
                         :remappings {:price ["dimension" [:field (mt/id :venues :price) nil]]}}}
   :attributes {"price" "1"}})

(defn- venues-query []
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id :venues)))))

(defn- queries-of-venues
  "Queries that return one row for each venue, by what they read."
  []
  (let [venues  (venues-query)
        id      (comp first lib/returned-columns)
        join-on (fn [query joined]
                  (lib/join query (-> (lib/join-clause joined [(lib/= (id query) (id joined))] :inner-join)
                                      (lib/with-join-fields :none))))
        mp      (lib.tu/mock-metadata-provider
                 (mt/metadata-provider)
                 {:cards [{:id 1, :name "Venues", :database-id (mt/id), :dataset-query venues}
                          {:id 2, :name "CTE", :database-id (mt/id), :dataset-query (lib/wrap-as-cte venues "a")}]})
        card    #(lib/query mp (lib.metadata/card mp %))]
    {"the table"                                       venues
     "the table joined to itself"                      (join-on venues venues)
     "the table in a CTE named like the sandbox's CTE" (lib/wrap-as-cte venues "a")
     "the table in a union"                            (lib/wrap-as-cte (lib/union [venues venues]) "a")
     "a card"                                          (card 1)
     "a card joined to itself"                         (join-on (card 1) (card 1))
     "a card whose query declares a CTE"               (card 2)}))

(deftest sandbox-query-with-ctes-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :left-join], :+parent :sql})
    (testing "a sandbox can have a query that declares CTEs (QUE-1512)"
      (met/with-gtaps! (venues-query-sandbox-def (reduce lib/wrap-as-cte (venues-query) ["a" "b"]))
        (doseq [[label query] (queries-of-venues)]
          (testing (str "when the user's query reads " label)
            (is (= 22 (count (mt/rows (qp/process-query query)))))))
        (testing "the CTEs of a sandbox are not mixed up with CTEs of the user's query that have the same :lib/uuid"
          (let [card-id       (t2/select-one-fn :card_id :model/Sandbox :table_id (mt/id :venues))
                sandbox-query (t2/select-one-fn :dataset_query :model/Card :id card-id)
                one-venue     (select-keys (lib/limit (venues-query) 1) [:lib/type :stages])
                ctes          (mapv #(assoc % :query (lib.util/fresh-uuids one-venue))
                                    (lib/ctes sandbox-query))]
            (is (= 2 (count ctes)))
            (is (= 22 (count (mt/rows (qp/process-query (assoc (venues-query) :ctes ctes))))))))))))

(deftest sandbox-query-with-ctes-permissions-test
  (testing "it makes no difference to permissions whether a sandbox reads its table in a CTE (QUE-1512)"
    (letfn [(source-ids [sandbox-query-fn]
              (met/with-gtaps! (venues-query-sandbox-def (sandbox-query-fn (venues-query)))
                (update-vals (queries-of-venues)
                             #(update-vals (query-perms/query->source-ids (qp.preprocess/preprocess %))
                                           (fn [ids]
                                             (if (= ids #{(mt/id :venues)}) :venues ids))))))]
      (let [without-cte (source-ids identity)]
        (is (= {:table-ids :venues, :table-query-ids :venues} (get without-cte "the table")))
        (is (= {:table-ids :venues, :card-ids #{1}} (get without-cte "a card")))
        (is (= {:table-ids :venues, :table-query-ids :venues} (get without-cte "the table in a union")))
        (is (= without-cte (source-ids #(lib/wrap-as-cte % "a"))))
        (is (= without-cte (source-ids #(lib/wrap-as-cte (lib/union [% %]) "a"))))))))

(defn- venues-joining-categories-cte
  "Queries of VENUES that inner join a CTE that reads CATEGORIES, by where they declare the CTE."
  []
  (let [venues     (venues-query)
        mp         (mt/metadata-provider)
        categories (lib/wrap-as-cte (lib/query mp (lib.metadata/table mp (mt/id :categories))) "c")
        with-cte   (assoc venues :ctes (lib/ctes categories))
        cte        (last (lib/ctes with-cte))
        join-on    (fn [query joined id]
                     (lib/join query (-> (lib/join-clause joined
                                                          [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                  id)]
                                                          :inner-join)
                                         (lib/with-join-fields :none))))]
    {"the query" (join-on with-cte cte (first (lib/returned-columns with-cte cte)))
     "the join"  (join-on venues categories (first (lib/returned-columns categories)))}))

(deftest sandbox-with-cte-on-another-sandboxed-table-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :left-join], :+parent :sql})
    (testing "a sandboxed table is still sandboxed when the sandbox of another table reads it in a CTE"
      (doseq [declared-in ["the query" "the join"]]
        (testing (str "the CTE is declared in " declared-in)
          (met/with-gtaps! {:gtaps      {:venues     {:query (get (venues-joining-categories-cte) declared-in)}
                                         :categories {:remappings
                                                      {:cat ["dimension" [:field (mt/id :categories :id) nil]]}}}
                            :attributes {"cat" "50"}}
            (is (= 10 (count (mt/rows (qp/process-query (venues-query))))))))))))

(defn- venues-joining-categories-in-cte
  "A query that reads VENUES and joins CATEGORIES in the body of a CTE."
  []
  (let [mp    (mt/metadata-provider)
        field #(lib.metadata/field mp (mt/id %1 %2))]
    (-> (venues-query)
        (lib/join (lib/join-clause (lib.metadata/table mp (mt/id :categories))
                                   [(lib/= (field :venues :category_id) (field :categories :id))]
                                   :inner-join))
        (lib/wrap-as-cte "a"))))

(deftest sandbox-with-cte-on-table-without-query-permissions-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:stage-ctes :left-join], :+parent :sql})
    (testing "a sandbox reads a table in a CTE, and the user has no permissions to query that table"
      (doseq [declared-in ["the query" "the join"]]
        (testing (str "the CTE is declared in " declared-in)
          (met/with-gtaps! {:gtaps {:venues {:query (get (venues-joining-categories-cte) declared-in)}}}
            (testing "the user can query the sandboxed table"
              (is (= 100 (count (mt/rows (qp/process-query (venues-query)))))))
            (testing "the user's own query can't read the other table"
              (doseq [[label query] (assoc (update-keys (venues-joining-categories-cte)
                                                        #(str "in a CTE declared in " %))
                                           "in a join in a CTE that reads the sandboxed table"
                                           (venues-joining-categories-in-cte))]
                (testing label
                  (is (thrown-with-msg?
                       clojure.lang.ExceptionInfo
                       #"You do not have permissions to run this query"
                       (qp/process-query query))))))))))))

(deftest middleware-native-query-test
  (testing "Make sure the middleware does the correct transformation given the GTAPs we have"
    (testing "Should substitute appropriate value in native query"
      (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}
                        :attributes {"cat" 50}}
        (is (=? (mt/$ids nil
                  {:database (mt/id)
                   :stages [{:lib/type :mbql.stage/native
                             :native (str "SELECT * FROM \"PUBLIC\".\"VENUES\" "
                                          "WHERE \"PUBLIC\".\"VENUES\".\"CATEGORY_ID\" = 50 "
                                          "ORDER BY \"PUBLIC\".\"VENUES\".\"ID\" ASC")
                             :query-permissions/sandboxed-table $$venues
                             :params []}
                            {:aggregation [[:count {}]]}]

                   ::sandboxing/original-metadata [{:base_type :type/Integer
                                                    :semantic_type :type/Quantity
                                                    :name          "count"
                                                    :display_name  "Count"
                                                    :source        :aggregation
                                                    :field_ref     [:aggregation 0]}]})
                (apply-row-level-permissions
                 (mt/mbql-query venues
                   {:aggregation [[:count]]}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                END-TO-END TESTS                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; ->honeysql is not implemented for mongo
(defn- e2e-test-drivers []
  (into #{}
        (filter #(isa? driver/hierarchy % :sql))
        (mt/normal-drivers-with-feature :nested-queries)))

(defmacro ^:private fails-without-token
  "built to make small assertions that sandboxing DOES NOT WORK without a valid token enabling the feature, and that
  instead an exception is thrown informing the user that sandboxing is disabled."
  [& body]
  `(testing "and it fails when the feature isn't available"
     (mt/with-premium-features #{}
       (~'is (~'thrown-with-msg? clojure.lang.ExceptionInfo sandboxing-disabled-error ~@body)))))

(deftest e2e-test-1
  (mt/test-drivers (e2e-test-drivers)
    (testing "Basic test around querying a table by a user with segmented only permissions and a GTAP question that is a native query"
      (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}, :attributes {"cat" 50}}
        (is (= [[10]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest native-sandbox-metadata-query-keeps-outer-query-cancelable-test
  (testing "The query that fetches a native sandbox's metadata leaves the outer query cancelable"
    (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}, :attributes {"cat" 50}}
      (let [canceled-chan (a/promise-chan)
            execute       qp.pipeline/*execute*
            calls         (atom 0)
            driver-saw    (atom nil)]
        (binding [qp.pipeline/*canceled-chan* canceled-chan
                  qp.pipeline/*execute*       (fn [driver query respond]
                                                (if (= 1 (swap! calls inc))
                                                  (execute driver query respond)
                                                  ;; The outer query: cancel the request, and see whether its driver hears it.
                                                  (do
                                                    (a/>!! canceled-chan ::canceled)
                                                    (reset! driver-saw (a/poll! qp.pipeline/*canceled-chan*))
                                                    nil)))]
          ;; The canceled outer query returns no rows, which the row helpers reject.
          (try
            (run-venues-count-query)
            (catch Exception _)))
        (testing "the metadata query runs first, then the outer query, which hears the cancel"
          (is (= 2 @calls))
          (is (= ::canceled @driver-saw)))))))

(deftest metric-on-natively-sandboxed-table-test
  (testing "A :metric reference on a natively-sandboxed table should succeed (#76044)"
    (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}, :attributes {"cat" 50}}
      (let [mp           (mt/metadata-provider)
            metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                             (lib/aggregate (lib/count)))]
        ;; the sandboxing path needs a real Card in the app DB; a mock MP wouldn't trigger the sandboxing middleware
        #_{:clj-kondo/ignore [:discouraged-var]}
        (mt/with-temp [:model/Card {metric-id :id} {:name          "Sandboxed Venues Count"
                                                    :type          :metric
                                                    :database_id   (mt/id)
                                                    :table_id      (mt/id :venues)
                                                    :dataset_query metric-query}]
          (let [mp         (mt/metadata-provider)
                user-query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                               (lib/aggregate (lib.metadata/metric mp metric-id)))]
            (is (= [[10]]
                   (mt/format-rows-by [int] (mt/rows (qp/process-query user-query)))))))))))

(deftest e2e-test-2
  (mt/test-drivers (e2e-test-drivers)
    (testing "Basic test around querying a table by a user with segmented only permissions and a GTAP question that is MBQL"
      (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}, :attributes {"cat" 50}}
        (is (= [[10]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest sandbox-on-sensitive-field-test
  (testing "a sandbox can filter on a :sensitive column even though the sandboxed user can't reference it"
    (tu/with-temp-vals-in-db :model/Field (mt/id :venues :price) {:visibility_type :sensitive}
      (met/with-gtaps! {:gtaps {:venues (venues-price-mbql-gtap-def)}, :attributes {"price" 1}}
        (is (= [[22]]
               (run-venues-count-query)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"not available for querying"
             (qp/process-query (mt/mbql-query venues {:fields [$price]}))))))))

(deftest e2e-api-key-user-attributes-ignored-test
  (testing (str "login_attributes stored on an API-key pseudo-user are not used for sandboxing (UXW-4240); the "
                "query should fail with a missing-attribute error rather than using the stored attributes")
    #_{:clj-kondo/ignore [:discouraged-var]}
    (mt/with-temp [:model/User {api-key-user-id :id} {:type :api-key}]
      ;; `:attributes` writes `login_attributes` straight to the app DB; attributes on API-key users can't be set
      ;; via the API but may exist in the wild
      (met/with-gtaps-for-user! api-key-user-id {:gtaps      {:venues (venues-category-mbql-gtap-def)}
                                                 :attributes {"cat" 50}}
        (is (= {"cat" "50"}
               (t2/select-one-fn :login_attributes :model/User :id api-key-user-id))
            "sanity check: the attributes really are stored on the API-key user's row")
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Query requires user attribute `cat`"
             (run-venues-count-query)))))))

(deftest e2e-test-3
  (mt/test-drivers (e2e-test-drivers)
    (testing (str "When processing a query that requires a user attribute and that user attribute isn't there, throw an "
                  "exception letting the user know it's missing")
      (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}, :attributes {"something_random" 50}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Query requires user attribute `cat`"
             (mt/run-mbql-query venues {:aggregation [[:count]]})))
        (fails-without-token (mt/run-mbql-query venues {:aggregation [[:count]]}))))))

(deftest e2e-test-4
  (mt/test-drivers (e2e-test-drivers)
    (testing (str "When processing a query that requires a user attribute and that user attribute is nil, throw an "
                  "exception letting the user know it's missing")
      (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}, :attributes {"cat" nil}}
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"Query requires user attribute `cat`"
             (mt/run-mbql-query venues {:aggregation [[:count]]})))
        (fails-without-token (mt/run-mbql-query venues {:aggregation [[:count]]}))))))

(deftest e2e-test-5
  (mt/test-drivers (e2e-test-drivers)
    (testing "Another basic test, same as above, but with a numeric string that needs to be coerced"
      (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}, :attributes {"cat" "50"}}
        (is (= [[10]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest e2e-uncoerceable-attribute-fails-closed-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "uncoerceable user attribute does not silently drop the sandbox filter (#81821)"
      (testing "integer column"
        (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}, :attributes {"cat" "a"}}
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"User attribute `cat` value `a` cannot be coerced"
               (run-venues-count-query)))))
      (testing "float column"
        (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)
                                           :remappings {:cat ["variable" [:field (mt/id :venues :latitude) nil]]}}}
                          :attributes {"cat" "a"}}
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"User attribute `cat` value `a` cannot be coerced"
               (run-venues-count-query))))))))

(deftest e2e-unusable-attribute-value-fails-closed-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "a list, empty or blank user attribute throws instead of dropping the sandbox filter"
      (doseq [[sandbox-type sandbox-def] {"MBQL"   venues-category-mbql-gtap-def
                                          "native" venues-category-native-sandbox-def}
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
                   (run-venues-count-query))))))))
    (testing "a scalar attribute still returns only the sandboxed rows"
      (doseq [[sandbox-type sandbox-def] {"MBQL"   venues-category-mbql-gtap-def
                                          "native" venues-category-native-sandbox-def}
              attr-value                 ["50" 50]]
        (testing (format "%s sandbox, attribute %s" sandbox-type (pr-str attr-value))
          (met/with-gtaps! {:gtaps {:venues (sandbox-def)}, :attributes {"cat" attr-value}}
            (is (= [[10]]
                   (run-venues-count-query)))))))))

(deftest e2e-test-6
  (mt/test-drivers (e2e-test-drivers)
    (testing "Another basic test, this one uses a stringified float for the login attribute"
      (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)
                                         :remappings {:cat ["variable" [:field (mt/id :venues :latitude) nil]]}}}
                        :attributes {"cat" "34.1018"}}
        (is (= [[3]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest e2e-test-7
  (mt/test-drivers (e2e-test-drivers)
    (testing "Tests that users can have a different parameter name in their query than they have in their user attributes"
      (met/with-gtaps! {:gtaps {:venues {:query (:query (venues-category-native-sandbox-def))
                                         :remappings {:something.different ["variable" ["template-tag" "cat"]]}}}
                        :attributes {"something.different" 50}}
        (is (= [[10]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest e2e-test-8
  (mt/test-drivers (e2e-test-drivers)
    (testing "Make sure that you can still use a SQL-based GTAP without needing to have SQL read perms for the Database"
      (met/with-gtaps! {:gtaps {:venues (venue-names-native-sandbox-def)}}
        (is (= [[1 "Red Medicine"] [2 "Stout Burgers & Beers"]]
               (mt/formatted-rows
                [int str]
                (mt/run-mbql-query venues
                  {:limit 2, :order-by [[:asc [:field (mt/id :venues :id)]]]}))))
        (fails-without-token (mt/run-mbql-query venues
                               {:limit 2, :order-by [[:asc [:field (mt/id :venues :id)]]]}))))))

(deftest e2e-test-9
  (mt/test-drivers (e2e-test-drivers)
    (testing "When no card_id is included in the GTAP, should default to a query against the table, with the GTAP criteria applied"
      (met/with-gtaps! {:gtaps {:venues (dissoc (venues-category-mbql-gtap-def) :query)}
                        :attributes {"cat" 50}}
        (is (= [[10]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest e2e-test-10
  (mt/test-drivers (e2e-test-drivers)
    (testing "Same test as above but make sure we coerce a numeric string correctly"
      (met/with-gtaps! {:gtaps {:venues (dissoc (venues-category-mbql-gtap-def) :query)}
                        :attributes {"cat" "50"}}
        (is (= [[10]]
               (run-venues-count-query)))
        (fails-without-token (run-venues-count-query))))))

(deftest e2e-test-11
  (mt/test-drivers (e2e-test-drivers)
    (testing "Admins always bypass sandboxes, even if they are in a sandboxed group"
      (met/with-gtaps-for-user! :crowberto {:gtaps {:venues (venues-category-mbql-gtap-def)}
                                            :attributes {"cat" 50}}
        (is (= [[100]]
               (run-venues-count-query)))
        (testing "this works the same without sandboxing enabled"
          (mt/with-premium-features #{}
            (= [[100]] (run-venues-count-query))))))))

(deftest e2e-test-12
  (mt/test-drivers (e2e-test-drivers)
    (testing "A non-admin impersonating an admin (i.e. when running a public or embedded question) should always bypass sandboxes (#30535)"
      (met/with-gtaps-for-user! :rasta {:gtaps {:venues (venues-category-mbql-gtap-def)}
                                        :attributes {"cat" 50}}
        (mt/with-test-user :rasta
          (request/as-admin
            (is (= [[100]]
                   (run-venues-count-query)))))
        (mt/with-premium-features #{}
          (testing "This works the same without sandboxing enabled"
            (mt/with-test-user :rasta
              (request/as-admin
                (= [[100]]
                   (run-venues-count-query))))))))))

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

(deftest e2e-test-14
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
      (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                                :venues nil}
                        :attributes {"user" 5}}
        (is (= [[1 10] [2 36] [3 4] [4 5]]
               (run-checkins-count-broken-out-by-price-query)))
        (fails-without-token (run-checkins-count-broken-out-by-price-query))))))

(deftest e2e-fks-test-2
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing (str "Test that we're able to use a GTAP for an FK related table. For this test, the user has segmented "
                  "permissions on checkins and venues, so we need to apply a GTAP to the original table (checkins) in "
                  "addition to the related table (venues). This test uses a GTAP question for both tables")
      (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                                :venues (venues-price-mbql-gtap-def)}
                        :attributes {"user" 5, "price" 1}}
        (is (= #{[nil 45] [1 10]}
               (set (run-checkins-count-broken-out-by-price-query))))
        (fails-without-token (run-checkins-count-broken-out-by-price-query))))))

(deftest e2e-fks-test-3
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing "Test that the FK related table can be a \"default\" GTAP, i.e. a GTAP where the `card_id` is nil"
      (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                                :venues (dissoc (venues-price-mbql-gtap-def) :query)}
                        :attributes {"user" 5, "price" 1}}
        (is (= #{[nil 45] [1 10]}
               (set (run-checkins-count-broken-out-by-price-query))))
        (fails-without-token (run-checkins-count-broken-out-by-price-query))))))

(deftest e2e-fks-test-4
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing (str "Test that we have multiple FK related, segmented tables. This test has checkins with a GTAP "
                  "question with venues and users having the default GTAP and segmented permissions")
      (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                                :venues (dissoc (venues-price-mbql-gtap-def) :query)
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
        (fails-without-token (mt/run-mbql-query checkins
                               {:aggregation [[:count]]
                                :order-by [[:asc $venue_id->venues.price]]
                                :breakout [$venue_id->venues.price $user_id->users.name]}))))))

(defn- run-query-returning-remark! [run-query-fn]
  (let [remark (atom nil)
        orig qp.util/query->remark]
    (with-redefs [qp.util/query->remark (fn [driver outer-query]
                                          (u/prog1 (orig driver outer-query)
                                            (reset! remark <>)))]
      (let [results (run-query-fn)]
        (or (some-> @remark (str/replace #"queryHash: \w+" "queryHash: <hash>"))
            (log/infof "NO REMARK FOUND:\n %s" (u/pprint-to-str 'red results))
            (throw (ex-info "No remark found!" {:results results})))))))

(deftest remark-test
  (testing "make sure GTAP queries still include ID of user who ran them in the remark"
    (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}
                      :attributes {"cat" 50}}
      (is (= (format "Metabase:: userID: %d queryType: MBQL queryHash: <hash> accountID: %s context: ad-hoc databaseID: %d"
                     (mt/user->id :rasta)
                     (system/site-uuid)
                     (mt/id))
             (run-query-returning-remark!
              (fn []
                (mt/user-http-request :rasta :post "dataset" (mt/mbql-query venues {:aggregation [[:count]]})))))))))

(deftest breakouts-test
  (mt/test-drivers (sandboxing-fk-sql-drivers)
    (testing "Make sure that if a GTAP is in effect we can still do stuff like breakouts (#229)"
      (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}
                        :attributes {"cat" 50}}
        (is (= [[1 6] [2 4]]
               (mt/format-rows-by
                [int int]
                (mt/rows
                 (mt/run-mbql-query venues
                   {:aggregation [[:count]]
                    :breakout [$price]})))))
        (fails-without-token (mt/run-mbql-query venues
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
          (fails-without-token (mt/with-native-query-testing-context query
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
        (fails-without-token (mt/run-mbql-query checkins {:order-by [[:asc $id]]
                                                          :limit 2}))))))

(defn- do-correct-metadata-test [f]
  (let [cols (fn []
               (mt/cols
                (mt/run-mbql-query venues
                  {:order-by [[:asc $id]]
                   :limit    2})))
        original-cols (cols)
        ;; `with-gtaps!` copies the test DB so this function will update the IDs in `original-cols` so they'll match
        ;; up with the current copy
        expected-cols (fn []
                        (for [col original-cols
                              :let [id (mt/id :venues (keyword (u/lower-case-en (:name col))))]]
                          (-> col
                              (assoc :id id
                                     :table_id (mt/id :venues))
                              ;; should return a field for the original field
                              (update :field_ref (fn [[tag _id opts]]
                                                   [tag id opts]))
                              ;; except for the fingerprint, which describes rows the sandbox hides (BOT-2115)
                              (assoc :fingerprint (symbol "nil #_\"key is not present.\""))
                              (dissoc :fk_target_field_id
                                      :lib/original-display-name
                                      :lib/transformation-added-base-type))))]
    (f {:cols cols, :expected-cols expected-cols})))

(deftest correct-metadata-test
  (testing (str "We should return the same metadata as the original Table when running a query against a sandboxed "
                "Table (EE #390)\n")
    (do-correct-metadata-test
     (fn [{:keys [cols expected-cols]}]
       (testing "A query with a simple attributes-based sandbox should have the same metadata"
         (met/with-gtaps! {:gtaps      {:venues (dissoc (venues-category-mbql-gtap-def) :query)}
                           :attributes {"cat" 50}}
           (is (=? (expected-cols)
                   (cols)))
           (fails-without-token (cols))))))))

(deftest correct-metadata-test-2
  (testing (str "We should return the same metadata as the original Table when running a query against a sandboxed "
                "Table (EE #390)\n")
    (do-correct-metadata-test
     (fn [{:keys [cols expected-cols]}]
       (testing "A query with an equivalent MBQL query sandbox should have the same metadata"
         (met/with-gtaps! {:gtaps      {:venues (venues-category-mbql-gtap-def)}
                           :attributes {"cat" 50}}
           (is (=? (expected-cols)
                   (cols)))
           (fails-without-token (cols))))))))

(deftest correct-metadata-test-3
  (testing (str "We should return the same metadata as the original Table when running a query against a sandboxed "
                "Table (EE #390)\n")
    (do-correct-metadata-test
     (fn [{:keys [cols expected-cols]}]
       (testing "A query with an equivalent native query sandbox should have the same metadata"
         (met/with-gtaps! {:gtaps {:venues {:query (mt/native-query
                                                    {:query
                                                     (str "SELECT ID, NAME, CATEGORY_ID, LATITUDE, LONGITUDE, PRICE "
                                                          "FROM VENUES "
                                                          "WHERE CATEGORY_ID = {{cat}}")

                                                     :template_tags
                                                     {:cat {:name "cat" :display_name "cat" :type "number" :required true}}})
                                            :remappings {:cat ["variable" ["template-tag" "cat"]]}}}
                           :attributes {"cat" 50}}
           (is (=? (expected-cols)
                   (cols)))
           (fails-without-token (cols))))))))

(deftest correct-metadata-test-4
  (testing (str "We should return the same metadata as the original Table when running a query against a sandboxed "
                "Table (EE #390)\n")
    (do-correct-metadata-test
     (fn [{:keys [cols expected-cols]}]
       (testing (str "If columns are removed/reordered we should still merge in metadata for the columns we're "
                     "able to match from the original Table")
         (met/with-gtaps! {:gtaps {:venues {:query (mt/native-query
                                                    {:query
                                                     (str "SELECT NAME, ID, LONGITUDE, PRICE "
                                                          "FROM VENUES "
                                                          "WHERE CATEGORY_ID = {{cat}}")

                                                     :template_tags
                                                     {:cat {:name "cat" :display_name "cat" :type "number" :required true}}})
                                            :remappings {:cat ["variable" ["template-tag" "cat"]]}}}
                           :attributes {"cat" 50}}
           (let [[id-col name-col _ _ longitude-col price-col] (expected-cols)]
             (is (=? [id-col name-col longitude-col price-col]
                     (cols)))
             (fails-without-token (cols)))))))))

(deftest sql-with-joins-test
  (testing "Should be able to use a Saved Question with no source Metadata as a GTAP (EE #525)"
    (met/with-gtaps! (mt/$ids
                       {:gtaps {:venues {:query (mt/native-query
                                                 {:query (str "SELECT DISTINCT VENUES.* "
                                                              "FROM VENUES "
                                                              "LEFT JOIN CHECKINS"
                                                              "       ON CHECKINS.VENUE_ID = VENUES.ID "
                                                              "WHERE CHECKINS.USER_ID IN ({{sandbox}})")
                                                  :template-tags {"sandbox"
                                                                  {:name "sandbox"
                                                                   :display-name "Sandbox"
                                                                   :type :text}}})
                                         :remappings {"user_id" [:variable [:template-tag "sandbox"]]}}
                                :checkins {:remappings {"user_id" [:dimension $checkins.user_id]}}}
                        :attributes {"user_id" 1}})
      (let [query (mt/mbql-query checkins
                    {:joins [{:fields :all
                              :source-table $$venues
                              :condition [:= $venue_id &Venue.venues.id]
                              :alias "Venue"}]
                     :order-by [[:asc $id]]
                     :limit 3})]
        (mt/with-native-query-testing-context query
          ;;       (4 columns from checkins)      (6 columns from venues)
          (is (= [[2 "2014-09-18T00:00:00Z" 1 31  31 "Bludso's BBQ" 5 33.8894 -118.207 2]
                  [72 "2015-04-18T00:00:00Z" 1 1  1 "Red Medicine" 4 10.0646 -165.374 3]
                  [80 "2013-12-27T00:00:00Z" 1 99 99 "Golden Road Brewing" 10 34.1505 -118.274 2]]
                 (mt/rows (qp/process-query query))))
          (fails-without-token (qp/process-query query)))))))

(deftest run-sql-queries-to-infer-columns-test
  (testing "Run SQL queries to infer the columns when used as GTAPS (#13716)\n"
    (testing "Should work with SQL queries that return less columns than there were in the original Table\n"
      (met/with-gtaps! (mt/$ids
                         {:gtaps      {:venues   {:query      (mt/native-query
                                                               {:query         (str "SELECT * "
                                                                                    "FROM VENUES "
                                                                                    "WHERE VENUES.ID IN ({{sandbox}})")
                                                                :template-tags {"sandbox"
                                                                                {:name         "sandbox"
                                                                                 :display-name "Sandbox"
                                                                                 :type         :text}}})
                                                  :remappings {"venue_id" [:variable [:template-tag "sandbox"]]}}
                                       :checkins {}}
                          :attributes {"venue_id" 1}})
        (let [venues-gtap-card-id (t2/select-one-fn :card_id :model/Sandbox
                                                    :group_id (:id &group)
                                                    :table_id (mt/id :venues))]
          (is (integer? venues-gtap-card-id))
          (testing "GTAP Card should not yet current have result_metadata"
            (is (= nil
                   (t2/select-one-fn :result_metadata :model/Card :id venues-gtap-card-id))))
          (fails-without-token (mt/run-mbql-query venues
                                 {:fields   [$id $name] ; joined fields get appended automatically because we specify :all :below
                                  :joins    [{:fields       :all
                                              :source-table $$venues
                                              :condition    [:= $id &Venue.id]
                                              :alias        "Venue"}]
                                  :order-by [[:asc $id]]
                                  :limit    3}))
          (testing "Should be able to run the query"
            (is (= [[1 "Red Medicine" 1 "Red Medicine" 4 10.0646 -165.374 3]]
                   (mt/rows
                    (mt/run-mbql-query venues
                      {:fields   [$id $name] ; joined fields get appended automatically because we specify :all :below
                       :joins    [{:fields       :all
                                   :source-table $$venues
                                   :condition    [:= $id &Venue.id]
                                   :alias        "Venue"}]
                       :order-by [[:asc $id]]
                       :limit    3})))))
          (testing "After running the query the first time, result_metadata should have been saved for the GTAP Card"
            (is (=? [{:name      "ID"
                      :base_type :type/BigInteger}
                     {:name      "NAME"
                      :base_type :type/Text}
                     {:name "CATEGORY_ID"}
                     {:name "LATITUDE"}
                     {:name "LONGITUDE"}
                     {:name "PRICE"}]
                    (t2/select-one-fn :result_metadata :model/Card :id venues-gtap-card-id)))))))))

(defn- do-with-sql-gtap! [sql f]
  (met/with-gtaps! (mt/$ids
                     {:gtaps {:venues {:query (mt/native-query
                                               {:query sql
                                                :template-tags {"sandbox"
                                                                {:name "sandbox"
                                                                 :display-name "Sandbox"
                                                                 :type :text}}})
                                       :remappings {"venue_id" [:variable [:template-tag "sandbox"]]}}
                              :checkins {}}
                      :attributes {"venue_id" 1}})
    (let [venues-gtap-card-id (t2/select-one-fn :card_id :model/Sandbox
                                                :group_id (:id &group)
                                                :table_id (mt/id :venues))]
      (is (integer? venues-gtap-card-id))
      (testing "GTAP Card should not yet current have result_metadata"
        (is (= nil
               (t2/select-one-fn :result_metadata :model/Card :id venues-gtap-card-id))))
      (f {:run-query (fn []
                       (mt/run-mbql-query venues
                         {:fields [$id $name]
                          :joins [{:fields :all
                                   :source-table $$venues
                                   :condition [:= $id &Venue.id]
                                   :alias "Venue"}]
                          :order-by [[:asc $id]]
                          :limit 3}))}))))

(deftest run-queries-to-infer-columns-error-on-column-type-changes-test
  (testing "If we have to run a query to infer columns (see above) we should validate column constraints (#14099)\n"
    (testing "Removing columns should be ok."
      (do-with-sql-gtap!
       (str "SELECT * "
            "FROM VENUES "
            "WHERE ID IN ({{sandbox}})")
       (fn [{:keys [run-query]}]
         (testing "Query without weird stuff going on should work"
           (is (= [[1 "Red Medicine" 1 "Red Medicine" 4 10.0646 -165.374 3]]
                  (mt/rows (run-query))))
           (fails-without-token (run-query))))))))

(deftest run-queries-to-infer-columns-error-on-column-type-changes-test-2
  (testing "If we have to run a query to infer columns (see above) we should validate column constraints (#14099)\n"
    (testing "Don't allow people to change the types of columns in the original Table"
      (do-with-sql-gtap!
       (str "SELECT ID, 100 AS NAME "
            "FROM VENUES "
            "WHERE ID IN ({{sandbox}})")
       (fn [{:keys [run-query]}]
         (testing "Should throw an Exception when running the query"
           (is (thrown-with-msg?
                clojure.lang.ExceptionInfo
                #"Sandbox Questions can't return columns that have different types than the Table they are sandboxing"
                (run-query))))
         (fails-without-token (run-query)))))))

(deftest run-queries-to-infer-columns-error-on-column-type-changes-test-3
  (testing "If we have to run a query to infer columns (see above) we should validate column constraints (#14099)\n"
    (testing "Don't allow people to change the types of columns in the original Table"
      (testing "Should be ok if you change the type of the column to a *SUBTYPE* of the original Type"
        (do-with-sql-gtap!
         (str "SELECT cast(ID AS bigint) AS ID, NAME, CATEGORY_ID, LATITUDE, LONGITUDE, PRICE "
              "FROM VENUES "
              "WHERE ID IN ({{sandbox}})")
         (fn [{:keys [run-query]}]
           (is (= [[1 "Red Medicine" 1 "Red Medicine" 4 10.0646 -165.374 3]]
                  (mt/rows (run-query))))
           (fails-without-token (run-query))))))))

(deftest dont-cache-sandboxes-test
  (cache-test/with-mock-cache! [save-chan]
    (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}
                      :attributes {"cat" 50}}
      (letfn [(run-query []
                (qp/process-query (assoc (mt/mbql-query venues {:aggregation [[:count]]})
                                         :cache-strategy {:type :ttl
                                                          :multiplier 60
                                                          :avg-execution-ms 10
                                                          :min_duration_ms 0})))]
        (testing "Run the query, should not be cached"
          (let [result (run-query)]
            (is (= nil
                   (:cached (:cache/details result))))
            (is (= [[10]]
                   (mt/rows result)))))
        (testing "Cache entry should be saved within 5 seconds"
          (let [[_ chan] (a/alts!! [save-chan (a/timeout 5000)])]
            (is (= save-chan
                   chan))))
        (testing "Run it again, should be cached"
          (let [result (run-query)]
            (is (true?
                 (:cached (:cache/details result))))
            (is (= [[10]]
                   (mt/rows result)))))
        (testing "Run the query with different User attributes, should not get the cached result"
          (met/with-user-attributes! :rasta {"cat" 40}
            ;; re-bind current user so updated attributes come in to effect
            (mt/with-test-user :rasta
              (is (= {"cat" "40"} ;; attributes are always stringified
                     (:login_attributes @api/*current-user*)))
              (let [result (run-query)]
                (is (= nil
                       (:cached (:cache/details result))))
                (is (= [[9]]
                       (mt/rows result)))))))))))

(deftest remapped-fks-test
  (testing "Sandboxing should work with remapped FK columns (#14629)"
    (mt/dataset test-data
      ;; set up GTAP against reviews
      (met/with-gtaps! (mt/$ids reviews
                         {:gtaps {:reviews {:remappings {"user_id" [:dimension $product_id]}}}
                          :attributes {"user_id" 1}})
        ;; grant full data perms for products
        (data-perms/set-table-permission! &group (mt/id :products) :perms/create-queries :query-builder)
        (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
        (mt/with-test-user :rasta
          (testing "Sanity check: should be able to query products"
            (is (=? {:status :completed}
                    (mt/run-mbql-query products {:limit 10}))))
          (testing "Try the sandbox without remapping in place"
            (let [result (mt/run-mbql-query reviews {:order-by [[:asc $id]]})]
              (is (=? {:status :completed
                       :row_count 8}
                      result))
              (is (= [1
                      1
                      "christ"
                      5
                      (str "Ad perspiciatis quis et consectetur. Laboriosam fuga voluptas ut et modi ipsum. Odio et "
                           "eum numquam eos nisi. Assumenda aut magnam libero maiores nobis vel beatae officia.")
                      "2018-05-15T20:25:48.517Z"]
                     (first (mt/rows result))))))
          (testing "Ok, add remapping and it should still work"
            (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                              (mt/metadata-provider)
                                              (mt/id :reviews :product_id)
                                              (mt/id :products :title))
              (let [result (mt/run-mbql-query reviews {:order-by [[:asc $id]]})]
                (is (=? {:status :completed
                         :row_count 8}
                        result))
                (is (= [1
                        1
                        "christ"
                        5
                        (str "Ad perspiciatis quis et consectetur. Laboriosam fuga voluptas ut et modi ipsum. Odio et "
                             "eum numquam eos nisi. Assumenda aut magnam libero maiores nobis vel beatae officia.")
                        "2018-05-15T20:25:48.517Z"
                        "Rustic Paper Wallet"] ; <- Includes the remapped column
                       (first (mt/rows result))))))))))))

(deftest sandboxing-linked-table-perms
  (testing "Sandboxing based on a column in a linked table should work even if the user doesn't have self-service query
           permissions for the linked table (#15105)"
    (mt/dataset test-data
      (met/with-gtaps! (mt/$ids orders
                         {:gtaps {:orders {:remappings {"user_id" [:dimension $user_id->people.id]}}}
                          :attributes {"user_id" 1}})
        (mt/with-test-user :rasta
          (is (= [11]
                 (-> (mt/run-mbql-query orders {:aggregation [[:count]]})
                     mt/rows
                     first))))))))

(deftest drill-thru-on-joins-test
  (testing "should work on questions with joins, with sandboxed target table, where target fields cannot be filtered (#13642)"
    ;; Sandbox ORDERS and PRODUCTS
    (mt/dataset test-data
      (met/with-gtaps! (mt/$ids nil
                         {:gtaps {:orders {:remappings {:user_id [:dimension $orders.user_id]}}
                                  :products {:remappings {:user_cat [:dimension $products.category]}}}
                          :attributes {:user_id "1"
                                       :user_cat "Widget"}})
        ;; create query with joins
        (let [query (mt/mbql-query orders
                      {:aggregation [[:count]]
                       :breakout [&products.products.category]
                       :joins [{:fields :all
                                :source-table $$products
                                :condition [:= $product_id &products.products.id]
                                :alias "products"}]
                       :limit 10})]
          (testing "Should be able to run the query"
            (is (=? {:data {:rows [[nil 5] ["Widget" 6]]}
                     :status :completed
                     :row_count 2}
                    (qp/process-query query))))
          (testing "should be able to save the query as a Card and run it"
            ;; with temp ok here since that's the only way to create a Collection
            #_{:clj-kondo/ignore [:discouraged-var]}
            (mt/with-temp [:model/Collection {collection-id :id} {}
                           :model/Card {card-id :id} {:dataset_query query, :collection_id collection-id}]
              (perms/grant-collection-read-permissions! &group collection-id)
              (is (=? {:data {:rows [[nil 5] ["Widget" 6]]}
                       :status "completed"
                       :row_count 2}
                      (mt/user-http-request :rasta :post 202 (format "card/%d/query" card-id))))))
          (letfn [(test-drill-thru []
                    (testing "Drill-thru question should work"
                      (let [drill-thru-query
                            (mt/mbql-query orders
                              {:filter [:= $products.category "Widget"]
                               :joins [{:fields :all
                                        :source-table $$products
                                        :condition [:= $product_id &products.products.id]
                                        :alias "products"}]
                               :limit 10})

                            test-preprocessing
                            (fn []
                              (testing "`fix-bad-field-id-refs` middleware should infer `:field` `:join-alias` correctly"
                                (is (=? [[:=
                                          {}
                                          [:field {:join-alias "products"} (mt/id :products :category)]
                                          [:value
                                           {:base-type :type/Text
                                            :semantic-type (t2/select-one-fn :semantic_type :model/Field
                                                                             :id (mt/id :products :category))
                                            :database-type "CHARACTER VARYING"}
                                           "Widget"]]]
                                        (-> drill-thru-query qp.preprocess/preprocess :stages last :filters)))))]
                        (testing "As an admin"
                          (mt/with-test-user :crowberto
                            (test-preprocessing)
                            (is (=? {:status :completed
                                     :row_count 10}
                                    (qp/process-query drill-thru-query)))))
                        (testing "As a sandboxed user"
                          (test-preprocessing)
                          (is (=? {:status :completed
                                   :row_count 6}
                                  (qp/process-query drill-thru-query)))))))]
            (test-drill-thru)
            (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                              (mt/metadata-provider)
                                              (mt/id :orders :product_id)
                                              (mt/id :products :title))
              (test-drill-thru))))))))

(deftest drill-thru-on-implicit-joins-test
  (testing "drill-through should work on implicit joined tables with sandboxes should have correct metadata (#13641)"
    (mt/dataset test-data
      ;; create Sandbox on ORDERS
      (met/with-gtaps! (mt/$ids nil
                         {:gtaps {:orders {:remappings {:user_id [:dimension $orders.user_id]}}}
                          :attributes {:user_id "1"}})
        ;; make sure the sandboxed group can still access the Products table, which is referenced below.
        (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
        (data-perms/set-table-permission! &group (mt/id :products) :perms/create-queries :query-builder)
        (letfn [(do-tests []
                  ;; create a query based on the sandboxed Table
                  (testing "should be able to run the query. Results should come back with correct metadata"
                    (let [query (mt/mbql-query orders
                                  {:aggregation [[:count]]
                                   :breakout [$product_id->products.category]
                                   :order-by [[:asc $product_id->products.category]]
                                   :limit 5})]
                      (letfn [(test-metadata []
                                (is (=? {:status :completed
                                         :data {:results_metadata
                                                {:columns [{:name "CATEGORY"
                                                            :field_ref (mt/$ids $orders.product_id->products.category)}
                                                           {:name "count"
                                                            :field_ref [:aggregation 0]}]}}}
                                        (qp/process-query query))))]
                        (testing "as an admin"
                          (mt/with-test-user :crowberto
                            (test-metadata)))
                        (testing "as a sandboxed user"
                          (test-metadata)))))
                  (testing "Drill-thru question should work"
                    (letfn [(test-drill-thru-query []
                              (is (=? {:status :completed}
                                      (mt/run-mbql-query orders
                                        {:filter [:= $product_id->products.category "Doohickey"]
                                         :order-by [[:asc $product_id->products.category]]
                                         :limit 5}))))]
                      (testing "as admin"
                        (mt/with-test-user :crowberto
                          (test-drill-thru-query)))
                      (testing "as sandboxed user"
                        (test-drill-thru-query)))))]
          (do-tests)
          (testing "with remapping"
            (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                              (mt/metadata-provider)
                                              (mt/id :orders :product_id)
                                              (mt/id :products :title))
              (do-tests))))))))

(defn- set-query-metadata-for-gtap-card!
  "Find the GTAP Card associated with Group and table-name and add `:result_metadata` to it. Because we (probably) need
  a parameter in order to run the query to get metadata, pass `param-name` and `param-value` template tag parameters
  when running the query."
  [group table-name param-name param-value]
  (let [card-id (t2/select-one-fn :card_id :model/Sandbox
                                  :group_id (u/the-id group), :table_id (mt/id table-name))
        card (t2/select-one :model/Card :id (u/the-id card-id))
        results (mt/with-test-user :crowberto
                  (-> (:dataset_query card)
                      (assoc :parameters [{:type :category
                                           :target [:variable [:template-tag param-name]]
                                           :value param-value}])
                      qp/process-query))
        metadata (get-in results [:data :results_metadata :columns])]
    (is (seq metadata))
    (mt/with-test-user :crowberto
      (t2/update! :model/Card :id card-id {:result_metadata metadata}))))

(deftest native-fk-remapping-test
  (testing "FK remapping should still work for questions with native sandboxes (EE #520)"
    (mt/dataset test-data
      (let [remap-metadata-provider (fn []
                                      (lib.tu/remap-metadata-provider
                                       (mt/metadata-provider)
                                       (mt/id :orders :product_id)
                                       (mt/id :products :title)))
            mbql-sandbox-results (met/with-gtaps! {:gtaps (mt/$ids
                                                            {:orders {:remappings {"user_id" [:dimension $orders.user_id]}}
                                                             :products {:remappings {"user_cat" [:dimension $products.category]}}})
                                                   :attributes {"user_id" 1, "user_cat" "Widget"}}
                                   (qp.store/with-metadata-provider (remap-metadata-provider)
                                     (mt/run-mbql-query orders)))]
        (testing "Sanity check: merged results metadata carries no fingerprint (BOT-2115)"
          (is (nil? (-> (get-in mbql-sandbox-results [:data :cols])
                        (nth 3)
                        :fingerprint))))
        (doseq [orders-gtap-card-has-metadata? [true false]
                products-gtap-card-has-metadata? [true false]]
          (testing (format "\nwith GTAP metadata for Orders? %s Products? %s"
                           (pr-str orders-gtap-card-has-metadata?)
                           (pr-str products-gtap-card-has-metadata?))
            (met/with-gtaps! {:gtaps {:orders {:query (mt/native-query
                                                       {:query "SELECT * FROM ORDERS WHERE USER_ID={{uid}} AND TOTAL > 10"
                                                        :template-tags {"uid" {:display-name "User ID"
                                                                               :id "1"
                                                                               :name "uid"
                                                                               :type :number}}})
                                               :remappings {"user_id" [:variable [:template-tag "uid"]]}}
                                      :products {:query (mt/native-query
                                                         {:query "SELECT * FROM PRODUCTS WHERE CATEGORY={{cat}} AND PRICE > 10"
                                                          :template-tags {"cat" {:display-name "Category"
                                                                                 :id "2"
                                                                                 :name "cat"
                                                                                 :type :text}}})
                                                 :remappings {"user_cat" [:variable [:template-tag "cat"]]}}}
                              :attributes {"user_id" "1", "user_cat" "Widget"}}
              (when orders-gtap-card-has-metadata?
                (set-query-metadata-for-gtap-card! &group :orders "uid" 1))
              (when products-gtap-card-has-metadata?
                (set-query-metadata-for-gtap-card! &group :products "cat" "Widget"))
              (qp.store/with-metadata-provider (remap-metadata-provider)
                (testing "Sandboxed results should be the same as they would be if the sandbox was MBQL"
                  (letfn [(format-col [col]
                            (-> (m/filter-keys simple-keyword? col)
                                (dissoc :field_ref :id :table_id :fk_field_id :options :position :fk_target_field_id)))
                          (format-results [results]
                            (-> results
                                (update-in [:data :cols] (partial map format-col))
                                (m/dissoc-in [:data :native_form])
                                (m/dissoc-in [:data :results_metadata :checksum])
                                (update-in [:data :results_metadata :columns] (partial map format-col))))]
                    (is (= (format-results mbql-sandbox-results)
                           (format-results (mt/run-mbql-query orders))))))
                (testing "Should be able to run a query against Orders"
                  (is (= [[1 1 14 37.65 2.07 39.72 nil "2019-02-11T21:40:27.892Z" 2 "Awesome Concrete Shoes"]]
                         (mt/rows (mt/run-mbql-query orders {:limit 1})))))))))))))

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

(deftest caching-test
  (testing "Make sure Sandboxing works in combination with caching (#18579)"
    (mt/with-model-cleanup [[:model/QueryCache :updated_at]]
      (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues {:order-by [[:asc $id]], :limit 5})}}}
        (let [card-id (t2/select-one-fn :card_id :model/Sandbox :group_id (u/the-id &group))
              _ (is (pos-int? card-id))
              query (t2/select-one-fn :dataset_query :model/Card :id card-id)
              run-query (fn []
                          (let [results (qp/process-query (assoc query :cache-strategy {:type :ttl
                                                                                        :multiplier 60
                                                                                        :avg-execution-ms 10
                                                                                        :min_duration_ms 0}))]
                            {:cached? (boolean (:cached (:cache/details results)))
                             :num-rows (count (mt/rows results))}))]
          (testing "Make sure the underlying card for the GTAP returns cached results without sandboxing"
            (mt/with-current-user nil
              (testing "First run -- should not be cached"
                (is (= {:cached? false, :num-rows 5}
                       (run-query))))
              (testing "Should be cached by now"
                (is (= {:cached? true, :num-rows 5}
                       (run-query))))))
          (testing "Ok, now try to access the Table that is sandboxed by the cached Card"
            ;; this should *NOT* be cached because we're generating a nested query with sandboxing in play.
            (is (= {:cached? false, :num-rows 5}
                   (run-query)))))))))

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

(deftest model-metadata-overrides-preserved-for-sandboxed-users-test
  (testing (str "Column metadata overrides on a Model (custom display_name, semantic_type set in the Edit Metadata "
                "screen) should apply to queries sourced from that Model regardless of whether the user has a "
                "sandbox on the underlying table (#79060)")
    (met/with-gtaps! {:gtaps      {:people {:remappings {"state" [:dimension (mt/$ids people $state)]}}}
                      :attributes {"state" "CA"}}
      (let [mp            (mt/metadata-provider)
            people-query  (lib/query mp (lib.metadata/table mp (mt/id :people)))
            base-metadata (mt/with-test-user :crowberto
                            (-> (qp/process-query people-query)
                                (get-in [:data :results_metadata :columns])))
            overrides     (mapv (fn [{col-name :name :as col}]
                                  (case col-name
                                    "ADDRESS"  (assoc col :display_name "Addr")
                                    "PASSWORD" (assoc col :display_name "Pwd")
                                    "NAME"     (assoc col :semantic_type :type/Title)
                                    col))
                                base-metadata)]
        ;; the sandboxing path needs a real Card in the app DB; a mock MP wouldn't trigger the sandboxing middleware
        #_{:clj-kondo/ignore [:discouraged-var]}
        (mt/with-temp [:model/Card model {:type            :model
                                          :dataset_query   people-query
                                          :result_metadata overrides}]
          (let [mp    (mt/metadata-provider)
                query (lib/query mp (lib.metadata/card mp (:id model)))]
            (letfn [(cols-by-name [user]
                      (mt/with-test-user user
                        (->> (qp/process-query query) :data :cols (m/index-by :name))))]
              (doseq [[label user] [["admin (unsandboxed)" :crowberto]
                                    ["sandboxed user"      :rasta]]]
                (testing label
                  (let [cols (cols-by-name user)]
                    (is (= "Addr"      (get-in cols ["ADDRESS"  :display_name])))
                    (is (= "Pwd"       (get-in cols ["PASSWORD" :display_name])))
                    (is (= :type/Title (get-in cols ["NAME"     :semantic_type])))))))))))))

(deftest is-sandboxed-success-test
  (testing "Integration test that checks that is_sandboxed is recorded in query_execution correctly for a sandboxed query"
    (met/with-gtaps! {:gtaps {:categories {:query (mt/mbql-query categories {:filter [:<= $id 3]})}}}
      (let [query (mt/mbql-query categories)]
        (process-userland-query-test/with-query-execution! [qe query]
          (qp/process-query (qp/userland-query query))
          (is (=? {:is_sandboxed true}
                  (qe))))))))

(deftest sandbox-details-success-test
  (testing "The sandboxes applied to a query are recorded in query_execution.sandbox_details (#71604)"
    (met/with-gtaps! (mt/$ids orders
                       {:gtaps      {:orders {:remappings {"user_id" [:dimension $user_id]}}}
                        :attributes {"user_id" 1}})
      (let [query (mt/mbql-query orders {:aggregation [[:count]]})]
        (testing "the sandbox structure is always recorded, but attribute values are omitted by default"
          (process-userland-query-test/with-query-execution! [qe query]
            (let [result (qp/process-query (qp/userland-query query))]
              (testing "the details are stripped back out of the query results returned to the client"
                (is (not (contains? (:data result) :sandbox_details)))))
            (let [saved-qe (qe)]
              (is (=? {:is_sandboxed    true
                       :sandbox_details [{:table_id   (mt/id :orders)
                                          :sandbox_id pos-int?
                                          :group_id   pos-int?
                                          :card_id    nil
                                          :attributes {"user_id" {:field_id (mt/id :orders :user_id)}}}]}
                      saved-qe))
              (is (not (contains? (get-in saved-qe [:sandbox_details 0 :attributes "user_id"]) :value))))))
        (testing "the user's attribute values are included when analytics-pii-retention-enabled is set"
          (mt/with-additional-premium-features #{:audit-app}
            (mt/with-temporary-setting-values [analytics-pii-retention-enabled true]
              (process-userland-query-test/with-query-execution! [qe query]
                (qp/process-query (qp/userland-query query))
                ;; login attribute values are stored (and therefore recorded) as strings
                (is (=? {:sandbox_details [{:table_id   (mt/id :orders)
                                            :attributes {"user_id" {:field_id (mt/id :orders :user_id)
                                                                    :value    "1"}}}]}
                        (qe)))))))))))

(deftest sandbox-join-permissions-test
  (testing "Sandboxed query fails when sandboxed table is joined to a table that the current user doesn't have access to"
    (met/with-gtaps! (mt/$ids orders
                       {:gtaps      {:orders {:remappings {"user_id" [:dimension $user_id->people.id]}}}
                        :attributes {"user_id" 1}})
      (data-perms/set-table-permission! &group (mt/id :products) :perms/view-data :legacy-no-self-service)
      (data-perms/set-table-permission! &group (mt/id :products) :perms/create-queries :no)
      (let [query (mt/mbql-query orders
                    {:limit       5
                     :aggregation [:count]
                     :joins       [{:source-table $$products
                                    :fields       :all
                                    :alias        "Products"
                                    :condition    [:= $product_id &Products.products.id]}]})]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"You do not have permissions to run this query"
             (qp/process-query query))))
      (let [mp    (lib.tu/mock-metadata-provider
                   (mt/metadata-provider)
                   {:cards [{:id            1
                             :dataset-query (mt/mbql-query products)}]})
            query (lib/query
                   mp
                   (mt/mbql-query orders
                     {:limit       5
                      :aggregation [:count]
                      :joins       [{:source-table "card__1"
                                     :fields       :all
                                     :strategy     :left-join
                                     :alias        "Products"
                                     :condition    [:= $product_id &Products.products.id]}]}))]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"You do not have permissions to run this query"
             (qp/process-query query)))))))

(deftest sandbox-join-permissions-unrestricted-test
  (testing "sandboxing with unrestricted data perms on the sandboxed table works"
    (met/with-gtaps! (mt/$ids orders
                       {:gtaps {:orders {:remappings {"user_id" [:dimension $user_id->people.id]}}}
                        :attributes {"user_id" 1}})
      (data-perms/set-table-permission! &group (mt/id :people) :perms/view-data :unrestricted)
      (let [query (mt/mbql-query orders)]
        (is (= 11 (count (mt/rows (qp/process-query query)))))))))

(deftest sandbox-join-permissions-not-allowed-when-table-blocked-test
  (testing "sandboxed query fails when sandboxed table is joined to a table that the current user is blocked on"
    (met/with-gtaps! (mt/$ids orders
                       {:gtaps {:orders {:remappings {"user_id" [:dimension $user_id->people.id]}}}
                        :attributes {"user_id" 1}})
      (data-perms/set-table-permission! &group (mt/id :people) :perms/view-data :blocked)
      (let [query (mt/mbql-query orders)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"You do not have permissions to run this query"
             (qp/process-query query)))))))

(deftest sandbox-join-permissions-test-uses-nested-sandboxes-test
  (testing "Nested sandbox query works when sandboxed definition is based on a fk to another sandboxed table"
    (met/with-gtaps! (mt/$ids orders
                       {:attributes {"user_id" 1}
                        :gtaps {:orders {:remappings {"user_id" [:dimension $user_id->people.id]}}
                                ;; Since noone's zipcode == 1, this sandboxed table will return nothing
                                :people {:remappings {"user_id" [:dimension $people.zip]}}}})
      (data-perms/set-table-permission! &group (mt/id :people) :perms/view-data :unrestricted)
      (is (= 0 (count (mt/rows (qp/process-query (mt/mbql-query orders)))))))))

(deftest native-sandbox-table-level-block-perms-test
  (testing "A sandbox powered by a native query source card can be used even when other tables have block perms (#49969)"
    (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}
                      :attributes {"cat" 50}}
      (data-perms/set-table-permission! &group (mt/id :people) :perms/view-data :blocked)
      (is (= 10 (count (mt/rows (qp/process-query (mt/mbql-query venues)))))))))

(deftest native-sandbox-no-query-metadata-streaming-test
  (testing "A sandbox powered by a native query source card can be used via the streaming API even if the card has no
           stored results_metadata (#49985)"
    (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}
                      :attributes {"cat" 50}}
      (let [sandbox-card-id (t2/select-one-fn :card_id
                                              :model/Sandbox
                                              :group_id (:id &group)
                                              :table_id (mt/id :venues))]
        (is (nil? (t2/select-one-fn :result_metadata :model/Card :id sandbox-card-id)))
        (is (= 10 (count (mt/rows (streaming.test-util/process-query-basic-streaming :api (mt/mbql-query venues))))))
        (is (not (nil? (t2/select-one-fn :result_metadata :model/Card :id sandbox-card-id))))))))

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
                     (run-venues-count-query))))))
        (testing "with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (run-venues-count-query))))))
        (testing "login_attributes override jwt_attributes when both present"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 40}
                                                                     :login_attributes {"cat" 50}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (run-venues-count-query))))))))))

(deftest jwt-login-attributes-merge-test
  (testing "Verify attribute merging behavior between jwt_attributes and login_attributes"
    (mt/test-drivers (sandboxing-fk-drivers)
      (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                                :venues (venues-price-mbql-gtap-def)}}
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
      (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}}
        (testing "Basic test with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (run-venues-count-query))))))
        (testing "Numeric string coercion works with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" "50"}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (run-venues-count-query))))))))))

(deftest jwt-attributes-missing-error-test
  (testing "Missing required attributes throw appropriate errors for both jwt_attributes and login_attributes"
    (mt/test-drivers (e2e-test-drivers)
      (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}}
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

(deftest jwt-attributes-caching-test
  (testing "Caching works correctly with jwt_attributes vs login_attributes"
    (cache-test/with-mock-cache! [save-chan]
      (met/with-gtaps! {:gtaps {:venues (venues-category-mbql-gtap-def)}}
        (letfn [(run-cached-query []
                  (qp/process-query (assoc (mt/mbql-query venues {:aggregation [[:count]]})
                                           :cache-strategy {:type :ttl
                                                            :multiplier 60
                                                            :avg-execution-ms 10
                                                            :min_duration_ms 0})))]
          (testing "Run query with login_attributes"
            (met/with-user-attributes! :rasta {"cat" 50}
              (mt/with-test-user :rasta
                (let [result (run-cached-query)]
                  (is (= nil
                         (:cached (:cache/details result))))
                  (is (= [[10]]
                         (mt/rows result)))))))
          (testing "Cache entry saved"
            (let [[_ chan] (a/alts!! [save-chan (a/timeout 5000)])]
              (is (= save-chan chan))))
          (testing "Different jwt_attributes don't use cached result"
            (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 40}
                                                                       :login_attributes {}}
              (mt/with-test-user :rasta
                (let [result (run-cached-query)]
                  (is (= nil
                         (:cached (:cache/details result))))
                  (is (= [[9]]
                         (mt/rows result))))))))))))

(deftest jwt-attributes-different-param-names-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "GTAP remapping with different parameter names works with jwt_attributes"
      (met/with-gtaps! {:gtaps {:venues {:query (:query (venues-category-native-sandbox-def))
                                         :remappings {:something.different ["variable" ["template-tag" "cat"]]}}}}
        (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"something.different" 50}
                                                                   :login_attributes {}}
          (mt/with-test-user :rasta
            (is (= [[10]]
                   (run-venues-count-query)))))))))

(deftest jwt-attributes-float-coercion-test
  (mt/test-drivers (e2e-test-drivers)
    (testing "Float attribute values work correctly with jwt_attributes"
      (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues)
                                         :remappings {:cat ["variable" [:field (mt/id :venues :latitude) nil]]}}}}
        (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" "34.1018"}
                                                                   :login_attributes {}}
          (mt/with-test-user :rasta
            (is (= [[3]]
                   (run-venues-count-query)))))))))

(deftest jwt-attributes-fk-relationships-test
  (mt/test-drivers (sandboxing-fk-drivers)
    (testing "FK relationships and joins work correctly with jwt_attributes"
      (met/with-gtaps! {:gtaps {:checkins (checkins-user-mbql-gtap-def)
                                :venues (dissoc (venues-price-mbql-gtap-def) :query)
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
      (met/with-gtaps-for-user! :crowberto {:gtaps {:venues (venues-category-mbql-gtap-def)}}
        (testing "Admin with jwt_attributes still bypasses sandbox"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :crowberto) {:jwt_attributes {"cat" 50}
                                                                         :login_attributes {}}
            (mt/with-test-user :crowberto
              (is (= [[100]]
                     (run-venues-count-query))))))))))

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
      (met/with-gtaps! {:gtaps {:venues (dissoc (venues-category-mbql-gtap-def) :query)}}
        (testing "Basic attributes-only GTAP with jwt_attributes"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" 50}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (run-venues-count-query))))))
        (testing "Numeric string coercion with attributes-only GTAP"
          (tu/with-temp-vals-in-db :model/User (mt/user->id :rasta) {:jwt_attributes {"cat" "50"}
                                                                     :login_attributes {}}
            (mt/with-test-user :rasta
              (is (= [[10]]
                     (run-venues-count-query))))))))))

;;; see also [[metabase.driver.sql.query-processor-test/evil-field-ref-for-an-expression-test]]
;;; and [[metabase.query-processor.util.add-alias-info-test/resolve-incorrect-field-ref-for-expression-test]]
(deftest evil-field-ref-for-an-expression-test
  (letfn [(query []
            (mt/mbql-query products
              {:fields [$id]
               :limit  3}))
          (sandbox-query []
            (mt/mbql-query products
              {:expressions {"my_numberLiteral" [:value 1 {:base_type :type/Integer}]}
               :fields      [$id
                             [:expression "my_numberLiteral"]]
               :order-by    [[:asc $id]]
               :limit       3}))]
    (met/with-gtaps! {:gtaps      {:products {:query      (sandbox-query)
                                              :remappings {"filter-attribute" [:dimension
                                                                               ;; PROBABLY wrong, since this should
                                                                               ;; PROBABLY be an expression ref but who
                                                                               ;; knows right
                                                                               [:field "my_numberLiteral" {:base-type :type/Integer}]
                                                                               {:stage-number 0}]}}}
                      :attributes {"filter-attribute" "1"}}
      (is (= [[1]
              [2]
              [3]]
             (mt/rows
              (qp/process-query (query))))))))

(deftest fk-remaps-are-marked-correctly-test
  (testing "when a selected column is the target of an external (FK) remapping, it is not marked as remapped (#65726)"
    ;; Eg. COUNT of orders by Products->Title with Orders.PRODUCT_ID mapped to Products->Title.
    ;; There's no remapping need there: the breakout is actually on the title field already.
    ;; TODO: (Braden 2025-11-13) I think remappings and breakouts are pretty janky - the Right Thing is to walk
    ;; backward from all "selected" fields in the last stage to originals, and include any remaps they have.
    (met/with-gtaps! {:gtaps {:orders {:remappings {"user_id" ["variable" [:field (mt/id :orders :user_id) nil]]}}},
                      :attributes {"user_id" 1}}
      (let [mp (lib.tu/remap-metadata-provider
                (mt/metadata-provider)
                (mt/id :orders :product_id)
                (mt/id :products :title))]
        (qp.store/with-metadata-provider mp
          (let [query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          (lib/aggregate (lib/count))
                          (lib/breakout (lib.metadata/field mp (mt/id :products :title)))
                          (lib/limit 5))]
            (testing "Query should complete successfully with normal processing"
              (let [result (qp/process-query query)]
                (is (= :completed (:status result)))
                (is (=? [{:name "TITLE"
                          :id   (mt/id :products :title)
                          :lib/original-fk-field-id (mt/id :orders :product_id)
                          :remapped_from (symbol "nil #_\"key is not present.\"")}
                         {:name "count"}]
                        (mt/cols result)))
                (is (= [["Awesome Bronze Plate" 1]
                        ["Awesome Concrete Shoes" 1]
                        ["Ergonomic Silk Table" 1]
                        ["Fantastic Wool Shirt" 1]
                        ["Mediocre Rubber Shoes" 1]]
                       (mt/rows result)))))))))))

(deftest datetime-extraction-to-int-test
  (testing "Downloading CSV/XLSX for query with COUNT grouped by day of month should work for sandboxed users (#UXW-660)"
    (met/with-gtaps! {:gtaps {:orders {:remappings {"user_id" ["variable" [:field (mt/id :orders :user_id) nil]]}}},
                      :attributes {"user_id" 1}}
      (let [query (mt/mbql-query orders
                    {:aggregation [[:count]]
                     :breakout [[:field (mt/id :orders :created_at) {:effective-type :type/Integer
                                                                     :base-type :type/DateTime
                                                                     :temporal-unit :day-of-month}]]
                     :order-by [[:asc [:field (mt/id :orders :created_at) {:effective-type :type/Integer
                                                                           :base-type :type/DateTime
                                                                           :temporal-unit :day-of-month}]]]
                     :limit 5})]
        (testing "Query should complete successfully with normal processing"
          (let [result (qp/process-query query)]
            (is (= :completed (:status result)))
            (is (seq (mt/rows result)))))
        (testing "Query should complete successfully when downloading as CSV"
          (let [result (streaming.test-util/process-query-basic-streaming :csv query ["Created At: Day of month" "Count"])]
            (is (seq result))
            (testing "Results should include integer day-of-month values and counts"
              (is (every? (fn [[day count]]
                            (and (string? day)
                                 (string? count)
                                 (let [day-int (parse-long day)]
                                   (<= 1 day-int 31))))
                          (next result))))))))))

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

(deftest sandboxed-join-excludes-hidden-columns-test
  (testing "When joining to a sandboxed table, hidden columns should not be added to join fields (#64317)"
    (mt/dataset test-data
      (met/with-gtaps! {:gtaps {:people {:query (mt/mbql-query people
                                                  {:fields [$id $address $email $name $city]})}}
                        :attributes {}}
        (let [query (mt/mbql-query orders
                      {:joins [{:fields :all
                                :source-table $$people
                                :condition [:= $user_id &people.people.id]
                                :alias "people"}]
                       :limit 10})
              preprocessed (qp.preprocess/preprocess query)]
          (testing "Preprocessed query only include fields in sandbox query"
            (is (=? [[:field {:join-alias "people" :lib/uuid string?} (mt/id :people :id)]
                     [:field {:join-alias "people" :lib/uuid string?} (mt/id :people :address)]
                     [:field {:join-alias "people" :lib/uuid string?} (mt/id :people :email)]
                     [:field {:join-alias "people" :lib/uuid string?} (mt/id :people :name)]
                     [:field {:join-alias "people" :lib/uuid string?} (mt/id :people :city)]]
                    (-> preprocessed lib/joins first lib/join-fields))))
          (testing "Preprocessing fails when we don't have a valid token"
            (mt/with-premium-features #{}
              (is (thrown-with-msg? clojure.lang.ExceptionInfo sandboxing-disabled-error (qp.preprocess/preprocess query))))))))))

(deftest sandboxed-implicit-join-omits-hidden-columns-test
  (testing "Implicit joins to a native-GTAP-sandboxed table must not project columns the GTAP omits (#73339)"
    ;; Native GTAP that drops ADDRESS from People. With an FK remapping Orders.user_id → People.name,
    ;; the add-remaps middleware causes an implicit join into the sandboxed People table even though
    ;; the user's Orders query references no People columns. The projection for that join must not
    ;; reference ADDRESS, or the DB errors with: Column "__mb_source.ADDRESS" not found.
    (met/with-gtaps! {:gtaps {:people {:query (lib/native-query (mt/metadata-provider)
                                                                "SELECT ID, EMAIL, NAME, CITY, STATE FROM PEOPLE")}
                              ;; Empty GTAP just to grant the sandbox group create-queries on Orders.
                              :orders {}}
                      :attributes {}}
      (let [mp           (lib.tu/remap-metadata-provider (mt/metadata-provider)
                                                         (mt/id :orders :user_id)
                                                         (mt/id :people :name))
            base         (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            fieldable    (lib/fieldable-columns base)
            orders-id    (lib.tu.notebook/find-col-with-spec base fieldable
                                                             {:display-name "Orders"} {:display-name "ID"})
            orders-total (lib.tu.notebook/find-col-with-spec base fieldable
                                                             {:display-name "Orders"} {:display-name "Total"})
            ;; Plain Orders query — no People columns referenced. The implicit join into People
            ;; comes from the FK remapping above, mirroring what the FE sends when "visiting" a table.
            query        (-> base
                             (lib/with-fields [orders-id orders-total])
                             (lib/order-by orders-id :asc)
                             (lib/limit 3))]
        (testing "Preprocessed query does not project the dropped ADDRESS column"
          (let [preprocessed (qp.preprocess/preprocess query)
                address-id   (mt/id :people :address)
                field-refs   (filter #(and (vector? %)
                                           (= :field (first %))
                                           (= address-id (nth % 2 nil)))
                                     (tree-seq coll? seq preprocessed))]
            (is (empty? field-refs)
                "preprocessed query should not contain any field ref to people.address")))
        (testing "Query executes successfully"
          (let [result (qp/process-query query)]
            (is (= :completed (:status result)))
            (is (= 3 (count (mt/rows result))))))))))

(deftest ^:parallel project-only-columns-from-original-table-preserves-nested-fields-test
  (testing "Sandbox column projection must keep nested fields whose `:name` is path-joined after preprocessing (#75305)"
    ;; For nested fields (e.g. Mongo object children), `lib/returned-columns` on a preprocessed sandbox query produces
    ;; `:name` like `"parent.child.leaf"` while `lib.metadata/fields` returns the raw leaf `:name`. Matching only by
    ;; `:name` would drop nested columns and wrap the sandbox in an extra stage that omits them — making the columns
    ;; vanish for sandboxed users.
    ;;
    ;; To guard against a fix that simply disables the filter, the sandbox query below also joins in a column from
    ;; another table (`orders.total`) — that one *must* still be filtered out.
    (let [mp            (lib.tu/mock-metadata-provider
                         {:database {:id 1 :name "db" :engine :h2}
                          :tables   [{:id 100 :name "customers" :db-id 1}
                                     {:id 200 :name "orders" :db-id 1}]
                          :fields   [{:id 1001 :name "id" :base-type :type/Integer :table-id 100
                                      :semantic-type :type/PK}
                                     {:id 1002 :name "name" :base-type :type/Text :table-id 100}
                                     {:id 1100 :name "tier_and_details" :base-type :type/Dictionary :table-id 100}
                                     {:id 1200 :name "u1" :base-type :type/Dictionary :table-id 100
                                      :nfc-path ["tier_and_details"] :parent-id 1100}
                                     {:id 1201 :name "id" :base-type :type/Text :table-id 100
                                      :nfc-path ["tier_and_details" "u1"] :parent-id 1200}
                                     {:id 1202 :name "active" :base-type :type/Boolean :table-id 100
                                      :nfc-path ["tier_and_details" "u1"] :parent-id 1200}
                                     {:id 2002 :name "customer_id" :base-type :type/Integer :table-id 200
                                      :fk-target-field-id 1001 :semantic-type :type/FK}
                                     {:id 2003 :name "total" :base-type :type/Float :table-id 200}]})
          base          (lib/query mp (lib.metadata/table mp 100))
          join          (-> (lib/join-clause (lib.metadata/table mp 200)
                                             [(lib/= (lib.metadata/field mp 1001)
                                                     (lib.metadata/field mp 2002))])
                            (lib/with-join-fields [(lib.metadata/field mp 2003)]))
          ;; This append-stage / preprocess / drop-stage dance matches what `sandboxing/preprocess-query` does
          ;; internally: an extra trailing stage carries `:lib/stage-metadata` through preprocessing (legacy MBQL
          ;; round-tripping otherwise loses it), and we discard that stage afterward to get back the original shape
          ;; with metadata preserved.
          sandbox-query (-> (lib/join base join)
                            lib/append-stage
                            qp.preprocess/preprocess
                            lib/drop-stage)]
      (testing "preprocessing produces path-joined `:name`s for nested fields (sanity check)"
        (is (contains? (set (map :name (lib/returned-columns sandbox-query)))
                       "tier_and_details.u1.id")))
      (testing "nested customers fields are preserved; the joined orders.total column is still filtered out"
        (let [result (#'sandboxing/project-only-columns-from-original-table mp sandbox-query {:table_id 100})]
          (is (= #{1001 1002 1100 1200 1201 1202}
                 (set (map :id (lib/returned-columns result))))))))))

(deftest project-only-columns-from-original-table-logs-dropped-column-names-test
  (testing "Dropping native sandbox columns warns about missing columns only (#85688)"
    (let [mp            (lib.tu/mock-metadata-provider
                         {:database {:id 1 :name "db" :engine :h2}
                          :tables   [{:id 100 :name "customers" :db-id 1}]
                          :fields   [{:id 1001 :name "id" :base-type :type/Integer :table-id 100
                                      :semantic-type :type/PK}
                                     {:id 1002 :name "hidden_col" :base-type :type/Text :table-id 100
                                      :visibility-type :sensitive}]})
          sandbox-query (lib/update-query-stage (lib/native-query mp "SELECT * FROM customers")
                                                0 assoc :lib/stage-metadata
                                                (lib/->normalized-stage-metadata
                                                 [{:name "id" :display_name "ID" :base_type :type/Integer}
                                                  {:name "hidden_col" :display_name "Hidden" :base_type :type/Text}
                                                  {:name "secret_col" :display_name "Secret" :base_type :type/Text}]))
          sandbox       {:id 7, :card_id 8, :table_id 100}]
      (mt/with-log-messages-for-level [messages [metabase-enterprise.sandbox.query-processor.middleware.sandboxing :debug]]
        (let [result (#'sandboxing/project-only-columns-from-original-table mp sandbox-query sandbox)]
          (is (= ["id"] (map :name (lib/returned-columns result)))))
        (let [warnings (filter #(= :warn (:level %)) (messages))]
          (testing "missing column is named with sandbox, card, table and fix"
            (is (=? [{:message #"Sandbox 7 \(Card 8\) of Table 100 returns column \"secret_col\".*select only columns of the Table in Card 8, or re-save it\."}]
                    warnings)))
          (testing "hidden column is logged at debug level only"
            (is (some #(and (= :debug (:level %))
                            (str/includes? (:message %) "\"hidden_col\", which is hidden"))
                      (messages))
                (pr-str (messages)))))))))

(deftest sandboxing-throws-on-ee-without-token
  (mt/test-drivers (e2e-test-drivers)
    (testing "Basic test around querying a table by a user with segmented only permissions and a GTAP question that is a native query"
      (met/with-gtaps! {:gtaps {:venues (venues-category-native-sandbox-def)}, :attributes {"cat" 50}}
        (mt/with-premium-features #{}
          (is (thrown-with-msg? clojure.lang.ExceptionInfo sandboxing-disabled-error (run-venues-count-query))))))))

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
                            (format-honeysql {:select [:*], :from [[(identifier table-key)]]}))})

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

(deftest test-66781
  (testing "Handle user attribute filters against implicitly joined tables that are also sandboxed correctly (#66781)"
    (met/with-gtaps! (let [mp (mt/metadata-provider)]
                       {:gtaps      {:orders {:query      (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                              (as-> $query (lib/remove-field $query
                                                                                             -1
                                                                                             (lib.tu.notebook/find-col-with-spec
                                                                                              $query
                                                                                              (lib/returned-columns $query)
                                                                                              {:display-name "Orders"}
                                                                                              {:display-name "Total"}))))
                                              :remappings {:user_id [:variable [:field
                                                                                (mt/id :people :id)
                                                                                {:source-field (mt/id :orders :user_id)}]]}}
                                     :people {:query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                                                         (as-> $query (lib/remove-field $query
                                                                                        -1
                                                                                        (lib.tu.notebook/find-col-with-spec
                                                                                         $query
                                                                                         (lib/returned-columns $query)
                                                                                         {:display-name "People"}
                                                                                         {:display-name "Email"})))
                                                         (lib/order-by (lib.metadata/field mp (mt/id :people :id))))
                                              :remappings {:user_id [:variable [:field (mt/id :people :id)]]}}}
                        :attributes {:user_id 1}})
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :quantity)))))]
        (is (= [[44]]
               (mt/rows (mt/user-http-request :rasta :post 202 "dataset" query))))))))

(deftest ^:parallel attr-remapping-parameter-type-test
  (testing "attr-remapping->parameter uses explicit parameter types instead of :category (QUE2-326)"
    (let [attr-remapping->parameter #'sandboxing/attr-remapping->parameter
          mp                        (mt/metadata-provider)]
      (testing "numeric field → :number/="
        (is (= :number/=
               (:type (attr-remapping->parameter mp {"cat" "50"} ["cat" [:variable [:field (mt/id :venues :price) nil]]])))))
      (testing "text field → :string/="
        (is (= :string/=
               (:type (attr-remapping->parameter mp {"cat" "foo"} ["cat" [:variable [:field (mt/id :venues :name) nil]]])))))
      (testing "uncoerceable attribute against numeric field throws instead of dropping the filter (#81821)"
        (testing "integer column"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"User attribute `cat` value `a` cannot be coerced"
               (attr-remapping->parameter mp {"cat" "a"} ["cat" [:variable [:field (mt/id :venues :price) nil]]]))))
        (testing "float column"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"User attribute `cat` value `a` cannot be coerced"
               (attr-remapping->parameter mp {"cat" "a"} ["cat" [:variable [:field (mt/id :venues :latitude) nil]]])))))
      (testing "a list, empty or blank attribute throws instead of producing a parameter that normalizes away"
        (doseq [[attr-value message] {["foo" "bar"] #"User attribute `cat` must be a single value"
                                      []            #"Query requires user attribute `cat`"
                                      ""            #"Query requires user attribute `cat`"
                                      " "           #"Query requires user attribute `cat`"}]
          (testing (pr-str attr-value)
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 message
                 (attr-remapping->parameter mp
                                            {"cat" attr-value}
                                            ["cat" [:variable [:field (mt/id :venues :name) nil]]])))))))))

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
                                                      {:query (format-honeysql
                                                               {:select   [:*]
                                                                :from     [[(identifier :venues)]]
                                                                :order-by [[(identifier :venues :id) :asc]]})})}}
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
                                                        {:query (format-honeysql
                                                                 {:select   [:*]
                                                                  :from     [[(identifier :venues)]]
                                                                  :order-by [[(identifier :venues :id) :asc]]})})}}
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

(deftest regex-expression-over-sandboxed-table-test
  (testing "a regex-match-first custom column over a sandboxed table compiles over the sandbox subquery and returns only the user's row (#14873)"
    (mt/dataset test-data
      ;; `with-gtaps!` runs both the remapping form and the body against a temp copy of the DB, so the metadata
      ;; provider and field ids must be resolved *inside* that copy context (not captured beforehand).
      (met/with-gtaps! {:gtaps      {:people {:remappings {:id [:dimension (lib.convert/->legacy-MBQL-ref
                                                                            (lib/ref (lib.metadata/field (mt/metadata-provider) (mt/id :people :id))))]}}}
                        :attributes {"id" "1"}}
        (let [mp (mt/metadata-provider)
              q  (as-> (lib/query mp (lib.metadata/table mp (mt/id :people))) q
                   (lib/expression q "first" (lib/regex-match-first (lib.metadata/field mp (mt/id :people :name)) "^[A-Za-z]+"))
                   (lib/with-fields q [(lib/expression-ref q "first")]))]
          (is (= [["Hudson"]] (mt/rows (qp/process-query q)))))))))

(deftest case-expression-else-branch-table-substitution-test
  (testing "a :case custom column whose :default references the sandboxed table has that table-ref rewritten to the sandbox subquery (#14859)"
    (mt/dataset test-data
      ;; Full, unsandboxed row count of orders, computed as admin *outside* the sandbox below. The sandboxed
      ;; queries must return strictly fewer rows than this, otherwise a global sandbox bypass would go undetected.
      (let [full-count (let [omp (mt/metadata-provider)]
                         (-> (lib/query omp (lib.metadata/table omp (mt/id :orders)))
                             (lib/aggregate (lib/count))
                             qp/process-query mt/rows ffirst))]
        ;; `with-gtaps!` runs both the remapping form and the body against a temp copy of the DB, so the metadata
        ;; provider and field ids must be resolved *inside* that copy context (not captured beforehand).
        (met/with-gtaps! {:gtaps      {:orders {:remappings {"uid" [:dimension (lib.convert/->legacy-MBQL-ref
                                                                                (lib/ref (lib.metadata/field (mt/metadata-provider) (mt/id :orders :user_id))))]}}}
                          :attributes {"uid" "1"}}
          (let [mp              (mt/metadata-provider)
                total           (lib.metadata/field mp (mt/id :orders :total))
                discount        (lib.metadata/field mp (mt/id :orders :discount))
                baseline        (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                    (lib/with-fields [(lib/ref total)]))
                with-case       (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) with-case
                                  (lib/expression with-case "cc" (lib/case [[(lib/> discount 0) discount]] total))
                                  (lib/with-fields with-case [(lib/expression-ref with-case "cc")]))
                baseline-count  (count (mt/rows (qp/process-query baseline)))
                with-case-count (count (mt/rows (qp/process-query with-case)))]
            ;; `with-case` adds only a :case column whose :default references the sandboxed orders table.
            ;; A missing table-ref rewrite (#14859) would make it throw or return a different row set than
            ;; `baseline`. Equal counts prove the rewrite, not the sandbox filter (a global bypass would
            ;; inflate both equally).
            (is (= baseline-count with-case-count))
            ;; Leak discriminator: the sandbox filters orders down to user 1's rows, so both queries must
            ;; return strictly fewer rows than the full table. A global sandbox bypass would inflate them to
            ;; `full-count` and fail here even though the equal-counts check above would still pass.
            (is (< with-case-count full-count))))))))

(deftest sandbox-fails-closed-when-filter-column-dropped-test
  (testing "a column-based sandbox fails closed (errors, returns no unfiltered rows) when its filter column is dropped from the DB"
    ;; Run against a throwaway physical copy of the warehouse (products table only). The DROP COLUMN
    ;; below is destructive DDL; `met/with-gtaps!` copies only app-DB metadata (reusing the same
    ;; physical `:details`), so without an isolated copy this would permanently drop products.category
    ;; from the shared test-data DB and break every later test in the JVM. `with-actions-test-data`
    ;; loads a freshly created copy and destroys it afterwards, so the DDL can't leak.
    (mt/with-actions-test-data-tables #{"products"}
      (mt/with-actions-test-data
        ;; `with-gtaps!` runs the remapping form and body against a temp copy of the DB, so the metadata provider
        ;; and field ids must be resolved *inside* that copy context (not captured beforehand).
        (met/with-gtaps! {:gtaps      {:products {:remappings {"category" [:dimension (lib.convert/->legacy-MBQL-ref
                                                                                       (lib/ref (lib.metadata/field (mt/metadata-provider) (mt/id :products :category))))]}}}
                          :attributes {"category" "Gizmo"}}
          (testing "sanity check: the sandbox filters rows to the user's category"
            (let [mp   (mt/metadata-provider)
                  q    (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                           (lib/with-fields [(lib/ref (lib.metadata/field mp (mt/id :products :category)))])
                           (lib/limit 20))
                  rows (mt/rows (qp/process-query q))]
              (is (seq rows))
              (is (every? #(= "Gizmo" (first %)) rows))))
          (testing "after the sandbox filter column is dropped, the query fails closed rather than returning unfiltered rows"
            (let [db-spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
              (jdbc/execute! db-spec ["ALTER TABLE \"PUBLIC\".\"PRODUCTS\" DROP COLUMN \"CATEGORY\";"]))
            ;; The consumer query selects only ID (a column that still exists). This is what makes the
            ;; assertion distinguish fail-CLOSED from fail-OPEN: if the sandbox were silently dropped
            ;; (fail-open), `SELECT ID FROM products` would SUCCEED and leak unfiltered rows, so the
            ;; `thrown?` below would NOT hold and the test would fail. Because the sandbox is still
            ;; enforced (fail-closed), its subquery references the now-missing CATEGORY column in its
            ;; WHERE clause and the query throws. (If ID were replaced with an implicit `SELECT *`, the
            ;; dropped CATEGORY would be selected either way and the throw would no longer prove
            ;; enforcement.)
            (is (thrown?
                 Throwable
                 (mt/rows (qp/process-query
                           (let [mp (mt/metadata-provider)]
                             (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                 (lib/with-fields [(lib/ref (lib.metadata/field mp (mt/id :products :id)))])
                                 (lib/limit 20)))))))))))))

(deftest fk-remapping-with-sandboxing-and-specific-field-test
  (testing "FK remapping should work for questions against sandboxed tables that select specific fields (#78187)"
    (met/with-gtaps! {:gtaps {:people {:query (mt/native-query
                                               {:query "SELECT * FROM PEOPLE WHERE STATE = {{state}}"
                                                :template-tags {"state" {:display-name "State"
                                                                         :id           "1"
                                                                         :name         "state"
                                                                         :type         :text}}})
                                       :remappings {"state" [:variable [:template-tag "state"]]}}
                              :orders {:query (mt/native-query
                                               {:query (str "SELECT ORDERS.* FROM ORDERS "
                                                            "LEFT JOIN PEOPLE ON PEOPLE.ID = ORDERS.USER_ID "
                                                            "WHERE PEOPLE.STATE = {{state}}")
                                                :template-tags {"state" {:display-name "State"
                                                                         :id           "2"
                                                                         :name         "state"
                                                                         :type         :text}}})
                                       :remappings {"state" [:variable [:template-tag "state"]]}}}
                      :attributes {"state" "CA"}}
      (data-perms/set-table-permission! &group (mt/id :products) :perms/create-queries :query-builder)
      (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
      (let [mp (lib.tu/remap-metadata-provider
                (mt/metadata-provider)
                (mt/id :orders :user_id)    (mt/id :people :name)
                (mt/id :orders :product_id) (mt/id :products :title))
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/with-fields [(lib.metadata/field mp (mt/id :orders :user_id))
                                        (lib.metadata/field mp (mt/id :orders :product_id))])
                      (lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :people))
                                                     [(lib/= (lib.metadata/field mp (mt/id :orders :user_id))
                                                             (lib.metadata/field mp (mt/id :people :id)))])
                                    (lib/with-join-fields [(lib.metadata/field mp (mt/id :people :state))])))
                      (lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                                     [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                                             (lib.metadata/field mp (mt/id :products :id)))])
                                    (lib/with-join-fields [(lib.metadata/field mp (mt/id :products :category))])))
                      (lib/order-by (lib.metadata/field mp (mt/id :people :name)) :asc)
                      (lib/order-by (lib.metadata/field mp (mt/id :products :title)) :asc)
                      (lib/limit 3))
            result (qp/process-query query)
            cols (mt/cols result)
            col-by-name (m/index-by :name cols)]
        (is (= [[624 144 "CA" "Widget" "Abbie Parisian" "Aerodynamic Bronze Hat"]
                [624 94 "CA" "Widget" "Abbie Parisian" "Awesome Bronze Plate"]
                [624 101 "CA" "Gadget" "Abbie Parisian" "Durable Cotton Bench"]]
               (mt/rows result)))
        (is (= "NAME" (:remapped_to (col-by-name "USER_ID"))))
        (is (= "USER_ID" (:remapped_from (col-by-name "NAME"))))
        (is (= "TITLE" (:remapped_to (col-by-name "PRODUCT_ID"))))
        (is (= "PRODUCT_ID" (:remapped_from (col-by-name "TITLE"))))
        (testing "every column with :remapped_from must point at a column with a matching :remapped_to (the FE errors otherwise)"
          (doseq [col cols
                  :when (:remapped_from col)
                  :let [source-col (col-by-name (:remapped_from col))]]
            (is (= (:name col)
                   (:remapped_to source-col)))))))))

(defn- col-fingerprints
  "`{col-name fingerprint}` for every col in a query `result`."
  [result]
  (into {} (map (juxt :name :fingerprint)) (mt/cols result)))

(defn- results-metadata-fingerprints
  "`{col-name fingerprint}` for every column of the `:results_metadata` of a query `result`. The insights step copies
  the cols' fingerprint when they carry one; a row-restricted run returns none here either, since the frontend posts
  `:results_metadata` back as the Card's `result_metadata` on save."
  [result]
  (into {} (map (juxt :name :fingerprint)) (-> result :data :results_metadata :columns)))

(deftest sandboxed-results-omit-fingerprints-test
  (testing "BOT-2115: result cols for a sandboxed user carry no fingerprint, since it describes rows the sandbox hides"
    (testing "control: the same non-admin without a sandbox gets the fingerprint, in cols and results_metadata"
      (let [result (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query venues))]
        (is (=? {"PRICE"    {:global {:distinct-count 4}}
                 "LATITUDE" {:type {:type/Number {:min number?}}}}
                (col-fingerprints result)))
        (is (=? {"PRICE" {:global {:distinct-count 4}}}
                (results-metadata-fingerprints result)))))
    (met/with-gtaps! {:gtaps      {:venues (venues-price-mbql-gtap-def)}
                      :attributes {:price 1}}
      ;; built inside the sandbox, which runs against a temp copy of the test DB
      (let [query  (mt/mbql-query venues)
            result (mt/user-http-request :rasta :post 202 "dataset" query)]
        (testing "sanity check: the sandbox is in force"
          (is (true? (-> result :data :is_sandboxed)))
          (is (= #{1} (into #{} (map #(nth % 5)) (mt/rows result)))))
        (is (seq (mt/cols result)))
        (is (every? nil? (vals (col-fingerprints result))))
        (testing "results_metadata carries no fingerprint either: the frontend posts it back as the Card's result_metadata"
          (is (seq (-> result :data :results_metadata :columns)))
          (is (every? nil? (vals (results-metadata-fingerprints result)))))
        (testing "an unsandboxed admin still gets the fingerprint, in cols and results_metadata"
          (let [result (mt/user-http-request :crowberto :post 202 "dataset" query)]
            (is (=? {"PRICE"    {:global {:distinct-count 4}}
                     "LATITUDE" {:type {:type/Number {:min number?}}}}
                    (col-fingerprints result)))
            (is (=? {"PRICE" {:global {:distinct-count 4}}}
                    (results-metadata-fingerprints result)))))))))

(deftest sandboxed-card-and-dashcard-results-omit-fingerprints-test
  (testing "BOT-2115: saved card and dashcard results for a sandboxed user carry no fingerprint"
    (met/with-gtaps! {:gtaps      {:venues (venues-price-mbql-gtap-def)}
                      :attributes {:price 1}}
      ;; the HTTP endpoints need real Card, Dashboard and DashboardCard rows; a mock metadata provider cannot stand in
      #_{:clj-kondo/ignore [:discouraged-var]}
      (mt/with-temp [:model/Collection    {collection-id :id} {}
                     :model/Card          {card-id :id}       {:dataset_query (mt/mbql-query venues)
                                                               :collection_id collection-id}
                     :model/Dashboard     {dashboard-id :id}  {:collection_id collection-id}
                     :model/DashboardCard {dashcard-id :id}   {:dashboard_id dashboard-id
                                                               :card_id      card-id}]
        (perms/grant-collection-read-permissions! &group collection-id)
        (testing "an admin run persists the card's result_metadata, fingerprints over the whole table included"
          (mt/user-http-request :crowberto :post 202 (format "card/%d/query" card-id))
          (is (=? [{:name "ID"} {:name "NAME"} {:name "CATEGORY_ID"} {:name "LATITUDE"} {:name "LONGITUDE"}
                   {:name "PRICE", :fingerprint {:global {:distinct-count 4}}}]
                  (t2/select-one-fn :result_metadata :model/Card :id card-id))))
        (let [persisted (t2/select-one-fn :result_metadata :model/Card :id card-id)]
          (doseq [[path url] {"card"     (format "card/%d/query" card-id)
                              "dashcard" (format "dashboard/%d/dashcard/%d/card/%d/query"
                                                 dashboard-id dashcard-id card-id)}]
            (testing path
              (let [result (mt/user-http-request :rasta :post 202 url)]
                (is (true? (-> result :data :is_sandboxed)))
                (is (seq (mt/cols result)))
                (is (every? nil? (vals (col-fingerprints result))))
                (testing "the sandboxed run's results_metadata carries no fingerprint either"
                  (is (=? {:name "PRICE", :fingerprint (symbol "nil #_\"key is not present.\"")}
                          (last (-> result :data :results_metadata :columns)))))
                (testing "and is not persisted on the Card, where every reader would see it (BOT-2115)"
                  (is (= persisted (t2/select-one-fn :result_metadata :model/Card :id card-id))))))))))))

(deftest sandboxed-join-results-omit-fingerprints-test
  (testing "BOT-2115: when a sandboxed table is joined to an unrestricted one, no result col carries a fingerprint"
    (met/with-gtaps! {:gtaps      {:venues (venues-price-mbql-gtap-def)}
                      :attributes {:price 1}}
      (data-perms/set-table-permission! &group (mt/id :categories) :perms/create-queries :query-builder)
      (data-perms/set-database-permission! &group (mt/id) :perms/view-data :unrestricted)
      (let [result (mt/user-http-request :rasta :post 202 "dataset"
                                         (mt/mbql-query venues
                                           {:joins [{:source-table $$categories
                                                     :fields       :all
                                                     :condition    [:= $category_id &c.categories.id]
                                                     :alias        "c"}]}))]
        (is (true? (-> result :data :is_sandboxed)))
        (testing "sanity check: the joined table's cols are in the result"
          (is (contains? (set (map :table_id (mt/cols result))) (mt/id :categories))))
        (is (every? nil? (vals (col-fingerprints result))))))))

(deftest native-sandbox-results-omit-fingerprints-test
  (testing "BOT-2115: result cols for a user sandboxed by a native query carry no fingerprint"
    (met/with-gtaps! {:gtaps {:venues {:query (mt/native-query {:query "SELECT * FROM VENUES WHERE PRICE = 1"})}}}
      (let [result (mt/user-http-request :rasta :post 202 "dataset" (mt/mbql-query venues))]
        (is (true? (-> result :data :is_sandboxed)))
        (is (= 22 (count (mt/rows result))))
        (is (every? nil? (vals (col-fingerprints result))))))))

(deftest sandboxed-binned-query-still-works-test
  (testing "BOT-2115: stripping fingerprints from results must not break binning, which needs them in preprocessing"
    (met/with-gtaps! {:gtaps      {:venues (venues-price-mbql-gtap-def)}
                      :attributes {:price 1}}
      (let [result (mt/user-http-request :rasta :post 202 "dataset"
                                         (mt/mbql-query venues
                                           {:aggregation [[:count]]
                                            :breakout    [[:field %latitude {:binning {:strategy :num-bins
                                                                                       :num-bins 10}}]]}))]
        (is (=? {:status "completed", :data {:is_sandboxed true}} result))
        (is (= 22 (reduce + (map second (mt/rows result)))))
        (is (=? {:binning_info {:binning_strategy "num-bins"}} (first (mt/cols result))))
        (is (every? nil? (vals (col-fingerprints result))))))))

(deftest sandboxed-cached-results-omit-fingerprints-test
  (testing "BOT-2115: a cached result replayed to a sandboxed user carries no fingerprint"
    (cache-test/with-mock-cache! [save-chan]
      (met/with-gtaps! {:gtaps      {:venues (venues-price-mbql-gtap-def)}
                        :attributes {:price 1}}
        (letfn [(run-query []
                  (qp/process-query (assoc (mt/mbql-query venues)
                                           :cache-strategy {:type             :ttl
                                                            :multiplier       60
                                                            :avg-execution-ms 10
                                                            :min_duration_ms  0})))]
          (let [result (run-query)]
            (is (nil? (:cached (:cache/details result))))
            (is (true? (-> result :data :is_sandboxed)))
            (is (seq (mt/cols result)))
            (is (every? nil? (vals (col-fingerprints result))))
            (is (every? nil? (vals (results-metadata-fingerprints result)))))
          (testing "cache entry should be saved within 5 seconds"
            (let [[_ chan] (a/alts!! [save-chan (a/timeout 5000)])]
              (is (= save-chan chan))))
          (let [result (run-query)]
            (is (true? (:cached (:cache/details result))))
            (is (true? (-> result :data :is_sandboxed)))
            (is (seq (mt/cols result)))
            (is (every? nil? (vals (col-fingerprints result))))
            (testing "results_metadata is rebuilt on replay and carries no fingerprint either"
              (is (seq (-> result :data :results_metadata :columns)))
              (is (every? nil? (vals (results-metadata-fingerprints result)))))))))))

(deftest sandboxed-pivot-results-omit-fingerprints-test
  (testing "BOT-2115: pivot query results for a sandboxed user carry no fingerprint"
    (met/with-gtaps! {:gtaps      {:venues (venues-price-mbql-gtap-def)}
                      :attributes {:price 1}}
      (let [result (qp.pivot/run-pivot-query
                    (merge (mt/mbql-query venues
                             {:aggregation [[:count]]
                              :breakout    [$price $category_id]})
                           {:pivot-rows [0] :pivot-cols [1]}))]
        (is (=? {:status :completed, :data {:is_sandboxed true}} result))
        (is (seq (mt/cols result)))
        (is (every? nil? (vals (col-fingerprints result))))))))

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
