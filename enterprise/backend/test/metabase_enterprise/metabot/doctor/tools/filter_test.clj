(ns metabase-enterprise.metabot.doctor.tools.filter-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.tools.filter :as doctor.filter]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- run-tool [args]
  (mt/with-current-user (mt/user->id :crowberto)
    (:output (tools.core/handle doctor.filter/filter-status-tool args nil))))

(defn- error-of [args]
  (tools.error/classify (is (thrown? clojure.lang.ExceptionInfo (run-tool args)))))

(defn- line-with [out text]
  (some #(when (str/includes? % text) %) (str/split-lines out)))

(defn- table-query [table]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table)))))

(deftest field-test
  (mt/with-temp-copy-of-db
    (let [field-id (mt/id :venues :name)]
      (t2/update! :model/Field :id field-id {:has_field_values "search" :visibility_type "sensitive"})
      (t2/delete! :model/FieldValues :field_id field-id)
      (let [out (run-tool {:field_id field-id})]
        (testing "the column, its Filtering and its Visibility with the labels the admin sees"
          (is (line-with out (str "Column: \"PUBLIC\".\"VENUES\".\"NAME\" (field id " field-id ", table id " (mt/id :venues)
                                  "), active")))
          (is (= "Filtering: search (\"Search box\")" (line-with out "Filtering:")))
          (is (= "Visibility: sensitive (\"Do not include\")" (line-with out "Visibility:")))
          (is (line-with out "SQL can still read it")))
        (testing "a scan stores no list, and the tool says why"
          (is (= "Stored values: none. A scan stores none, because its Visibility is sensitive."
                 (line-with out "Stored values:"))))))))

(deftest field-stored-values-test
  (mt/with-temp-copy-of-db
    (let [field-id (mt/id :venues :price)]
      (t2/update! :model/Field :id field-id {:has_field_values "auto-list" :visibility_type "normal"})
      (t2/delete! :model/FieldValues :field_id field-id)
      (t2/insert! :model/FieldValues {:field_id field-id :type :full :values [1 2 3 4] :has_more_values true})
      (let [out (run-tool {:field_id field-id})]
        (testing "auto-list reads as what a filter shows"
          (is (= "Filtering: auto-list, so a filter shows list (\"A list of all values\")" (line-with out "Filtering:"))))
        (testing "the stored list is counted and dated, never listed"
          (is (str/starts-with? (line-with out "Stored values:")
                                "Stored values: 4, the list was cut at its limit. Updated "))
          (is (line-with out "Only the first values are in the list"))
          (is (not (re-find #"\[1 2 3 4\]|1, 2, 3, 4" out))))))))

(deftest field-no-stored-values-test
  (testing "a column with a list and no stored values: what stores them, as a scheduled scan skips the column"
    (mt/with-temp-copy-of-db
      (let [field-id (mt/id :venues :price)]
        (t2/update! :model/Field :id field-id {:has_field_values "list" :visibility_type "normal"})
        (t2/delete! :model/FieldValues :field_id field-id)
        (sync.field-values/update-field-values-for-table! (t2/select-one :model/Table :id (mt/id :venues)))
        (is (not (t2/exists? :model/FieldValues :field_id field-id)))
        (is (= (str "Stored values: none yet. Metabase stores them when a filter first asks for the list, or when an "
                    "admin clicks \"Re-scan field\" for this column. Scheduled scans, and re-scans of the table or the "
                    "database, skip a column that has no stored values.")
               (line-with (run-tool {:field_id field-id}) "Stored values:")))))))

(deftest field-stale-stored-values-test
  (testing "a list stored before Filtering changed to Plain input box is not offered, and the tool says so"
    (mt/with-temp-copy-of-db
      (let [field-id (mt/id :venues :price)]
        (t2/update! :model/Field :id field-id {:has_field_values "none" :visibility_type "normal"})
        (t2/delete! :model/FieldValues :field_id field-id)
        (t2/insert! :model/FieldValues {:field_id field-id :type :full :values [1 2 3 4]})
        (let [out (run-tool {:field_id field-id})]
          (is (= (str "Stored values: 4 from an earlier setting are still stored, but no filter offers them, because "
                      "its Filtering is not a list.")
                 (line-with out "Stored values:")))
          (is (not (line-with out "A filter offers the stored values"))))))))

(deftest table-test
  (mt/with-temp-copy-of-db
    (t2/update! :model/Field :id (mt/id :venues :name) {:has_field_values "none"})
    (t2/update! :model/Field :id (mt/id :venues :latitude) {:visibility_type "details-only"})
    (t2/update! :model/Field :id (mt/id :venues :category_id) {:has_field_values "list"})
    (t2/update! :model/Field :id (mt/id :venues :id) {:active false})
    (let [out (run-tool {:table_id (mt/id :venues)})]
      (testing "only the columns with a setting that changes filters or the query builder"
        (is (line-with out "Columns with a setting that changes filters or the query builder (4):"))
        (testing "also a list set by hand, where not set would give another Filtering"
          (is (line-with out (str "- \"CATEGORY_ID\" (field id " (mt/id :venues :category_id) "): Filtering list (\"A list "
                                  "of all values\"), where not set would give none"))))
        (is (line-with out (str "- \"NAME\" (field id " (mt/id :venues :name) "): Filtering none (\"Plain input box\"), "
                                "where not set would give search")))
        (testing "and a Visibility that filters ignore says so"
          (is (line-with out (str "- \"LATITUDE\" (field id " (mt/id :venues :latitude) "): Visibility details-only "
                                  "(\"Only in detail views\"), which hides it only in the table of results: filters "
                                  "still offer it"))))
        (is (not (line-with out "- \"PRICE\""))))
      (testing "active columns come first, so that the cut at the limit keeps them"
        (is (= ["NAME" "CATEGORY_ID" "LATITUDE" "ID"]
               (keep #(second (re-find #"^- \"([A-Z_]+)\" \(field id" %)) (str/split-lines out))))))
    (testing "one column by name"
      (is (line-with (run-tool {:table_id (mt/id :venues) :column "latitude"}) "Visibility: details-only")))))

(deftest dashboard-test
  (mt/with-temp [:model/Collection {collection-id :id} {:name "Lists"}
                 :model/Card {sql-card-id :id} {:name          "Source list"
                                                :collection_id collection-id
                                                :dataset_query (table-query :categories)}
                 :model/Card {trashed-id :id} {:name          "Trashed list"
                                               :archived      true
                                               :dataset_query (table-query :categories)}
                 :model/Dashboard {dashboard-id :id}
                 {:name       "Sales"
                  :parameters [{:id "p1" :slug "category" :name "Category" :type :string/=}
                               {:id "p2" :slug "price" :name "Price" :type :number/= :default [2]
                                :values_source_type "static-list"
                                :values_source_config {:values ["secret-a" "secret-b"]}}
                               {:id "p3" :slug "name" :name "Name" :type :string/=
                                :values_source_type "card"
                                :values_source_config {:card_id     sql-card-id
                                                       :value_field [:field (mt/id :categories :name) nil]}}
                               {:id "p4" :slug "venue" :name "Venue" :type :string/=
                                :values_source_type "card"
                                :values_source_config {:card_id     sql-card-id
                                                       :value_field [:field (mt/id :venues :name) nil]}}
                               {:id "p5" :slug "old" :name "Old" :type :string/=
                                :values_source_type "card"
                                :values_source_config {:card_id     trashed-id
                                                       :value_field [:field (mt/id :categories :name) nil]}}]}
                 :model/Card {venues-id :id} {:name "Venues" :dataset_query (table-query :venues)}
                 :model/Card {categories-id :id} {:name "Categories" :dataset_query (table-query :categories)}
                 :model/Card {checkins-id :id} {:name "Checkins" :dataset_query (table-query :checkins)}
                 :model/DashboardCard {venues-dc :id}
                 {:dashboard_id dashboard-id :card_id venues-id
                  :parameter_mappings [{:parameter_id "p1" :card_id venues-id
                                        :target [:dimension [:field (mt/id :venues :category_id) nil]]}]}
                 :model/DashboardCard {categories-dc :id}
                 {:dashboard_id dashboard-id :card_id categories-id
                  :parameter_mappings [{:parameter_id "p1" :card_id categories-id
                                        :target [:dimension [:field (mt/id :categories :id) nil]]}]}
                 :model/DashboardCard {checkins-dc :id} {:dashboard_id dashboard-id :card_id checkins-id}]
    (testing "the overview lists each filter with its source and how many cards it is connected to"
      (let [out (run-tool {:dashboard_id dashboard-id})]
        (is (str/starts-with? out (str "Dashboard: \"Sales\" (id " dashboard-id "), 5 filters, 3 cards with data")))
        (is (line-with out "- \"Category\" (id \"p1\", string/=): values from the connected columns, default none, connected to 2 of 3 cards"))
        (is (line-with out "- \"Price\" (id \"p2\", number/=): values from a fixed list of 2 values, default set, connected to 0 of 3 cards"))
        (is (line-with out (str "- \"Name\" (id \"p3\", string/=): values from the question \"Source list\" (id "
                                sql-card-id "), in collection id " collection-id ", default none")))
        (testing "a question in the trash: the connected columns"
          (let [trashed (str "from the question \"Trashed list\" (id " trashed-id "), in collection \"root\", in the "
                             "trash: the filter uses the connected columns instead")]
            (is (line-with out (str "- \"Old\" (id \"p5\", string/=): values " trashed ", default none")))
            (is (= (str "Values: " trashed)
                   (line-with (run-tool {:dashboard_id dashboard-id :filter "old"}) "Values:")))))
        (testing "a question that no longer returns the column of the values source: the connected columns"
          (is (line-with out (str "- \"Venue\" (id \"p4\", string/=): values from the question \"Source list\" (id "
                                  sql-card-id "), in collection id " collection-id ", whose query no longer returns "
                                  "the column of the values source: the filter uses the connected columns instead"))))
        (testing "and never a value or a default"
          (is (not (re-find #"secret-a|secret-b|\[2\]" out))))))
    (testing "one filter by slug: its columns grouped by field with the cards, and the cards it misses"
      (let [out (run-tool {:dashboard_id dashboard-id :filter "category"})]
        (is (line-with out "Filter: \"Category\" (id \"p1\", string/=), slug \"category\""))
        (is (line-with out "Connected to 2 of 3 cards:"))
        (is (line-with out (str "- Column \"PUBLIC\".\"VENUES\".\"CATEGORY_ID\" (field id " (mt/id :venues :category_id))))
        (is (line-with out (str "\"Venues\" (card id " venues-id ", dashcard " venues-dc ")")))
        (is (line-with out (str "\"Categories\" (card id " categories-id ", dashcard " categories-dc ")")))
        (is (line-with out (str "Not connected (1): \"Checkins\" (card id " checkins-id ", dashcard " checkins-dc ")")))
        (testing "a foreign key and the key that it points to are the usual setup, not different columns"
          (is (line-with out (str "Note: The connected columns are foreign keys to the column with field id "
                                  (mt/id :categories :id) ", or that column")))
          (is (not (line-with out "The connected cards use different columns"))))))
    (testing "a filter whose values come from a question notes the permission of its collection, for signed-in people"
      (is (line-with (run-tool {:dashboard_id dashboard-id :filter "Name"})
                     (str "Note: A signed-in person who cannot view the collection of the source question does not get "
                          "its list. Public links and guest or static embeds skip that check."))))))

(deftest dashboard-different-columns-test
  (mt/with-temp [:model/Card {venues-id :id} {:name "Venues" :dataset_query (table-query :venues)}
                 :model/Card {categories-id :id} {:name "Categories" :dataset_query (table-query :categories)}
                 :model/Dashboard {dashboard-id :id}
                 {:name "Names" :parameters [{:id "n" :slug "name" :name "Name" :type :string/=}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id venues-id
                  :parameter_mappings [{:parameter_id "n" :card_id venues-id
                                        :target [:dimension [:field (mt/id :venues :name) nil]]}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id categories-id
                  :parameter_mappings [{:parameter_id "n" :card_id categories-id
                                        :target [:dimension [:field (mt/id :categories :name) nil]]}]}]
    (testing "columns that are not keys to one column are different columns"
      (is (line-with (run-tool {:dashboard_id dashboard-id})
                     "Note: The connected cards use different columns.")))))

(deftest dashboard-foreign-keys-of-one-table-test
  (mt/with-temp [:model/Table {users-id :id} {:db_id (mt/id)}
                 :model/Field {user-id :id} {:table_id users-id :name "ID" :semantic_type :type/PK}
                 :model/Table {docs-id :id} {:db_id (mt/id)}
                 :model/Field {created-id :id} {:table_id docs-id :name "CREATED_BY" :semantic_type :type/FK
                                                :fk_target_field_id user-id}
                 :model/Field {approved-id :id} {:table_id docs-id :name "APPROVED_BY" :semantic_type :type/FK
                                                 :fk_target_field_id user-id}
                 :model/Card {card-id :id} {:name "Docs" :dataset_query (table-query :venues)}
                 :model/Dashboard {dashboard-id :id}
                 {:name "Docs" :parameters [{:id "u" :slug "user" :name "User" :type :number/=}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id card-id
                  :parameter_mappings [{:parameter_id "u" :card_id card-id
                                        :target [:dimension [:field created-id nil]]}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id card-id
                  :parameter_mappings [{:parameter_id "u" :card_id card-id
                                        :target [:dimension [:field approved-id nil]]}]}]
    (testing "two foreign keys of one table to the same column are different columns, not the usual setup"
      (let [out (run-tool {:dashboard_id dashboard-id})]
        (is (line-with out "Note: The connected cards use different columns."))
        (is (not (line-with out "the usual way to connect one filter")))))))

(deftest dashboard-names-are-quoted-test
  (testing "a name cannot close its quotes or add a line to the output"
    (mt/with-temp [:model/Dashboard {dashboard-id :id}
                   {:name       "Sales\" (id 1)\nDefault: none"
                    :parameters [{:id "p1" :slug "a" :name "Region\", connected\nto all" :type :string/=}]}]
      (let [out (run-tool {:dashboard_id dashboard-id})]
        (is (str/starts-with? out (str "Dashboard: \"Sales\\\" (id 1)\\nDefault: none\" (id " dashboard-id ")")))
        (is (line-with out "Filter: \"Region\\\", connected\\nto all\" (id \"p1\", string/=)"))))))

(deftest errors-test
  (testing "no target, or two"
    (is (=? {:code ::doctor.filter/invalid-arguments :data {:problem :target}} (error-of {})))
    (is (=? {:code ::doctor.filter/invalid-arguments :data {:problem :target}}
            (error-of {:table_id (mt/id :venues) :field_id (mt/id :venues :name)}))))
  (testing "filter and column need their parent"
    (is (=? {:code ::doctor.filter/invalid-arguments :data {:problem :filter}}
            (error-of {:table_id (mt/id :venues) :filter "x"})))
    (is (=? {:code ::doctor.filter/invalid-arguments :data {:problem :column}}
            (error-of {:field_id (mt/id :venues :name) :column "x"}))))
  (testing "a column that the table does not have"
    (is (=? {:code ::doctor.filter/selector-not-found :data {:kind :column}}
            (error-of {:table_id (mt/id :venues) :column "no_such_column"}))))
  (testing "a dashboard, table or column that does not exist"
    (is (=? {:code :metabase.metabot.tools.recoverable.common/not-found :data {:kind :dashboard}}
            (error-of {:dashboard_id Integer/MAX_VALUE})))
    (is (=? {:code :metabase.metabot.tools.recoverable.common/not-found :data {:kind :table}}
            (error-of {:table_id Integer/MAX_VALUE})))
    (is (=? {:code :metabase.metabot.tools.recoverable.common/not-found :data {:kind :field}}
            (error-of {:field_id Integer/MAX_VALUE})))))

(defn- sql-venues-query
  "A SQL query of venues with a field filter `category` on the category id and a basic text variable `name`."
  []
  (let [query (lib/native-query (mt/metadata-provider)
                                "SELECT * FROM venues WHERE {{category}} AND name = {{name}}")]
    (lib/with-template-tags query
      (mapv #(cond-> %
               (= "category" (:name %)) (assoc :type        :dimension
                                               :field-id    (mt/id :venues :category_id)
                                               :widget-type :number/=))
            (lib/template-tags query)))))

(deftest dashboard-sql-targets-test
  (mt/with-temp [:model/Card {sql-id :id}
                 {:name          "SQL venues"
                  :dataset_query (sql-venues-query)}
                 :model/Dashboard {dashboard-id :id}
                 {:name       "SQL"
                  :parameters [{:id "c" :slug "category" :name "Category" :type :number/=}
                               {:id "n" :slug "name" :name "Name" :type :string/=}
                               {:id "x" :slug "fixed" :name "Fixed" :type :number/=
                                :values_source_type "static-list" :values_source_config {:values [1 2]}}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id sql-id
                  :parameter_mappings [{:parameter_id "c" :card_id sql-id
                                        :target [:dimension [:template-tag "category"]]}
                                       {:parameter_id "n" :card_id sql-id
                                        :target [:variable [:template-tag "name"]]}
                                       {:parameter_id "x" :card_id sql-id
                                        :target [:variable [:template-tag "name"]]}]}]
    (testing "a number filter connected to a basic variable is a text box, which suggests no fixed list"
      (is (= "Values: none, the widget is an Input box, which does not use its values source static-list"
             (line-with (run-tool {:dashboard_id dashboard-id :filter "x"}) "Values:"))))
    (testing "a field filter resolves to its column"
      (is (line-with (run-tool {:dashboard_id dashboard-id :filter "c"})
                     (str "- Column \"PUBLIC\".\"VENUES\".\"CATEGORY_ID\" (field id " (mt/id :venues :category_id)))))
    (testing "a basic variable has no column"
      (is (line-with (run-tool {:dashboard_id dashboard-id :filter "n"})
                     "- A basic SQL variable, no column. Cards: \"SQL venues\"")))
    (testing "a filter connected to a basic variable, with no values query type, is an Input box, as the dashboard shows it"
      (let [out (run-tool {:dashboard_id dashboard-id})]
        (is (line-with out "- \"Name\" (id \"n\", string/=): values none, the widget is an Input box, default none"))
        (is (line-with out "- \"Category\" (id \"c\", number/=): values from the connected columns")))
      (is (= "Values: none, the widget is an Input box" (line-with (run-tool {:dashboard_id dashboard-id :filter "n"})
                                                                   "Values:"))))))

(deftest dashboard-expression-target-test
  (let [mp    (mt/metadata-provider)
        query (lib/expression (table-query :venues) "Up" (lib/+ (lib.metadata/field mp (mt/id :venues :price)) 1))]
    (mt/with-temp [:model/Card {card-id :id} {:name "Venues up" :dataset_query query}
                   :model/Dashboard {dashboard-id :id}
                   {:name "Up" :parameters [{:id "u" :slug "up" :name "Up" :type :number/=}]}
                   :model/DashboardCard _
                   {:dashboard_id dashboard-id :card_id card-id
                    :parameter_mappings [{:parameter_id "u" :card_id card-id
                                          :target [:dimension [:expression "Up"]]}]}
                   :model/Dashboard {renamed-id :id}
                   {:name "Renamed" :parameters [{:id "u" :slug "up" :name "Up" :type :number/=}]}
                   :model/DashboardCard _
                   {:dashboard_id renamed-id :card_id card-id
                    :parameter_mappings [{:parameter_id "u" :card_id card-id
                                          :target [:dimension [:expression "Old up"]]}]}]
      (testing "a filter connected to a custom column names the custom column, not a column that is not found"
        (let [out (run-tool {:dashboard_id dashboard-id})]
          (is (line-with out (str "- The custom column \"Up\" of the card, which is not a table column. "
                                  "Cards: \"Venues up\"")))
          (is (not (line-with out "not found")))
          (testing "and says that a filter with no table column shows no dropdown"
            (is (line-with out "Note: The filter is connected to no table column")))))
      (testing "a custom column that the question no longer has is not found"
        (let [out (run-tool {:dashboard_id renamed-id})]
          (is (line-with out "- A column \"Old up\" that is not found in a table. Cards: \"Venues up\""))
          (is (not (line-with out "The custom column"))))))))

(deftest dashboard-series-test
  (mt/with-temp [:model/Card {actuals-id :id} {:name "Actuals" :dataset_query (table-query :venues)}
                 :model/Card {forecast-id :id} {:name "Forecast" :dataset_query (table-query :venues)}
                 :model/Dashboard {dashboard-id :id}
                 {:name "Plan" :parameters [{:id "r" :slug "region" :name "Region" :type :number/=}
                                            {:id "s" :slug "series" :name "Series" :type :number/=}]}
                 :model/DashboardCard {dashcard-id :id}
                 {:dashboard_id dashboard-id :card_id actuals-id
                  :parameter_mappings [{:parameter_id "r" :card_id actuals-id
                                        :target [:dimension [:field (mt/id :venues :category_id) nil]]}
                                       {:parameter_id "s" :card_id forecast-id
                                        :target [:dimension [:field (mt/id :venues :category_id) nil]]}]}
                 :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id :card_id forecast-id :position 0}]
    (testing "each card of a chart counts, and a series without a mapping is not connected"
      (let [out (run-tool {:dashboard_id dashboard-id})]
        (is (str/starts-with? out (str "Dashboard: \"Plan\" (id " dashboard-id "), 2 filters, 2 cards with data")))
        (is (line-with out "- \"Region\" (id \"r\", number/=): values from the connected columns, default none, connected to 1 of 2 cards"))
        (is (line-with out "- \"Series\" (id \"s\", number/=): values from the connected columns, default none, connected to 1 of 2 cards")))
      (is (line-with (run-tool {:dashboard_id dashboard-id :filter "r"})
                     (str "Not connected (1): \"Forecast\" (card id " forecast-id ", dashcard " dashcard-id ")")))
      (is (line-with (run-tool {:dashboard_id dashboard-id :filter "s"})
                     (str "Not connected (1): \"Actuals\" (card id " actuals-id ", dashcard " dashcard-id ")"))))))

(deftest dashboard-mapping-of-a-deleted-series-test
  (mt/with-temp [:model/Card {actuals-id :id} {:name "Actuals" :dataset_query (table-query :venues)}
                 :model/Card {forecast-id :id} {:name "Forecast" :dataset_query (table-query :venues)}
                 :model/Dashboard {dashboard-id :id}
                 {:name "Plan" :parameters [{:id "s" :slug "series" :name "Series" :type :number/=}]}
                 :model/DashboardCard {dashcard-id :id}
                 {:dashboard_id dashboard-id :card_id actuals-id
                  :parameter_mappings [{:parameter_id "s" :card_id forecast-id
                                        :target [:dimension [:field (mt/id :venues :category_id) nil]]}]}
                 :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id :card_id forecast-id :position 0}]
    (testing "a mapping of a series connects the series"
      (is (line-with (run-tool {:dashboard_id dashboard-id :filter "s"}) "Connected to 1 of 2 cards:")))
    (t2/delete! :model/Card :id forecast-id)
    (testing "after the series question is deleted, its mapping connects no card: the dashboard filters nothing with it"
      (let [out (run-tool {:dashboard_id dashboard-id :filter "s"})]
        (is (line-with out "Connected to 0 of 1 cards"))
        (is (line-with out (str "Not connected (1): \"Actuals\" (card id " actuals-id ", dashcard " dashcard-id ")")))
        (is (line-with out (str "Note: 1 connection names a question that is no longer on its card, so it filters "
                                "nothing (dashcards " dashcard-id ").")))
        (is (not (line-with out "Column ")))))))

(deftest dashboard-statement-count-test
  (mt/with-temp [:model/Card {card-id :id} {:name "Venues" :dataset_query (table-query :venues)}
                 :model/Dashboard {dashboard-id :id}
                 {:name "Counted" :parameters [{:id "c" :slug "category" :name "Category" :type :number/=}]}]
    (let [add-dashcards! (fn [n]
                           (t2/insert! :model/DashboardCard
                                       (repeat n {:dashboard_id dashboard-id :card_id card-id :row 0 :col 0
                                                  :size_x 4 :size_y 4
                                                  :parameter_mappings [{:parameter_id "c" :card_id card-id
                                                                        :target [:dimension [:field (mt/id :venues :category_id) nil]]}]})))
          counted        (fn [] (t2/with-call-count [call-count]
                                  (run-tool {:dashboard_id dashboard-id :filter "c"})
                                  (call-count)))]
      (add-dashcards! 2)
      (counted)
      (let [two (counted)]
        (add-dashcards! 4)
        (testing "the statements of one filter do not grow with the cards it is connected to"
          (is (= two (counted))))))))

(deftest dashboard-statement-count-of-different-cards-test
  (testing "the statements of one filter do not grow with the different cards that it is connected to by column name"
    (let [source   (fn [table]
                     (let [query (table-query table)]
                       {:dataset_query query :result_metadata (lib/returned-columns query)}))
          mp       (mt/metadata-provider)
          on       (fn [source-id] {:dataset_query (lib/query mp (lib.metadata/card mp source-id))})
          connect  (fn [dashboard-id card-id]
                     {:dashboard_id       dashboard-id
                      :card_id            card-id
                      :parameter_mappings [{:parameter_id "i" :card_id card-id
                                            :target [:dimension [:field "ID" {:base-type :type/Integer}]]}]})
          filters  {:parameters [{:id "i" :slug "id" :name "ID" :type :number/=}]}]
      (mt/with-temp [:model/Card {venues :id}     (source :venues)
                     :model/Card {categories :id} (source :categories)
                     :model/Card {checkins :id}   (source :checkins)
                     :model/Card {card-1 :id}     (on venues)
                     :model/Card {card-2 :id}     (on checkins)
                     :model/Card {card-3 :id}     (on categories)
                     :model/Dashboard {two :id}   filters
                     :model/Dashboard {three :id} filters
                     :model/DashboardCard _ (connect two card-1)
                     :model/DashboardCard _ (connect two card-2)
                     :model/DashboardCard _ (connect three card-1)
                     :model/DashboardCard _ (connect three card-2)
                     :model/DashboardCard _ (connect three card-3)]
        (let [ids     (mapv #(mt/id % :id) [:venues :checkins :categories])
              counted (fn [dashboard-id field-ids]
                        (t2/with-call-count [call-count]
                          (let [out (run-tool {:dashboard_id dashboard-id})]
                            (doseq [field-id field-ids]
                              (is (line-with out (str "(field id " field-id ",")))))
                          (call-count)))]
          (counted two (take 2 ids))
          ;; two cards, not one: columns of more than one table take one more statement, for their foreign keys. Both
          ;; dashboards have a foreign key to a table of no card, which takes one statement for all such tables.
          (is (= (counted two (take 2 ids))
                 (counted three ids))))))))

(deftest input-box-test
  (mt/with-temp [:model/Card {card-id :id} {:name "Old list" :dataset_query (table-query :categories) :archived true}
                 :model/Dashboard {dashboard-id :id}
                 {:name       "Sales"
                  :parameters [{:id "p1" :slug "name" :name "Name" :type :string/= :values_query_type "none"
                                :values_source_type "card"
                                :values_source_config {:card_id     card-id
                                                       :value_field [:field (mt/id :categories :name) nil]}}
                               {:id "p2" :slug "text" :name "Text" :type :string/contains}]}]
    (testing "an Input box offers no values, also when its source question is in the trash"
      (let [out (run-tool {:dashboard_id dashboard-id})]
        (is (line-with out "- \"Name\" (id \"p1\", string/=): values none, the widget is an Input box, which does not use its values source card"))
        (is (not (line-with out "uses the connected columns")))
        (testing "a type whose widget is an Input box by default"
          (is (line-with out "- \"Text\" (id \"p2\", string/contains): values none, the widget is an Input box,")))))
    (testing "one Input box filter has no notes about a list"
      (let [out (run-tool {:dashboard_id dashboard-id :filter "Name"})]
        (is (= "Values: none, the widget is an Input box, which does not use its values source card"
               (line-with out "Values:")))
        (is (not (line-with out "cannot view the collection of the source question")))))))

(deftest number-search-box-test
  (mt/with-temp [:model/Dashboard {dashboard-id :id}
                 {:name       "Numbers"
                  :parameters [{:id "s" :slug "s" :name "Searched" :type :number/= :values_query_type "search"}
                               {:id "f" :slug "f" :name "Fixed" :type :number/= :values_query_type "search"
                                :values_source_type "static-list" :values_source_config {:values [1 2]}}
                               {:id "b" :slug "b" :name "Between" :type :number/between
                                :values_source_type "static-list" :values_source_config {:values [1 2]}}
                               {:id "l" :slug "l" :name "Listed" :type :number/= :values_query_type "list"}
                               {:id "n" :slug "n" :name "None" :type :number/= :values_query_type "none"}
                               {:id "t" :slug "t" :name "Text" :type :string/= :values_query_type "search"}]}]
    (let [out (run-tool {:dashboard_id dashboard-id})]
      (testing "a number filter set to Search box is a number input, which only suggests the values of a fixed list"
        (is (line-with out "- \"Searched\" (id \"s\", number/=): values none, the widget is a plain number input,"))
        (is (line-with out (str "- \"Fixed\" (id \"f\", number/=): values from a fixed list of 2 values, but only as "
                                "suggestions in a number input, not as a dropdown list"))))
      (testing "also when it is an Input box"
        (is (line-with out (str "- \"Between\" (id \"b\", number/between): values from a fixed list of 2 values, but "
                                "only as suggestions in a number input"))))
      (testing "the other settings of a number filter, and Search box on a text filter, keep their text"
        (is (line-with out "- \"Listed\" (id \"l\", number/=): values from the connected columns"))
        (is (line-with out "- \"None\" (id \"n\", number/=): values none, the widget is an Input box"))
        (is (line-with out "- \"Text\" (id \"t\", string/=): values from the connected columns"))))
    (testing "one such filter gives the same text"
      (is (= "Values: none, the widget is a plain number input"
             (line-with (run-tool {:dashboard_id dashboard-id :filter "s"}) "Values:"))))))

(deftest picker-widget-test
  (mt/with-temp [:model/Card {sql-id :id} {:name "SQL venues" :dataset_query (sql-venues-query)}
                 :model/Card {checkins-id :id} {:name "Checkins" :dataset_query (table-query :checkins)}
                 :model/Dashboard {dashboard-id :id}
                 {:name       "Pickers"
                  :parameters [{:id "d" :slug "day" :name "Day" :type :date/single}
                               {:id "r" :slug "range" :name "Range" :type :date/range}
                               {:id "u" :slug "unit" :name "Unit" :type :temporal-unit}
                               {:id "b" :slug "flag" :name "Flag" :type :boolean/=}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id sql-id
                  :parameter_mappings [{:parameter_id "d" :card_id sql-id
                                        :target [:variable [:template-tag "name"]]}]}
                 :model/DashboardCard _
                 {:dashboard_id dashboard-id :card_id checkins-id
                  :parameter_mappings [{:parameter_id "r" :card_id checkins-id
                                        :target [:dimension [:field (mt/id :checkins :date) nil]]}]}]
    (let [out (run-tool {:dashboard_id dashboard-id})]
      (testing "a date filter has a date picker, connected to a basic SQL variable or to a column"
        (is (line-with out "- \"Day\" (id \"d\", date/single): values none, the widget is a date picker, default none"))
        (is (line-with out "- \"Range\" (id \"r\", date/range): values none, the widget is a date picker, default none")))
      (testing "the other types with their own picker"
        (is (line-with out "- \"Unit\" (id \"u\", temporal-unit): values none, the widget is a time grouping picker, default none"))
        (is (line-with out "- \"Flag\" (id \"b\", boolean/=): values none, the widget is a true or false picker, default none"))))
    (testing "one filter with a picker has no note about a dropdown list"
      (let [out (run-tool {:dashboard_id dashboard-id :filter "r"})]
        (is (= "Values: none, the widget is a date picker" (line-with out "Values:")))
        (is (line-with out "- Column \"PUBLIC\".\"CHECKINS\".\"DATE\""))
        (is (not (line-with out "dropdown list")))))))
