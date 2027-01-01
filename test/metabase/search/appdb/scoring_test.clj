(ns metabase.search.appdb.scoring-test
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.collections.curation :as collections.curation]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.config.core :as config]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.permissions.core :as perms]
   [metabase.search.appdb.core :as search.appdb.core]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.scoring :as scoring]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.scoring :as search.scoring]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [toucan2.core :as t2])
  (:import
   (java.time Instant)
   (java.time.temporal ChronoUnit)))

(set! *warn-on-reflection* true)

;; Initialize before any tests run. The index scopes below write search-index bookkeeping; a later lazy
;; initialization would recreate the H2 test DB while a test is running.
(use-fixtures :once (fixtures/initialize :db :test-users))

;; We act on a random localized table, making this thread-safe.
(defmacro with-index-contents
  "Populate the index with the given appdb agnostic entity shapes."
  {:style/indent :defn}
  [entities & body]
  `(search.tu/with-temp-index-table
     ;; a nil connection is the ambient one, which is what these fixtures write on
     (#'specialization/batch-upsert! nil
                                     (search.index/active-table)
                                     (map (comp #'search.index/document->entry
                                                #'search.ingestion/->document)
                                          ~entities))
     ~@body))

(defn search-results**
  [search-string raw-ctx]
  (memoize/memo-clear! #'search.appdb.core/view-count-percentiles)
  (search.tu/search-results search-string (assoc raw-ctx :search-engine "appdb")))

(defn search-results*
  [search-string & {:as raw-ctx}]
  (mapv (juxt :model :id :name)
        (search-results** search-string raw-ctx)))

(defmacro with-weights [weight-map & body]
  `(mt/with-dynamic-fn-redefs [search.config/weights (constantly ~weight-map)]
     ~@body))

(defn search-results
  "Like search-results* but with a sanity check that search without weights returns a different result."
  [ranker-key search-string & {:as raw-ctx}]
  (let [result   (with-weights {ranker-key 1} (search-results* search-string raw-ctx))
        inverted (with-weights {ranker-key -1} (search-results* search-string raw-ctx))]
    ;; note that this may not be a strict reversal, due to ties.
    (is (not= inverted result)
        "sanity check: search-no-weights should be different")
    result))

(defn indifferent?
  "Check that the results and their order do not depend on the given ranker."
  [ranker-key search-string & {:as raw-ctx}]
  (= (with-weights {ranker-key 1} (search-results* search-string raw-ctx))
     (with-weights {ranker-key -1} (search-results* search-string raw-ctx))))

(deftest ^:parallel used-fields-text
  (with-index-contents []
    (testing "We have defined all the fields that we reference within our ranking expressions"
      (is (set/subset? (into #{}
                             (comp (mapcat #'search.spec/find-fields-expr)
                                   (filter (comp #{:this :search_index} first))
                                   (map (comp keyword u/->kebab-case-en name second))
                                   ;; Remove db-specific fields
                                   (remove #{:search-vector :query :search-terms :name-terms}))
                             (vals (scoring/scorers {:search-engine :search.engine/appdb
                                                     :search-string ""}
                                                    {})))
                       (into #{:model :model-id} (keys search.spec/attr-types)))))))

;; ---- index-ony rankers ----
;; These are the easiest to test, as they don't depend on other appdb state.

(deftest ^:parallel no-search-string-test
  (with-index-contents
    [{:model "card" :id 1 :name "orders"}]
    (testing "For better or worse, we can omit a search query"
      (is (= [["card" 1 "orders"]] (search-results* nil))))))

(deftest ^:parallel text-test
  (with-index-contents
    [{:model "card" :id 1 :name "orders"}
     {:model "card" :id 2 :name "unrelated"}
     {:model "card" :id 3 :name "classified" :description "available only by court order"}
     {:model "card" :id 4 :name "order"}
     {:model "card" :id 5 :name "orders, invoices, other stuff", :description "a verbose description"}
     {:model "card" :id 6 :name "ordering"}]
    (case (mdb/db-type)
      (:postgres :mysql)
      ;; WARNING: this is likely to diverge between appdb types as we support more.
      (testing "Title matches rank ahead of description matches"
        (let [[best rest] (split-at 2 (search-results :text "order"))]
          ;; The stemmer gives these two titles the same score.
          (is (= #{["card" 1 "orders"] ["card" 4 "order"]} (set best)))
          (is (= [["card" 5 "orders, invoices, other stuff"]
                  ["card" 6 "ordering"]
                  ["card" 3 "classified"]]
                 rest))))
      :h2
      ;; TODO text ranking (probably in-memory
      nil)))

(deftest connection-collation-test
  (when (= :mysql (mdb/db-type))
    (testing "Search works when the connection's collation differs from the index columns'"
      (with-index-contents
        [{:model "card", :id 1, :name "orders"}]
        (t2/with-connection [_conn]
          (let [{:keys [collation]} (t2/query-one {:select [[[:system-variable :collation_connection] :collation]]})]
            (t2/query ["SET SESSION collation_connection = 'utf8mb4_general_ci'"])
            (try
              (is (= [["card" 1 "orders"]] (search-results* "orders")))
              (finally
                (t2/query [(str "SET SESSION collation_connection = '" collation "'")])))))))))

(deftest ^:parallel exact-test
  (with-index-contents
    [{:model "card" :id 1 :name "the any most of stop words very"}
     {:model "card" :id 2 :name "stop words"}]
    (case (mdb/db-type)
      :postgres
      (testing "Preferences according to exact name matches, including stop words"
        (is (= [["card" 1 "the any most of stop words very"]
                ["card" 2 "stop words"]]
               (search-results :exact "the any most of stop words very"))))
      :mysql
      (is (= [["card" 1 "the any most of stop words very"]]
             (search-results* "the any most of stop words very")))
      :h2
      ;; TODO text ranking (probably in-memory
      nil)))

(deftest ^:parallel exact-normalization-test
  (with-index-contents
    [{:model "card" :id 1 :name "Sales,  Revenue"}
     {:model "card" :id 2 :name "Sales Revenue Report"}]
    (testing "Exact matching ignores commas and collapses whitespace runs"
      (is (= [["card" 1 "Sales,  Revenue"]
              ["card" 2 "Sales Revenue Report"]]
             (search-results :exact "sales revenue"))))))

(deftest ^:parallel table-display-name-scores-test
  (with-index-contents
    [{:model "table" :id 1 :name "telemetry" :display_name "Pa Events"}
     {:model "table" :id 2 :name "Summary" :description "Telemetry and Pa Events"}]
    (doseq [[scorer query] [[:exact "pa events"] [:prefix "pa eve"] [:exact "telemetry"] [:prefix "tele"]]]
      (testing (str scorer " on " query)
        (is (= [1 2] (mapv second (search-results scorer query)))))))
  (testing "A table whose names both match scores the same as one with a single match"
    (with-index-contents
      [{:model "table" :id 1 :name "pa_events" :display_name "Pa Events"}
       {:model "table" :id 2 :name "Pa Events" :display_name "Pa Events"}]
      (doseq [[scorer query] [[:exact "pa events"] [:prefix "pa eve"]]]
        (testing (str scorer " on " query)
          (is (= 2 (count (search-results* query))))
          (is (indifferent? scorer query)))))))

(deftest ^:parallel title-scores-respect-accents-test
  (when (#{:mysql :postgres} (mdb/db-type))
    (testing "An accented title that matched only through its description scores no title match"
      (with-index-contents
        [{:model "card", :id 1, :name "Café", :description "cafe"}
         {:model "card", :id 2, :name "Cafe"}]
        (is (= [["card" 2 "Cafe"]
                ["card" 1 "Café"]]
               (search-results :exact "cafe"))))
      (with-index-contents
        [{:model "card", :id 1, :name "Cafés",     :description "cafeteria"}
         {:model "card", :id 2, :name "Cafeteria"}]
        (is (= [["card" 2 "Cafeteria"]
                ["card" 1 "Cafés"]]
               (search-results :prefix "cafe")))))
    (testing "The same holds for a table's display name"
      (with-index-contents
        [{:model "table", :id 1, :name "t1", :display_name "Café", :description "cafe"}
         {:model "table", :id 2, :name "t2", :display_name "Cafe"}]
        (is (= [["table" 2 "t2"]
                ["table" 1 "t1"]]
               (search-results :exact "cafe"))))
      (with-index-contents
        [{:model "table", :id 1, :name "t1", :display_name "Cafés",     :description "cafeteria"}
         {:model "table", :id 2, :name "t2", :display_name "Cafeteria"}]
        (is (= [["table" 2 "t2"]
                ["table" 1 "t1"]]
               (search-results :prefix "cafe")))))))

(deftest ^:parallel prefix-test
  (with-index-contents
    [{:model "card" :id 1 :name "this is a prefix of something longer"}
     {:model "card" :id 2 :name "a prefix this is not, unfortunately"}]
    (testing "We can boost exact prefix matches"
      (is (= [["card" 1 "this is a prefix of something longer"]
              ["card" 2 "a prefix this is not, unfortunately"]]
             (search-results :prefix "this is a prefix"))))))

(deftest ^:parallel prefix-normalization-test
  (with-index-contents
    ;; The whitespace run sits inside the matched prefix ("Sales,   Revenue"), so the LIKE only matches
    ;; "sales revenue%" once commas are dropped and the run is collapsed -- a stray double space would miss.
    [{:model "card" :id 1 :name "Sales,   Revenue Quarterly"}
     {:model "card" :id 2 :name "Revenue and Sales"}]
    (testing "Prefix matching ignores commas and collapses whitespace runs"
      (is (= [["card" 1 "Sales,   Revenue Quarterly"]
              ["card" 2 "Revenue and Sales"]]
             (search-results :prefix "sales revenue"))))))

(deftest ^:parallel model-test
  (with-index-contents
    [{:model "dataset" :id 1 :name "card ancient"}
     {:model "card"    :id 2 :name "card recent"}
     {:model "metric"  :id 3 :name "card old"}]
    (testing "There is a preferred ordering in which different models are returned"
      (is (= [["metric"  3 "card old"]
              ["card"    2 "card recent"]
              ["dataset" 1 "card ancient"]]
             (search-results :model "card"))))
    (testing "We can override this order with weights"
      (is (= [["dataset" 1 "card ancient"]
              ["metric"  3 "card old"]
              ["card"    2 "card recent"]]
             (with-weights {:model 1.0 :model/dataset 1.0}
               (search-results* "card")))))))

(deftest ^:parallel recency-test
  (let [right-now   (Instant/now)
        long-ago    (.minus right-now 1 ChronoUnit/DAYS)
        forever-ago (.minus right-now 10 ChronoUnit/DAYS)]
    (with-index-contents
      [{:model "card" :id 1 :name "card ancient" :last_viewed_at forever-ago}
       {:model "card" :id 2 :name "card recent" :last_viewed_at right-now}
       {:model "card" :id 3 :name "card old" :last_viewed_at long-ago}]
      (testing "More recently viewed results are preferred"
        (is (= [["card" 2 "card recent"]
                ["card" 3 "card old"]
                ["card" 1 "card ancient"]]
               (search-results :recency "card")))))))

(deftest ^:parallel view-count-test
  (testing "the more view count the better"
    (with-index-contents
      [{:model "card" :id 1 :name "card well known" :view_count 10}
       {:model "card" :id 2 :name "card famous"     :view_count 100}
       {:model "card" :id 3 :name "card popular"    :view_count 50}]
      (is (= [["card" 2 "card famous"]
              ["card" 3 "card popular"]
              ["card" 1 "card well known"]]
             (search-results :view-count "card"))))))

(deftest ^:parallel view-count-test-2
  (testing "don't error on fresh instances with no view count"
    (with-index-contents
      [{:model "card"      :id 1 :name "view card"      :view_count 0}
       {:model "dashboard" :id 2 :name "view dashboard" :view_count 0}
       {:model "dataset"   :id 3 :name "view dataset"   :view_count 0}]
      ;; fix some test flakes where dataset 3 exists and has some sort of recent views
      (let [search-ctx {:search-engine "appdb"
                        :weights       {:user-recency 0}}]
        (with-weights (search.config/weights search-ctx)
          (is (=? [{:model "dashboard", :id 2, :name "view dashboard"}
                   {:model "card", :id 1, :name "view card"}
                   {:model "dataset", :id 3, :name "view dataset"}]
                  (search-results** "view" {}))))))))

(deftest view-count-edge-case-test
  (testing "view count max out at p99, outlier is not preferred"
    (when (search/supports-index?)
      (search.tu/with-temp-index-table
        (mt/with-model-cleanup [:model/Card]
          (let [search-term     "view-count-edge-case"
                card-with-view  #(merge (mt/with-temp-defaults :model/Card)
                                        {:name       search-term
                                         :view_count %})
                ;; Keep the outlier below H2's approximate percentile ceiling.
                outlier-card-id (t2/insert-returning-pk! :model/Card (card-with-view 88 #_100000))
                _               (t2/insert! :model/Card (concat (repeatedly 20 #(card-with-view 0))
                                                                (for [i (range 1 81)]
                                                                  (card-with-view i))))
                _               (search.ingestion/update!
                                 (#'search.ingestion/query->documents
                                  (#'search.ingestion/spec-index-reducible "card" [:= :this.name search-term]))
                                 [])
                results         (search-results** search-term {})
                view-score      (fn [result]
                                  (some (fn [{scorer-name :name, :keys [score]}]
                                          (when (= scorer-name :view-count) score))
                                        (:all-scores result)))
                outlier-score   (some #(when (= outlier-card-id (:id %)) (view-score %)) results)]
            (is (== 1 outlier-score))
            (testing "the outlier ties with other cards at the percentile ceiling"
              (is (<= 2 (count (filter #(== 1 (view-score %)) results)))))))))))

(deftest ^:parallel dashboard-count-test
  (testing "cards used in dashboard have higher rank"
    (with-index-contents
      [{:model "card" :id 1 :name "card no used" :dashboardcard_count 2}
       {:model "card" :id 2 :name "card used" :dashboardcard_count 3}]
      (is (= [["card" 2 "card used"]
              ["card" 1 "card no used"]]
             (search-results :dashboard "card"))))))

(deftest ^:parallel dashboard-count-test-2
  (testing "it has a ceiling, more than the ceiling is considered to be equal"
    (with-index-contents
      [{:model "card" :id 1 :name "card popular" :dashboardcard_count 200}
       {:model "card" :id 2 :name "card" :dashboardcard_count 201}]
      (is (indifferent? :dashboard "card")))))

;; ---- personalized rankers ---
;; These require some related appdb content

(deftest bookmark-test
  ;; Create the temporary index table before `with-temp` opens its transaction. On H2 and MySQL, DDL on the
  ;; ambient connection would implicitly commit that transaction, preventing rollback and leaking rows into later
  ;; tests. The nested index-table scope below reuses this table.
  (search.tu/with-temp-index-table
    (let [crowberto (mt/user->id :crowberto)
          rasta     (mt/user->id :rasta)]
      (doseq [[search-model  model             bookmark-model             fk]
              [["card"        :model/Card        :model/CardBookmark        :card_id]
               ["dashboard"   :model/Dashboard   :model/DashboardBookmark   :dashboard_id]
               ["collection"  :model/Collection  :model/CollectionBookmark  :collection_id]
               ["document"    :model/Document    :model/DocumentBookmark    :document_id]
               ["exploration" :model/Exploration :model/ExplorationBookmark :exploration_id]]]
        (testing (str "a bookmarked " search-model " ranks higher")
          (mt/with-temp [model {id-1 :id} {}
                         model {id-2 :id} {}]
            (with-index-contents
              [{:model search-model :id id-1 :name (str search-model " normal")}
               {:model search-model :id id-2 :name (str search-model " crowberto loved")}]
              (mt/with-temp [bookmark-model _ {fk id-2, :user_id crowberto}
                             bookmark-model _ {fk id-1, :user_id rasta}]
                (is (= [[search-model id-2 (str search-model " crowberto loved")]
                        [search-model id-1 (str search-model " normal")]]
                       (search-results :bookmarked search-model {:current-user-id crowberto})))
                (testing "and reports which one the user bookmarked"
                  (is (= {id-1 false, id-2 true}
                         (into {} (map (juxt :id :bookmark))
                               (search-results** search-model {:current-user-id crowberto})))))))))))))

(deftest user-recency-test
  ;; Create the temporary index table before `with-temp` opens its transaction. On H2 and MySQL, DDL on the
  ;; ambient connection would implicitly commit that transaction, preventing rollback and leaking rows into later
  ;; tests. The nested index-table scope below reuses this table.
  (search.tu/with-temp-index-table
    (let [user-id     (mt/user->id :crowberto)
          right-now   (Instant/now)
          long-ago    (.minus right-now 10 ChronoUnit/DAYS)
          forever-ago (.minus right-now 30 ChronoUnit/DAYS)
          recent-view (fn [model-id timestamp]
                        {:model     "card"
                         :model_id  model-id
                         :user_id   user-id
                         :timestamp timestamp})]
      (mt/with-temp [:model/Card        {c1 :id} {}
                     :model/Card        {c2 :id} {}
                     :model/Card        {c3 :id} {}
                     :model/Card        {c4 :id} {}
                     :model/RecentViews _ (recent-view c1 forever-ago)
                     :model/RecentViews _ (recent-view c2 right-now)
                     :model/RecentViews _ (recent-view c2 forever-ago)
                     :model/RecentViews _ (recent-view c4 forever-ago)
                     :model/RecentViews _ (recent-view c4 long-ago)]
        (with-index-contents
          [{:model "card"    :id c1 :name "card ancient"}
           {:model "metric"  :id c2 :name "card recent"}
           {:model "dataset" :id c3 :name "card unseen"}
           {:model "dataset" :id c4 :name "card old"}]
          (testing "We prefer results more recently viewed by the current user"
            (is (= [["metric"  c2 "card recent"]
                    ["dataset" c4 "card old"]
                    ["card"    c1 "card ancient"]
                    ["dataset" c3 "card unseen"]]
                   (search-results :user-recency "card" {:current-user-id user-id})))))))))

(deftest mine-test
  (let [crowberto (mt/user->id :crowberto)
        rasta     (mt/user->id :rasta)]
    (with-index-contents [{:model "card" :id 1 :name "crow's fly card" :creator_id crowberto}
                          {:model "card" :id 2 :name "this card is aerie mon" :creator_id rasta}]
      (is (= [["card" 1 "crow's fly card"]
              ["card" 2 "this card is aerie mon"]]
             (search-results :mine "card" {:current-user-id crowberto})))
      (is (= [["card" 2 "this card is aerie mon"]
              ["card" 1 "crow's fly card"]]
             (search-results :mine "card" {:current-user-id rasta}))))))

(deftest library-test
  ;; Create the temporary index table before `with-temp` opens its transaction. On H2 and MySQL, DDL on the
  ;; ambient connection would implicitly commit that transaction, preventing rollback and leaking rows into later
  ;; tests. The nested index-table scope below reuses this table.
  (search.tu/with-temp-index-table
    (testing "Library-collection cards rank above non-library cards"
      ;; Use real Collections so the app DB index's `:root-collection-type` function attribute can resolve the
      ;; top-level ancestor's `:type` from each row's materialized `:collection_location` path.
      (mt/with-temp [:model/Collection lib       {:name "lib top"        :type "library"        :location "/"}
                     :model/Collection lib-data  {:name "lib data"       :type "library-data"   :location "/"}
                     :model/Collection lib-met   {:name "lib metrics"    :type "library-metrics" :location "/"}
                     :model/Collection sub       {:name "sub of lib"     :type "library-data" :location (format "/%d/" (:id lib))}
                     :model/Collection sub-sub   {:name "sub of sub"     :location (format "/%d/%d/" (:id lib) (:id sub))}
                     :model/Collection other     {:name "non-library"    :location "/"}]
        (with-index-contents
          [{:model "card" :id 1 :name "plain card"                    :collection_id (:id other)    :collection_location (:location other)}
           {:model "card" :id 2 :name "lib-tree card library"         :collection_id (:id lib)      :collection_location (:location lib)      :collection_type "library"}
           {:model "card" :id 3 :name "lib-tree card library-data"    :collection_id (:id lib-data) :collection_location (:location lib-data) :collection_type "library-data"}
           {:model "card" :id 4 :name "lib-tree card library-metrics" :collection_id (:id lib-met)  :collection_location (:location lib-met)  :collection_type "library-metrics"}
           {:model "card" :id 5 :name "lib-tree card sub"             :collection_id (:id sub)      :collection_location (:location sub)}
           {:model "card" :id 6 :name "lib-tree card sub-sub"         :collection_id (:id sub-sub)  :collection_location (:location sub-sub)}
           {:model "card" :id 7 :name "trashed card" :collection_type "trash"}]
          (let [in-library? (fn [[_ _ nm]] (str/includes? nm "lib-tree"))]
            (testing "with positive library tier, items inside library trees come first"
              (is (= [true true true true true false false]
                     (map in-library? (with-weights {:official-collection 1 :official-collection/library 1}
                                        (search-results* "card"))))))
            (testing "with negative library tier, library items come last"
              (is (= [false false true true true true true]
                     (map in-library? (with-weights {:official-collection 1 :official-collection/library -1}
                                        (search-results* "card"))))))))))))

(defn- table-measure-definition
  "A full query on `table-id` with a count aggregation."
  [table-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/aggregate (lib/count)))))

(defn- table-definition
  "A full query on `table-id` with an always-true filter."
  [table-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (-> (lib/query mp (lib.metadata/table mp table-id))
        (lib/filter (lib/= 1 1)))))

(deftest measure-segment-library-test
  ;; Index table first, before `with-temp` opens its transaction; see [[library-test]].
  (search.tu/with-temp-index-table
    (testing "measures and segments on a published Library table inherit its library boost and curated status"
      (collections.tu/with-library [{data :data}]
        (mt/with-model-cleanup [:model/Segment :model/Measure :model/Table]
          (let [[lib-tbl plain-tbl] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "lib_tbl")
                                                           (assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "plain_tbl")])
                _                   (table-user-settings/create-table-user-settings! [{:table_id (:id lib-tbl) :is_published true :collection_id (:id data)}])
                _                   (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name "foo measure lib" :definition (table-measure-definition (:id lib-tbl)))
                                                               (assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name "foo measure plain" :definition (table-measure-definition (:id plain-tbl)))])
                _                   (segment/create-segments! [(assoc (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id) :name "foo segment lib" :definition (table-definition (:id lib-tbl)))
                                                               (assoc (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id) :name "foo segment plain" :definition (table-definition (:id plain-tbl)))])
                results (search-results** "foo" {:context :metabot :models #{"measure" "segment"}})]
            (is (=? [{:name #".* lib",   :curated true}
                     {:name #".* lib",   :curated true}
                     {:name #".* plain", :curated false}
                     {:name #".* plain", :curated false}]
                    results))
            (testing "the ingestion-only table collection columns stay out of the response"
              (is (not-any? #(contains? % :table_collection_id) results)))
            (testing "the curated filter keeps the library ones"
              (is (= [true true]
                     (map #(str/ends-with? (:name %) " lib")
                          (search-results** "foo" {:context :metabot
                                                   :models  #{"measure" "segment"}
                                                   :filters {:curated true}})))))))))))

(deftest measure-segment-library-user-settings-test
  ;; Index table first, before `with-temp` opens its transaction; see [[library-test]].
  (search.tu/with-temp-index-table
    (testing "measures and segments follow a table published and unpublished through its user settings"
      (collections.tu/with-library [{data :data}]
        (mt/with-model-cleanup [:model/Segment :model/Measure :model/Table]
          (let [[{table-id :id :as table}] (table/create-tables! [(assoc (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) :name "tbl")])
                _       (measure/create-measures! [(assoc (dissoc (mt/with-temp-defaults :model/Measure) :created_at :updated_at :entity_id) :name "foo measure" :definition (table-measure-definition table-id))])
                _       (segment/create-segments! [(assoc (dissoc (mt/with-temp-defaults :model/Segment) :created_at :updated_at :entity_id) :name "foo segment" :definition (table-definition table-id))])
                curated #(mapv :curated (search-results** "foo" {:context :metabot :models #{"measure" "segment"}}))]
            (is (= [[false false] [true true] [false false]]
                   [(curated)
                    (do (table-user-settings/upsert-table-user-settings!
                         table {:is_published true :collection_id (:id data)})
                        (curated))
                    (do (table-user-settings/upsert-table-user-settings!
                         table {:is_published false :collection_id nil})
                        (curated))]))))))))

(deftest ^:parallel data-layer-test
  (testing ":data-layer scorer reads the active per-tier weight via :data-layer/* params"
    (with-index-contents
      [{:model "table" :id 1 :name "table no layer"}
       {:model "table" :id 2 :name "table final"    :data_layer "final"}
       {:model "table" :id 3 :name "table internal" :data_layer "internal"}
       {:model "table" :id 4 :name "table hidden"   :data_layer "hidden"}]
      (testing "final tables lead when only :data-layer/final is positive"
        (is (= 2 (-> (with-weights {:data-layer 1 :data-layer/final 1}
                       (search-results* "table"))
                     first second))))
      (testing "internal tables lead when only :data-layer/internal is positive"
        (is (= 3 (-> (with-weights {:data-layer 1 :data-layer/internal 1}
                       (search-results* "table"))
                     first second))))
      (testing "hidden tables lead when only :data-layer/hidden is positive"
        (is (= 4 (-> (with-weights {:data-layer 1 :data-layer/hidden 1}
                       (search-results* "table"))
                     first second))))))
  (testing "tier ordering: final > internal > hidden under :metabot magnitudes"
    (with-index-contents
      [{:model "table" :id 1 :name "foo table final"    :data_layer "final"}
       {:model "table" :id 2 :name "foo table internal" :data_layer "internal"}
       {:model "table" :id 3 :name "foo table hidden"   :data_layer "hidden"}]
      (is (= [1 2 3]
             (->> (with-weights {:data-layer          33
                                 :data-layer/final    1
                                 :data-layer/internal 0.3
                                 :data-layer/hidden   0.03}
                    (search-results* "foo table"))
                  (map second)))))))

(deftest metabot-recency-weights-test
  (testing "with Metabot weights, recency does not lift a result into a higher tier"
    (let [user-id  (mt/user->id :crowberto)
          now      (Instant/now)
          long-ago (.minus now 365 ChronoUnit/DAYS)
          viewed   (fn [model model-id] {:model model :model_id model-id :user_id user-id :timestamp now})
          ranked   (fn [search-string]
                     (map second (search-results* search-string :context :metabot :current-user-id user-id)))]
      ;; Create each index table outside `with-temp`'s transaction; see [[user-recency-test]].
      (testing "a recent model stays below a stale question and metric"
        (search.tu/with-temp-index-table
          (mt/with-temp [:model/Card        {model-id :id} {}
                         :model/Card        {question-id :id} {}
                         :model/Card        {metric-id :id} {}
                         :model/RecentViews _ (viewed "card" model-id)]
            (with-index-contents
              [{:model "dataset" :id model-id    :name "foo model"    :last_viewed_at now}
               {:model "card"    :id question-id :name "foo question" :last_viewed_at long-ago}
               {:model "metric"  :id metric-id   :name "foo metric"   :last_viewed_at long-ago}]
              (is (= [metric-id question-id model-id] (ranked "foo")))))))
      (testing "a recent final-layer table stays below a stale metric"
        (search.tu/with-temp-index-table
          (mt/with-temp [:model/Table       {table-id :id} {}
                         :model/Card        {metric-id :id} {}
                         :model/RecentViews _ (viewed "table" table-id)]
            (with-index-contents
              [{:model "table"  :id table-id  :name "foo table"  :last_viewed_at now :data_layer "final"}
               {:model "metric" :id metric-id :name "foo metric" :last_viewed_at long-ago}]
              (is (= [metric-id table-id] (ranked "foo")))))))
      (testing "a recent model stays below a stale table without a data layer"
        (search.tu/with-temp-index-table
          (mt/with-temp [:model/Card        {model-id :id} {}
                         :model/Table       {table-id :id} {}
                         :model/RecentViews _ (viewed "card" model-id)]
            (with-index-contents
              [{:model "dataset" :id model-id :name "foo model" :last_viewed_at now}
               {:model "table"   :id table-id :name "foo table" :last_viewed_at long-ago}]
              (is (= [table-id model-id] (ranked "foo"))))))))))

(deftest ^:parallel metabot-model-weights-test
  (testing "with Metabot weights, a metric outranks a final-layer table"
    (with-index-contents
      [{:model "table"  :id 1 :name "foo table"  :data_layer "final"}
       {:model "metric" :id 2 :name "foo metric"}]
      (is (= [2 1] (map second (search-results* "foo" :context :metabot))))))
  (testing "with Metabot weights, a metric outranks a heavily viewed final-layer table"
    (with-index-contents
      [{:model "table"  :id 1 :name "foo table"  :data_layer "final" :view_count 1000}
       {:model "metric" :id 2 :name "foo metric" :view_count 0}]
      (is (= [2 1] (map second (search-results* "foo" :context :metabot))))))
  (testing "with Metabot weights, a table outranks a model even without a data-layer score"
    (with-index-contents
      [{:model "dataset" :id 1 :name "foo model"}
       {:model "table"   :id 2 :name "foo table"}]
      (is (= [2 1] (map second (search-results* "foo" :context :metabot))))))
  (testing "with Metabot weights, measures and segments rank with metrics, above questions and models"
    (with-index-contents
      [{:model "dataset" :id 1 :name "foo model"}
       {:model "card"    :id 2 :name "foo question"}
       {:model "measure" :id 3 :name "foo measure"}
       {:model "segment" :id 4 :name "foo segment"}]
      (let [[semantic-layer others] (split-at 2 (map second (search-results* "foo" :context :metabot)))]
        (is (= [#{3 4} [2 1]]
               [(set semantic-layer) others])))))
  (testing "with Metabot weights, collections and actions stay below questions"
    (with-index-contents
      [{:model "collection" :id 1 :name "foo collection"}
       {:model "action"     :id 2 :name "foo action"}
       {:model "card"       :id 3 :name "foo question"}]
      (is (= 3 (second (first (search-results* "foo" :context :metabot))))))))

(deftest ^:parallel metabot-relevance-crosses-tier-test
  (with-index-contents
    [{:model "table"  :id 1 :name "foo orders" :data_layer "final"}
     {:model "metric" :id 2 :name "bar metric" :description "mentions foo"}]
    (case (mdb/db-type)
      (:postgres :mysql)
      (testing "with Metabot weights, a final-layer table whose name matches outranks a metric that only mentions the term"
        (is (= [1 2] (map second (search-results* "foo" :context :metabot)))))
      :h2
      ;; TODO text ranking (probably in-memory
      nil)))

(deftest metabot-library-weight-test
  (testing "with Metabot weights, library membership outranks type weights"
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/Collection lib {:name "lib" :type "library" :location "/"}]
        (with-index-contents
          [{:model "metric"  :id 1 :name "foo metric"}
           {:model               "dataset"
            :id                  2
            :name                "foo model"
            :collection_id       (:id lib)
            :collection_location (:location lib)
            :collection_type     "library"}]
          (is (= [2 1] (map second (search-results* "foo" :context :metabot)))))))))

(deftest metabot-exact-match-test
  (testing "with Metabot weights, an exact name match outranks a library metric that only contains the term"
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/Collection lib {:name "lib" :type "library" :location "/"}]
        (with-index-contents
          [{:model "dataset" :id 1 :name "foo"}
           {:model               "metric"
            :id                  2
            :name                "foo metric"
            :collection_id       (:id lib)
            :collection_location (:location lib)
            :collection_type     "library"}]
          (is (= [1 2] (map second (search-results* "foo" :context :metabot)))))))))

(deftest ^:parallel user-recency-query-shape-test
  (let [ctx    {:current-user-id (mt/user->id :crowberto)}
        query  (scoring/with-scores ctx (scoring/scorers ctx {})
                 {:select [:search_index.model_id]
                  :from   [[:search_index_test :search_index]]})
        sql    (first (mdb/compile query))]
    (testing "The user's recent views are grouped once, rather than queried for each candidate and score"
      (is (= 1 (count (re-seq #"(?i)FROM [\"`]?recent_views[\"`]?" sql))))
      (is (re-find #"(?i)GROUP BY" sql))))
  (testing "Queries that need no scoring do not read recent views"
    (let [ctx {:current-user-id (mt/user->id :crowberto), :limit-int 0}
          sql (first (mdb/compile (scoring/with-scores ctx (scoring/scorers ctx {})
                                    {:from [[:search_index_test :search_index]]})))]
      (is (not (re-find #"recent_views" sql))))))

(deftest grouped-user-recency-score-equivalence-test
  ;; Create the index outside the test data transaction. DDL can commit that transaction on H2 and MySQL.
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/User {user-id :id} {}, :model/User {other-id :id} {}]
      (let [now         (t/offset-date-time)
            older       (t/minus now (t/days 12))
            newer       (t/minus now (t/days 3))
            view        (fn [user-id model-id model timestamp context]
                          {:user_id   user-id
                           :model_id  model-id
                           :model     model
                           :timestamp timestamp
                           :context   context})
            entities    [{:model "card", :id 101, :name "ibis card"}
                         {:model "dataset", :id 101, :name "ibis model"}
                         {:model "metric", :id 101, :name "ibis metric"}
                         {:model "dashboard", :id 101, :name "ibis dashboard"}
                         {:model "collection", :id 101, :name "ibis collection"}
                         {:model "table", :id 101, :name "ibis table"}
                         {:model "card", :id 102, :name "unseen ibis"}
                         {:model "transform", :id 101, :name "ibis transform"}
                         {:model "transform", :id 102, :name "unseen ibis transform"}]]
        (mt/with-temp [:model/RecentViews _ (view user-id 101 "card" older :view)
                       :model/RecentViews _ (view user-id 101 "card" newer :selection)
                       :model/RecentViews _ (view user-id 101 "dataset" now :view)
                       :model/RecentViews _ (view user-id 101 "metric" now :view)
                       :model/RecentViews _ (view user-id 101 "dashboard" older :view)
                       :model/RecentViews _ (view other-id 101 "table" now :view)
                       :model/RecentViews _ (view other-id 102 "card" now :view)
                       :model/RecentViews _ (view user-id 101 "transform" now :view)]
          (with-index-contents entities
            (doseq [current-user-id [user-id other-id nil]]
              (let [ctx       {:current-user-id current-user-id, :weights {:user-recency 1}}
                    expected  (search.scoring/inverse-duration (search.scoring/user-recency-expr ctx)
                                                               [:now] search.config/stale-time-in-days)
                    actual    (:user-recency (scoring/scorers ctx {}))
                    query     (-> (scoring/with-scores ctx {:user-recency actual}
                                    {:select [:search_index.model :search_index.model_id]
                                     :from   [[(search.index/active-table) :search_index]]
                                     :where  [:in :search_index.name (mapv :name entities)]})
                                  (update :select conj [expected :expected_score]))
                    rows      (t2/query query)]
                (is (= (count entities) (count rows)) "a view in each context must not duplicate a candidate")
                (doseq [{:keys [model model_id expected_score total_score]} rows]
                  (is (= expected_score total_score) (str current-user-id " " model " " model_id)))
                (when (= current-user-id user-id)
                  (is (= #{["collection" "101"] ["table" "101"] ["card" "102"]}
                         (into #{} (comp (filter #(zero? (:total_score %))) (map (juxt :model :model_id))) rows))))))))))))

(deftest candidate-window-test
  (with-index-contents
    (map-indexed (fn [i id]
                   {:model         "card"
                    :id            id
                    :name          "ibis cap"
                    :collection_id nil
                    :archived      false
                    :view_count    (- 40 (* i 10))})
                 [2 9 10 12 15])
    (t2/with-connection [_conn]
      (with-weights {:view-count 1}
        (binding [search.config/*db-max-results* 3]
          (let [ctx (search.impl/search-context {:current-user-id       (mt/user->id :crowberto)
                                                 :is-superuser?         true
                                                 :is-impersonated-user? false
                                                 :is-sandboxed-user?    false
                                                 :is-routed-user?       false
                                                 :models               #{"card"}
                                                 :search-engine        "appdb"
                                                 :search-string        "ibis cap"
                                                 :limit-int            1
                                                 :offset-int           1})]
            (testing "The query returns the candidate window and one row past it, independent of the requested page"
              (is (= [2 9 10 12] (mapv :id (search.engine/results ctx)))))
            (testing "The database query itself applies the cap, plus the row that shows the cap cut the result"
              (is (= 4 (count (search.db/scored-search-rows (search.index/active-table) ctx "ibis cap"
                                                            (scoring/scorers ctx {})
                                                            (collections.curation/official-signals) nil)))))
            (testing "The cap does not affect a later query on the same connection"
              (is (= 5 (count (t2/query {:select [:model_id]
                                         :from   [(search.index/active-table)]
                                         :where  [:= :model "card"]})))))
            (testing "The page is taken from the capped candidates, and the total is the cap"
              (let [response (search.impl/search ctx)]
                (is (= 3 (:total response)))
                (is (true? (:total_capped response)))
                (is (= [9] (mapv :id (:data response))))))
            (testing "A zero-sized page still reports the capped total"
              (let [response (search.impl/search (assoc ctx :limit-int 0))]
                (is (= 3 (:total response)))
                (is (empty? (:data response)))))
            (testing "A candidate cap of zero returns no rows"
              (binding [search.config/*db-max-results* 0]
                (is (empty? (search.engine/results ctx)))
                (is (empty? (search.db/scored-search-rows (search.index/active-table) ctx "ibis cap"
                                                          (scoring/scorers ctx {})
                                                          (collections.curation/official-signals) nil)))))))))))

(deftest archived-candidate-window-requires-write-permission-test
  (search.tu/with-temp-index-table
    (mt/with-temp [:model/Collection {read-id :id} {}
                   :model/Collection {write-id :id} {}
                   :model/Card _ {:name          "ibis archived cap"
                                  :archived      true
                                  :collection_id read-id
                                  :view_count    30}
                   :model/Card {allowed-id :id} {:name          "ibis archived cap"
                                                 :archived      true
                                                 :collection_id write-id
                                                 :view_count    20}
                   :model/Card {next-allowed-id :id} {:name          "ibis archived cap"
                                                      :archived      true
                                                      :collection_id write-id
                                                      :view_count    10}]
      (perms/grant-collection-read-permissions! (perms/all-users-group) read-id)
      (perms/grant-collection-readwrite-permissions! (perms/all-users-group) write-id)
      (search.engine/reindex! :search.engine/appdb {:in-place? true})
      (mt/with-current-user (mt/user->id :rasta)
        (with-weights {:view-count 1}
          (binding [search.config/*db-max-results* 2]
            (let [ctx (search.impl/search-context {:current-user-id       (mt/user->id :rasta)
                                                   :is-superuser?         false
                                                   :is-impersonated-user? false
                                                   :is-sandboxed-user?    false
                                                   :is-routed-user?       false
                                                   :models               #{"card"}
                                                   :search-engine        "appdb"
                                                   :search-string        "ibis archived cap"
                                                   :archived?            true
                                                   :limit-int            1})]
              (testing "An archived card in a read-only collection does not consume a candidate slot"
                (is (= [allowed-id next-allowed-id] (mapv :id (search.engine/results ctx)))))
              (testing "The total counts writable candidates and the page starts at the highest-ranked one"
                (let [response (search.impl/search ctx)]
                  (is (= 2 (:total response)))
                  (is (= [allowed-id] (mapv :id (:data response)))))))))))))

(deftest ^:parallel bookmark-membership-query-test
  (doseq [ctx [{:current-user-id 1, :models #{"card"}}
               {:current-user-id 1, :limit-int 0}]]
    (let [qry (scoring/with-scores ctx (scoring/base-scorers ctx {}) {:select [:legacy_input]})]
      (is (not-any? #(str/includes? (pr-str %) "_bookmark") (:left-join qry))))))

(deftest ^:parallel bookmark-subqueries-follow-requested-models-test
  (let [bookmark-score (fn [models]
                         (:bookmarked (scoring/base-scorers {:current-user-id 1, :models models} {})))]
    (testing "A card search reads only the card bookmark table"
      (let [score (bookmark-score #{"card"})]
        (is (= [[(t2/table-name :model/CardBookmark)]]
               (into [] (keep :from) (tree-seq coll? seq score))))))
    (testing "A collection search reads only the collection bookmark table"
      (let [score (bookmark-score #{"collection"})]
        (is (= [[(t2/table-name :model/CollectionBookmark)]]
               (into [] (keep :from) (tree-seq coll? seq score))))))
    (testing "A document search reads only the document bookmark table"
      (let [score (bookmark-score #{"document"})]
        (is (= [[(t2/table-name :model/DocumentBookmark)]]
               (into [] (keep :from) (tree-seq coll? seq score))))))
    (testing "Tables have no bookmark score or bookmark lookup"
      (is (= [:inline 0] (bookmark-score #{"table"}))))))

(deftest ^:parallel score-contribution-test
  (is (= [{:name         :text
           :score        2
           :weight       5
           :contribution 10}]
         (scoring/all-scores {:text 5} [:text] {:text 2}))))

(deftest score-breakdown-on-demand-test
  (with-index-contents (for [id (range 1 4)]
                         {:model         "card"
                          :id            id
                          :name          (str "pageonly " id)
                          :collection_id nil})
    (let [calls      (atom 0)
          all-scores (mt/original-fn #'search.scoring/all-scores)]
      (mt/with-dynamic-fn-redefs [search.engine/active-engines (constantly [:search.engine/appdb])
                                  search.scoring/all-scores    (fn [& args]
                                                                 (swap! calls inc)
                                                                 (apply all-scores args))]
        (let [response (mt/user-http-request :crowberto :get 200 "search"
                                             :search_engine "appdb" :models "card" :q "pageonly" :offset 1 :limit 1)]
          (is (= 3 (:total response)))
          (is (= 1 (count (:data response))))
          (is (seq (:scores (first (:data response)))))
          (is (= 1 @calls)))))))

(deftest count-only-skips-ranking-lookups-test
  (with-index-contents [{:model "card", :id 1, :name "countonlybenchmark one", :collection_id nil}
                        {:model "card", :id 2, :name "countonlybenchmark two", :collection_id nil}]
    (mt/with-current-user (mt/user->id :crowberto)
      (let [ctx (search.impl/search-context {:current-user-id           (mt/user->id :crowberto)
                                             :is-superuser?             true
                                             :is-impersonated-user?     false
                                             :is-sandboxed-user?        false
                                             :is-routed-user?           false
                                             :search-engine             "appdb"
                                             :search-string             "countonlybenchmark"
                                             :models                    #{"card"}
                                             :limit-int                 0})]
        (mt/with-dynamic-fn-redefs [search.db/view-count-percentile-rows
                                    (fn [& _] (throw (ex-info "Unnecessary percentile read" {})))
                                    search.scoring/join-bookmarks
                                    (fn [& _] (throw (ex-info "Unnecessary bookmark join" {})))]
          (is (=? {:data [], :total 2, :limit 0} (search.impl/search ctx))))))))

(deftest bookmark-membership-models-test
  (search.tu/with-temp-index-table
    (let [user-id (mt/user->id :crowberto)]
      (mt/with-temp [:model/Card {mine :id} {}
                     :model/Card {other :id} {}
                     :model/CardBookmark _ {:card_id mine, :user_id user-id}
                     :model/CardBookmark _ {:card_id other, :user_id (mt/user->id :rasta)}]
        (with-index-contents
          (for [model ["card" "metric" "dataset"]
                [card-id title] [[mine "membership mine"] [other "membership other"]]]
            {:model model, :id card-id, :name title})
          (doseq [models [#{"card"} #{"metric"} #{"dataset"} #{"card" "metric" "dataset"}]]
            (let [results (search-results** "membership" {:current-user-id user-id, :models models})]
              (is (= (* 2 (count models)) (count results)))
              (doseq [result results]
                (is (= (= mine (:id result)) (:bookmark result)))
                (is (= (if (= mine (:id result)) 1 0)
                       (some (fn [{:keys [name score]}] (when (= name :bookmarked) score))
                             (:all-scores result))))))))))))

(defn- check-known-item-order
  "Check retrieval separately so a missing candidate is distinguishable from a ranking change."
  [query ctx expected]
  (let [actual (mapv second (search-results* query ctx))]
    (is (= (set expected) (set actual)))
    (is (= expected actual))))

(deftest known-title-prefix-test
  (with-index-contents
    ;; Ties go to the lowest ID, so the expected title has the higher one.
    [{:model "card" :id 1 :name "Annual Revenue Regional"}
     {:model "card" :id 2 :name "Revenue, Regional"}]
    (doseq [query ["revenue" "revenue reg" "revenue regional"]]
      (testing query
        (check-known-item-order query {:weights {:prefix 10}} [2 1])))))

(deftest known-table-display-name-test
  (with-index-contents
    ;; A display name must not outrank an equal physical name. If their scores tie, the lowest ID comes first.
    [{:model "table" :id 1 :name "visitor events" :display_name "Customers"}
     {:model "table" :id 2 :name "activity" :display_name "Visitor Events"}]
    (check-known-item-order "visitor events" {} [1 2])
    (check-known-item-order "activity" {} [2])))

(deftest known-duplicate-title-test
  (search.tu/with-temp-index-table
    (let [user-id (mt/user->id :crowberto)
          ctx     {:current-user-id user-id}]
      (mt/with-temp [:model/Card         {recent :id} {}
                     :model/Card         {saved :id}  {}
                     :model/RecentViews  _ {:model "card" :model_id recent :user_id user-id :timestamp (Instant/now)}
                     :model/CardBookmark _ {:card_id saved :user_id user-id}]
        (with-index-contents
          [{:model "card" :id recent :name "Renewal Forecast"}
           {:model "card" :id saved :name "Renewal Forecast"}]
          (check-known-item-order "renewal forecast" ctx [recent saved])
          (check-known-item-order "renewal forecast" (assoc ctx :weights {:bookmarked 8}) [saved recent]))))))

(deftest known-title-versus-curation-test
  (when config/ee-available?
    (mt/with-premium-features #{:content-verification}
      (search.tu/with-temp-index-table
        (mt/with-temp [:model/Collection lib {:name "Library" :type "library" :location "/"}]
          (with-index-contents
            [{:model "card" :id 1 :name "Inventory Forecast"}
             {:model "card" :id 2 :name "Inventory Forecast Quarterly" :verified true
              :collection_id (:id lib) :collection_location (:location lib) :collection_type "library"}]
            ;; Record the current ordering and a comparison without changing production weights.
            (check-known-item-order "inventory forecast" {:context :data-picker} [2 1])
            (check-known-item-order "inventory forecast" {:context :data-picker :weights {:exact 150}} [1 2])))))))
