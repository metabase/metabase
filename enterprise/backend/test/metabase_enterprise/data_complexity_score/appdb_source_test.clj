(ns metabase-enterprise.data-complexity-score.appdb-source-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-complexity-score.appdb-source :as appdb-source]
   [metabase-enterprise.data-complexity-score.complexity :as complexity]
   [metabase-enterprise.data-complexity-score.db :as data-complexity-score.db]
   [metabase-enterprise.data-complexity-score.schema :as data-complexity-score.schema]
   [metabase.app-db.core :as mdb]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; -------------------------------------------- write --------------------------------------------

(defn- stored-row
  "The `data_complexity_score` row with `fingerprint`, read raw so the model doesn't decode `score_data`."
  [fingerprint]
  (t2/query-one {:select [:fingerprint :source :score_data :created_at]
                 :from   [:data_complexity_score]
                 :where  [:= :fingerprint fingerprint]}))

(deftest ^:synchronized insert-score-row-roundtrips-json-test
  (testing "insert-score-row! writes score_data that reads back as the same JSON, with a database-set created_at"
    ;; The raw INSERT does not trigger the test framework's lazy appdb setup the way a model call does, and the
    ;; `validate-deftest` lint forbids destructive fixtures, so initialize inline.
    (mt/initialize-if-needed! :db)
    (let [fp    (str "appdb-source-test/fp-" (random-uuid))
          score (complexity/score-from-entities [] [] nil {})]
      (is (nil? (appdb-source/insert-score-row! fp "appdb-cli-test" score)))
      (try
        (let [row (stored-row fp)]
          (is (=? {:fingerprint fp, :source "appdb-cli-test", :created_at some?} row))
          (is (= (json/decode (json/encode score) true)
                 (json/decode (:score_data row) true))))
        (finally
          ;; Append-only table, so clean up by hand.
          (t2/delete! :model/DataComplexityScore :fingerprint fp))))))

(deftest ^:synchronized insert-score-row-rejects-a-score-outside-the-schema-test
  (testing "a score the stored schema rejects is not written"
    (mt/initialize-if-needed! :db)
    (let [fp    (str "appdb-source-test/fp-" (random-uuid))
          score (assoc-in (complexity/score-from-entities [] [] nil {}) [:meta :unexpected] true)]
      (is (not (mr/validate ::data-complexity-score.schema/data-complexity-score.score-data score)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stored score schema"
                            (appdb-source/insert-score-row! fp "appdb-cli-test" score)))
      (is (nil? (stored-row fp))))))

(deftest ^:synchronized verify-write-target-shape-test
  (mt/initialize-if-needed! :db)
  (testing "the current schema has the columns insert-score-row! writes"
    (is (nil? (appdb-source/verify-write-target-shape!))))
  (testing "a failed probe becomes a :cli-validation error that names the table"
    (mt/with-dynamic-fn-redefs [data-complexity-score.db/probe-score-columns
                                (fn [] (throw (java.sql.SQLException. "relation does not exist" "42P01")))]
      (let [e (try (appdb-source/verify-write-target-shape!)
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (=? {:cli-validation true} (ex-data e)))
        (is (re-find #"data_complexity_score" (ex-message e)))))))

;;; ---------------------------------------- appdb version ----------------------------------------

(deftest verify-supported-appdb-accepts-each-data-layer-conversion-test
  (testing "an appdb that recorded any of the changesets converting `data_layer` is supported"
    ;; Released 0.59 appdbs recorded the conversion under ids the current changelog no longer has, so a migrated
    ;; test appdb can't reproduce them.
    (doseq [changeset-id ["v58.2026-01-27T13:00:00" "v59.2026-01-27T13:00:00" "v59.2026-03-17T13:00:00"]]
      (testing changeset-id
        (mt/with-dynamic-fn-redefs [mdb/changelog-by-id (fn [_app-db id] (when (= changeset-id id) {:id id}))]
          (is (nil? (appdb-source/verify-supported-appdb!)))))))
  (testing "an appdb with none of them is refused"
    (mt/with-dynamic-fn-redefs [mdb/changelog-by-id (constantly nil)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"older than Metabase 0\.59"
                            (appdb-source/verify-supported-appdb!))))))

;;; -------------------------------------------- reads --------------------------------------------

(defn- catalog-ids [catalogs]
  (update-vals catalogs #(into #{} (map (juxt :kind :id)) %)))

(deftest ^:synchronized reads-match-the-model-reads-test
  (testing "the CLI's raw reads give the same catalogs as the model reads on a current appdb"
    ;; On MySQL and MariaDB this also covers `is_published` arriving as `0`, which is truthy.
    (collections.tu/with-library [{:keys [metrics]}]
      (mt/with-temp [:model/Database {db-id :id}       {:name "CLI Reads DB"}
                     :model/Card     _                 {:database_id db-id, :type :metric, :name "library_metric"
                                                        :collection_id (:id metrics)}
                     :model/Card     _                 {:database_id db-id, :type :model, :name "plain_model"}
                     :model/Table    {published :id}   {:db_id db-id, :active true, :name "published"
                                                        :data_layer :final}
                     :model/TableUserSettings _ {:table_id published, :collection_id (:id metrics), :is_published true}
                     :model/Table    {unpublished :id} {:db_id db-id, :active true, :name "unpublished"}
                     :model/TableUserSettings _ {:table_id unpublished, :is_published false}
                     :model/Table    _                 {:db_id db-id, :active true, :name "ingested"
                                                        :data_authority :ingested}
                     :model/Table    _                 {:db_id db-id, :active true, :name "hidden"
                                                        :data_layer :hidden}]
        ;; An older settings row can retain its collection after unpublishing; the model now rejects that state.
        (t2/query {:update :metabase_table_user_settings
                   :set    {:collection_id (:id metrics)}
                   :where  [:= :table_id unpublished]})
        (doseq [scope [nil {:curated-only? true, :collection-id nil}]]
          (testing (pr-str scope)
            (let [model-catalogs (catalog-ids (#'complexity/enumerate-catalogs scope nil))]
              (is (= model-catalogs
                     (catalog-ids (#'complexity/enumerate-catalogs scope (appdb-source/reads)))))
              (is (= {:published true, :unpublished false}
                     {:published   (contains? (:library model-catalogs) [:table published])
                      :unpublished (contains? (:library model-catalogs) [:table unpublished])})
                  "the fixture exercises the Library's published check"))))))))

(deftest ^:parallel reads-selects-table-query-by-schema-test
  (doseq [{:keys [changesets expected]}
          [{:changesets #{"e7g5ua" "v64.2026-09-11T00:00:06" "ceygl0"}, :expected :publication-settings}
           {:changesets #{"v64.2026-09-11T00:00:06"}, :expected :legacy-settings}
           {:changesets #{"v64.2026-09-11T00:00:06" "ceygl0"}, :expected :table}
           {:changesets #{}, :expected :table}]]
    (testing (pr-str changesets)
      (mt/with-dynamic-fn-redefs [mdb/changelog-by-id
                                  (fn [_app-db changeset-id] (when (changesets changeset-id) {:id changeset-id}))
                                  data-complexity-score.db/raw-universe-tables-with-publication-settings
                                  (fn [_] [{:reader :publication-settings, :is_published 0}])
                                  data-complexity-score.db/raw-universe-tables-with-user-settings
                                  (fn [_] [{:reader :legacy-settings, :is_published 0}])
                                  data-complexity-score.db/raw-universe-tables
                                  (fn [_] [{:reader :table, :is_published 0}])]
        (is (= [{:reader expected, :is_published false}]
               ((:universe-tables-fn (appdb-source/reads)) 1)))))))

(deftest ^:synchronized raw-reads-work-with-pre-worktree-tables-test
  (mt/with-temp-empty-app-db [conn :h2]
    (with-open [statement (.createStatement ^java.sql.Connection conn)]
      (.execute statement (str "CREATE TABLE report_card (id INTEGER, name VARCHAR, type VARCHAR, "
                               "collection_id INTEGER, archived BOOLEAN, database_id INTEGER)"))
      (.execute statement "INSERT INTO report_card VALUES (1, 'Legacy metric', 'metric', NULL, FALSE, 1)")
      (.execute statement "INSERT INTO report_card VALUES (2, 'Archived', 'metric', NULL, TRUE, 1)")
      (.execute statement "INSERT INTO report_card VALUES (3, 'Audit', 'metric', NULL, FALSE, 13)")
      (.execute statement (str "CREATE TABLE metabase_table (id INTEGER, name VARCHAR, collection_id INTEGER, "
                               "is_published BOOLEAN, visibility_type VARCHAR, db_id INTEGER, data_layer VARCHAR, "
                               "data_authority VARCHAR, active BOOLEAN)"))
      (.execute statement (str "INSERT INTO metabase_table VALUES "
                               "(4, 'Legacy table', NULL, FALSE, NULL, 1, 'final', 'unconfigured', TRUE)")))
    (testing "raw Card and Table reads need no columns from the current jar's worktree schema"
      (is (= [{:id 1, :name "Legacy metric", :type "metric", :collection_id nil}]
             (data-complexity-score.db/raw-universe-cards 13)))
      (is (= [4] (mapv :id (data-complexity-score.db/raw-universe-tables 13)))))))
