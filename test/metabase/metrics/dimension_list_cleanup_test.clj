(ns metabase.metrics.dimension-list-cleanup-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.db :as metrics.db]
   [metabase.metrics.dimension-list-cleanup :as dimension-list-cleanup]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.models.interface :as mi]
   [metabase.queries.models.card :as card]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

;;; These tests store the lists that the migration of stored lists wrote for a metric that nobody edited, with
;;; [[metrics.tu/store-unedited-default-list!]] and [[metrics.tu/store-unedited-old-default-list!]], and edit some
;;; of them.

(defn- orders-by-month-query
  "A count of ORDERS by the month of CREATED_AT."
  []
  (let [mp (mt/metadata-provider)]
    (-> (metrics.tu/count-metric-query :orders)
        (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month)))))

(defn- orders-joined-to-products-query
  "A count of ORDERS joined to PRODUCTS under the alias `P`."
  []
  (let [mp (mt/metadata-provider)]
    (-> (metrics.tu/count-metric-query :orders)
        (lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                       [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                               (lib.metadata/field mp (mt/id :products :id)))])
                      (lib/with-join-alias "P")
                      (lib/with-join-fields :all))))))

(defn- dimensions-shown
  "The dimensions that a reader of the metric Card with `card-id` sees, each as its id, name, display name and
  status, in order."
  [card-id]
  (mapv #(select-keys % [:id :name :display-name :status]) (:dimensions (metrics.tu/metric-with-dimensions card-id))))

(defn- updated-long-ago!
  "Give the Card with `card-id` an `updated_at` far in the past, and return that `updated_at` as the app DB holds
  it. A write that counts as an edit moves it to the present."
  [card-id]
  (t2/query-one {:update (t2/table-name :model/Card)
                 :set    {:updated_at #t "2020-02-02T02:02:02Z"}
                 :where  [:= :id card-id]})
  (t2/select-one-fn :updated_at :model/Card :id card-id))

(defn- clean-up-cards!
  "Run the cleanup over the metric Cards with `card-ids` alone, and return its report. The app DB of the tests holds
  the metrics of other tests too, and a test must write no list but those of its own Cards."
  ([card-ids]
   (clean-up-cards! card-ids nil))
  ([card-ids options]
   (metrics.tu/with-dimension-list-cleanup-limited-to card-ids
     (dimension-list-cleanup/clean-up! options))))

(defn- clean-up-batch!
  "Clean up the lists of the metric Cards with `card-ids` as one batch of a run, and return the outcome for each
  list."
  [card-ids]
  (#'dimension-list-cleanup/clean-up-batch! card-ids))

(defn- counted
  "The counts of `run-report` that are not zero."
  [run-report]
  (into {}
        (filter (comp pos? val))
        (select-keys run-report [:lists :default-list :old-default-list :old-default-list-in-use :cleared :kept
                                 :display-names-removed])))

(defn- kept-list [run-report card-id]
  (m/find-first #(= card-id (:card-id %)) (:kept-lists run-report)))

(defn- deadlock
  "What the app DB throws at the victim of a deadlock, by its SQL state and its error code."
  []
  (case (mdb/db-type)
    :postgres (SQLException. "Deadlock detected" "40P01")
    :mysql    (SQLException. "Deadlock detected" "40001" 1213)
    :h2       (SQLException. "Deadlock detected" "40001" 40001)))

(deftest list-that-matches-default-list-is-cleared-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-joined-to-products-query)}]
    (let [stored     (metrics.tu/store-unedited-default-list! card-id)
          shown      (dimensions-shown card-id)
          updated-at (updated-long-ago! card-id)]
      (testing "premise: the converted list holds a column of the join, and a display name for every entry"
        (is (some :join-alias stored))
        (is (not-any? :fk stored))
        (is (every? :display-name stored)))
      (testing "the run reports the list as cleared"
        (is (= {:lists 1, :default-list 1, :cleared 1}
               (counted (clean-up-cards! [card-id])))))
      (testing "the metric stores no list"
        (is (nil? (metrics.tu/curated-dimensions card-id))))
      (testing "the metric shows the same dimensions, in the same order and with the same ids"
        (is (= shown (dimensions-shown card-id))))
      (testing "the write is not an edit of the Card"
        (is (= updated-at (t2/select-one-fn :updated_at :model/Card :id card-id))))
      (testing "a second run finds no list of the metric"
        (is (= {} (counted (clean-up-cards! [card-id]))))))))

(deftest list-that-matches-old-default-list-is-cleared-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored      (metrics.tu/store-unedited-old-default-list! card-id)
          shown       (dimensions-shown card-id)
          own-columns (into #{} (comp (remove :fk) (map :id)) stored)]
      (testing (str "premise: the converted list holds the foreign key columns under the display name of their "
                    "group, and a default")
        (is (some :fk stored))
        (is (every? #(re-find #"^(Product|User) - " (:display-name %)) (filter :fk stored)))
        (is (=? [{:column "CREATED_AT", :default true, :default-temporal-unit :month}]
                (filter :default stored))))
      (testing "the run reports the list as cleared"
        (is (= {:lists 1, :old-default-list 1, :cleared 1}
               (counted (clean-up-cards! [card-id])))))
      (testing "the metric stores no list"
        (is (nil? (metrics.tu/curated-dimensions card-id))))
      (testing "the metric shows the columns of its own table, with the ids they had, and no default dimension"
        (is (= (filterv #(contains? own-columns (:id %)) shown)
               (dimensions-shown card-id)))
        (is (seq (dimensions-shown card-id)))
        (is (not-any? :default (:dimensions (metrics.tu/metric-with-dimensions card-id)))))
      (testing "a second run finds no list of the metric"
        (is (= {} (counted (clean-up-cards! [card-id]))))))))

(deftest edited-list-stays-test
  (mt/with-temp [:model/Card {default-id :id} {:type :metric, :dataset_query (orders-joined-to-products-query)}
                 :model/Card {old-id :id}     {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [edit    (fn [curated-dimensions column]
                    (mapv #(cond-> % (= column (:column %)) (assoc :display-name "Edited")) curated-dimensions))
          default (edit (metrics.tu/store-unedited-default-list! default-id) "TOTAL")
          old     (edit (metrics.tu/store-unedited-old-default-list! old-id) "EMAIL")]
      (metrics.tu/store-curated-dimensions! default-id default)
      (metrics.tu/store-curated-dimensions! old-id old)
      (let [shown      {default-id (dimensions-shown default-id), old-id (dimensions-shown old-id)}
            updated-at (updated-long-ago! default-id)
            run-report (clean-up-cards! [default-id old-id])]
        (testing "each list is kept for the display name that differs, compared with the list it is closer to"
          (is (= {:lists 2, :kept 2, :display-names-removed 2}
                 (counted run-report)))
          (is (= {:display-name 2}
                 (:kept-reasons run-report)))
          (is (=? {:reason :display-name, :compared-with :default-list, :stored "Edited", :computed "Total"}
                  (kept-list run-report default-id)))
          (is (=? {:reason        :display-name
                   :compared-with :old-default-list
                   :stored        "Edited"
                   :computed      "User - Email"}
                  (kept-list run-report old-id))))
        (testing "each list is still curated, with the same entries in the same order"
          (is (= (mapv #(dissoc % :display-name) default)
                 (mapv #(dissoc % :display-name) (metrics.tu/curated-dimensions default-id))))
          (is (= (mapv #(dissoc % :display-name) old)
                 (mapv #(dissoc % :display-name) (metrics.tu/curated-dimensions old-id)))))
        (testing "a display name that equals the column's own is removed, and any other display name stays"
          (is (= [{:column "TOTAL", :display-name "Edited"}]
                 (into []
                       (comp (filter :display-name) (map #(select-keys % [:column :display-name])))
                       (metrics.tu/curated-dimensions default-id))))
          (let [named (filter :display-name (metrics.tu/curated-dimensions old-id))]
            (is (= (count (filter :fk old)) (count named)))
            (is (every? :fk named))))
        (testing "each metric shows the same dimensions as before, under the same names"
          (is (= shown {default-id (dimensions-shown default-id), old-id (dimensions-shown old-id)})))
        (testing "removing display names is not an edit of the Card"
          (is (= updated-at (t2/select-one-fn :updated_at :model/Card :id default-id))))
        (testing "a second run keeps the lists for the same reason, and has no display name left to remove"
          (let [second-run-report (clean-up-cards! [default-id old-id])]
            (is (= {:lists 2, :kept 2}
                   (counted second-run-report)))
            (is (= (kept-list run-report default-id) (kept-list second-run-report default-id)))
            (is (= (kept-list run-report old-id) (kept-list second-run-report old-id)))))))))

(deftest list-with-foreign-key-dimension-in-use-stays-test
  (mt/with-temp [:model/Card              {in-use-id :id}      {:type          :metric
                                                                :dataset_query (orders-by-month-query)}
                 :model/Card              {not-in-use-id :id}  {:type          :metric
                                                                :dataset_query (orders-by-month-query)}
                 :model/Exploration       {exploration-id :id} {:name       "Uses dimensions"
                                                                :creator_id (mt/user->id :crowberto)}
                 :model/ExplorationThread {thread-id :id}      {:exploration_id exploration-id, :position 0}
                 :model/ExplorationBlock  {block-id :id}       {:exploration_thread_id thread-id}]
    (let [in-use     (metrics.tu/store-unedited-old-default-list! in-use-id)
          not-in-use (metrics.tu/store-unedited-old-default-list! not-in-use-id)
          dimension  (fn [curated-dimensions column-key]
                       (:id (m/find-first #(= column-key (lib-metric/curated-dimension-key %)) curated-dimensions)))]
      ;; This namespace does not load the method of explorations: the init namespaces of production do.
      (testing "premise: explorations say which dimensions they refer to"
        (is (contains? (methods metrics/dimension-ids-in-use) :metabase.explorations.metric-dimensions/explorations)))
      (mt/with-temp [;; A dimension reached through a foreign key, which the default list does not have.
                     :model/ExplorationPage _ {:exploration_block_id block-id
                                               :card_id              in-use-id
                                               :dimension_id         (dimension in-use {:column "EMAIL"
                                                                                        :fk     "USER_ID"})
                                               :query_type           "default"}
                     ;; A dimension of the metric's own table, which keeps its id in the default list.
                     :model/ExplorationPage _ {:exploration_block_id block-id
                                               :card_id              not-in-use-id
                                               :dimension_id         (dimension not-in-use {:column "TOTAL"})
                                               :query_type           "default"}]
        (let [run-report (clean-up-cards! [in-use-id not-in-use-id])]
          (testing "both lists match the old default list, and the one with a foreign key dimension in use is kept"
            (is (= {:lists 2, :old-default-list 2, :old-default-list-in-use 1, :cleared 1, :kept 1,
                    :display-names-removed 1}
                   (counted run-report)))
            (is (= {:card-id in-use-id, :reason :fk-dimension-in-use, :compared-with :old-default-list}
                   (kept-list run-report in-use-id))))
          (testing "the kept list has the ids it had, so the dimension that the exploration refers to still resolves"
            (is (= (mapv :id in-use) (mapv :id (metrics.tu/curated-dimensions in-use-id)))))
          (testing "control: a list whose only dimension in use is of the metric's own table is cleared"
            (is (nil? (metrics.tu/curated-dimensions not-in-use-id)))
            (is (nil? (kept-list run-report not-in-use-id)))))))))

(deftest list-with-foreign-key-dimension-that-comes-into-use-during-the-run-stays-test
  (let [metric {:type :metric, :dataset_query (orders-by-month-query)}]
    (mt/with-temp [:model/Card              {card-id :id}        metric
                   :model/Card              {control-id :id}     metric
                   :model/Card              {retried-id :id}     metric
                   :model/Exploration       {exploration-id :id} {:name       "Uses dimensions"
                                                                  :creator_id (mt/user->id :crowberto)}
                   :model/ExplorationThread {thread-id :id}      {:exploration_id exploration-id, :position 0}
                   :model/ExplorationBlock  {block-id :id}       {:exploration_thread_id thread-id}]
      (let [fk-id          (fn [curated-dimensions]
                             (:id (m/find-first #(= {:column "EMAIL", :fk "USER_ID"}
                                                    (lib-metric/curated-dimension-key %))
                                                curated-dimensions)))
            ;; An exploration starts to use a dimension of a metric: it stores a page for the two.
            use-dimension! (fn [metric-id dimension-id]
                             (t2/insert! :model/ExplorationPage {:exploration_block_id block-id
                                                                 :card_id              metric-id
                                                                 :dimension_id         dimension-id
                                                                 :query_type           "default"}))
            read-again     (dynamic-redefs/original-fn #'metrics.db/locked-curated-dimensions-by-card-id)
            outcome        (fn [batch metric-id]
                             (select-keys (m/find-first #(= metric-id (:card-id %)) batch)
                                          [:card-id :cleared? :kept-list]))
            kept-in-use    (fn [metric-id]
                             {:card-id   metric-id
                              :cleared?  false
                              :kept-list {:card-id       metric-id
                                          :reason        :fk-dimension-in-use
                                          :compared-with :old-default-list}})]
        (testing "a dimension that comes into use after the batch was examined, right before the write reads the lists"
          (let [stored      (metrics.tu/store-unedited-old-default-list! card-id)
                page-stored (atom false)]
            (metrics.tu/store-unedited-old-default-list! control-id)
            (testing "premise: the list holds a dimension reached through a foreign key"
              (is (some? (fk-id stored))))
            (mt/with-dynamic-fn-redefs [metrics.db/locked-curated-dimensions-by-card-id
                                        (fn [card-ids]
                                          (when (compare-and-set! page-stored false true)
                                            (use-dimension! card-id (fk-id stored)))
                                          (read-again card-ids))]
              (let [batch (clean-up-batch! [card-id control-id])]
                (testing "premise: the page was stored during the run"
                  (is (true? @page-stored)))
                (testing "control: the list of the metric that no exploration uses is cleared"
                  (is (=? {:card-id control-id, :cleared? true} (outcome batch control-id)))
                  (is (nil? (metrics.tu/curated-dimensions control-id))))
                (testing "the list stays"
                  (is (= (kept-in-use card-id) (outcome batch card-id)))
                  (is (= (mapv :id stored) (mapv :id (metrics.tu/curated-dimensions card-id)))))))))
        (testing "a dimension that comes into use between two tries of the write of a batch"
          (let [stored        (metrics.tu/store-unedited-old-default-list! retried-id)
                update-cards! (dynamic-redefs/original-fn #'card/update-cards!)
                locks         (atom 0)
                writes        (atom 0)]
            (mt/with-dynamic-fn-redefs [metrics.db/locked-curated-dimensions-by-card-id
                                        (fn [card-ids]
                                          (when (= 2 (swap! locks inc))
                                            (use-dimension! retried-id (fk-id stored)))
                                          (read-again card-ids))
                                        card/update-cards!
                                        (fn [& args]
                                          (let [result (apply update-cards! args)]
                                            ;; The first try clears the list, and then the app DB reports a deadlock.
                                            (when (= 1 (swap! writes inc))
                                              (throw (deadlock)))
                                            result))]
              (let [batch (clean-up-batch! [retried-id])]
                (testing "premise: the write was tried twice"
                  (is (= 2 @locks)))
                (testing "the second try finds the list that the rollback restored, and reads again what is in use"
                  (is (= (kept-in-use retried-id) (outcome batch retried-id)))
                  (is (= (mapv :id stored) (mapv :id (metrics.tu/curated-dimensions retried-id)))))))))))))

(deftest metric-whose-default-lists-cannot-be-computed-keeps-its-list-test
  (mt/with-temp [:model/Card {failing-id :id} {:type :metric, :dataset_query (orders-by-month-query)}
                 :model/Card {working-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [failing        (metrics.tu/store-unedited-default-list! failing-id)
          failing-entity (t2/select-one-fn :entity_id :model/Card :id failing-id)
          compute        (dynamic-redefs/original-fn #'lib-metric/compute-dimension-pairs)]
      (metrics.tu/store-unedited-default-list! working-id)
      (mt/with-dynamic-fn-redefs [lib-metric/compute-dimension-pairs
                                  (fn [mp owner-key & more]
                                    (if (= failing-entity owner-key)
                                      (throw (ex-info "No columns" {}))
                                      (apply compute mp owner-key more)))]
        (let [run-report (clean-up-cards! [failing-id working-id])]
          (testing "the metric keeps its list, and the report says why"
            (is (= failing (metrics.tu/curated-dimensions failing-id)))
            (is (= {:card-id failing-id, :reason :not-computable, :message "No columns"}
                   (kept-list run-report failing-id))))
          (testing "control: the other metric of the batch is cleared"
            (is (nil? (metrics.tu/curated-dimensions working-id))))
          (is (= {:lists 2, :default-list 1, :cleared 1, :kept 1}
                 (counted run-report))))))))

(deftest list-that-changed-since-it-was-examined-is-left-alone-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored            (metrics.tu/store-unedited-default-list! card-id)
          edited            (assoc-in stored [0 :display-name] "Edited meanwhile")
          read-again        (dynamic-redefs/original-fn #'metrics.db/locked-curated-dimensions-by-card-id)
          ;; A batch reads the lists twice: to examine them, and again right before it writes. Somebody stores a
          ;; list in between.
          storing-meanwhile (fn [curated-dimensions]
                              (mt/with-dynamic-fn-redefs [metrics.db/locked-curated-dimensions-by-card-id
                                                          (fn [card-ids]
                                                            (metrics.tu/store-curated-dimensions! card-id
                                                                                                  curated-dimensions)
                                                            (read-again card-ids))]
                                (clean-up-batch! [card-id])))]
      (testing "a list that differs from the examined one is left alone, and reported as kept"
        (is (=? [{:card-id   card-id
                  :cleared?  false
                  :kept-list {:card-id card-id, :reason :changed-meanwhile}}]
                (storing-meanwhile edited)))
        (is (= edited (metrics.tu/curated-dimensions card-id))))
      (testing "control: the examined list stored again in between is cleared"
        (metrics.tu/store-curated-dimensions! card-id stored)
        (is (=? [{:card-id card-id, :cleared? true}]
                (storing-meanwhile stored)))
        (is (nil? (metrics.tu/curated-dimensions card-id)))))))

(deftest list-stored-while-the-cleanup-writes-is-not-overwritten-test
  ;; The Card is committed, so that a second connection can store a list for it.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
      (let [stored        (metrics.tu/store-unedited-default-list! card-id)
            edited        (assoc-in stored [0 :display-name] "Edited meanwhile")
            update-cards! (dynamic-redefs/original-fn #'card/update-cards!)
            writing       (promise)
            ;; The edit of a user on another connection, stored once the cleanup has read the list again and is
            ;; about to write.
            edit          (future
                            @writing
                            (metrics.tu/store-curated-dimensions! card-id edited)
                            ::stored)]
        (try
          (mt/with-dynamic-fn-redefs [card/update-cards!
                                      (fn [& args]
                                        (deliver writing true)
                                        (testing "the edit waits for the cleanup, which has locked the Card"
                                          (is (= ::waiting (deref edit 500 ::waiting))))
                                        (apply update-cards! args))]
            (is (=? [{:card-id card-id, :cleared? true}]
                    (clean-up-batch! [card-id]))))
          (finally
            (deliver writing true)))
        (testing "the edit is stored after the write of the cleanup, and stays"
          (is (= ::stored (deref edit 10000 ::timed-out)))
          (is (= edited (metrics.tu/curated-dimensions card-id))))))))

(deftest batch-write-that-deadlocks-is-tried-again-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored     (metrics.tu/store-unedited-default-list! card-id)
          read-again (dynamic-redefs/original-fn #'metrics.db/locked-curated-dimensions-by-card-id)
          ;; Clean the batch up with a write that throws `exception` the first time, and return the number of times
          ;; that the write was tried.
          tries      (fn [exception]
                       (let [tried (atom 0)]
                         (mt/with-dynamic-fn-redefs [metrics.db/locked-curated-dimensions-by-card-id
                                                     (fn [card-ids]
                                                       (when (= 1 (swap! tried inc))
                                                         (throw exception))
                                                       (read-again card-ids))]
                           (try
                             (clean-up-batch! [card-id])
                             (catch Throwable _)))
                         @tried))]
      (testing "control: a write that fails for another reason is not tried again, and the list stays"
        (is (= 1 (tries (ex-info "Not a deadlock" {}))))
        (is (= stored (metrics.tu/curated-dimensions card-id))))
      (testing "a write that deadlocks is tried again, and the list is cleared"
        (is (= 2 (tries (deadlock))))
        (is (nil? (metrics.tu/curated-dimensions card-id)))))))

(deftest kept-list-that-changed-meanwhile-is-not-overwritten-with-its-cleaned-copy-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored     (metrics.tu/store-unedited-default-list! card-id)
          edited     (assoc-in stored [0 :display-name] "Edited")
          meanwhile  (assoc-in stored [1 :display-name] "Edited meanwhile")
          read-again (dynamic-redefs/original-fn #'metrics.db/locked-curated-dimensions-by-card-id)]
      (metrics.tu/store-curated-dimensions! card-id edited)
      (testing "a kept list that a user changed before the lock is left as the user stored it"
        (mt/with-dynamic-fn-redefs [metrics.db/locked-curated-dimensions-by-card-id
                                    (fn [card-ids]
                                      (metrics.tu/store-curated-dimensions! card-id meanwhile)
                                      (read-again card-ids))]
          (is (=? [{:card-id card-id, :cleared? false, :kept-list {:reason :changed-meanwhile}}]
                  (clean-up-batch! [card-id]))))
        (is (= meanwhile (metrics.tu/curated-dimensions card-id))))
      (testing "control: with no change meanwhile, the same list is kept and loses its other display names"
        (metrics.tu/store-curated-dimensions! card-id edited)
        (is (=? [{:card-id card-id, :cleared? false, :kept-list {:reason :display-name}}]
                (clean-up-batch! [card-id])))
        (is (= ["Edited"] (keep :display-name (metrics.tu/curated-dimensions card-id))))))))

(deftest list-of-metric-that-remote-sync-keeps-read-only-stays-test
  (let [metric    {:type :metric, :dataset_query (orders-by-month-query)}
        writable? (fn [card-id]
                    (mt/with-current-user (mt/user->id :crowberto)
                      (mi/can-write? (t2/hydrate (t2/select-one :model/Card :id card-id) :can_write))))]
    (mt/with-temp [:model/Collection {collection-id :id} {:name "Synced", :is_remote_synced true}
                   :model/Card       {unedited-id :id}   (assoc metric :collection_id collection-id)
                   :model/Card       {edited-id :id}     (assoc metric :collection_id collection-id)
                   :model/Card       {unsynced-id :id}   metric]
      (let [unedited (metrics.tu/store-unedited-default-list! unedited-id)
            edited   (assoc-in (metrics.tu/store-unedited-default-list! edited-id) [0 :display-name] "Edited")]
        (metrics.tu/store-curated-dimensions! edited-id edited)
        (metrics.tu/store-unedited-default-list! unsynced-id)
        (mt/with-dynamic-fn-redefs [remote-sync/current-worktree-read-only? (constantly true)]
          (testing "premise: remote sync keeps the metrics of the synced Collection read-only, for an admin too"
            (is (false? (writable? unedited-id)))
            (is (true? (writable? unsynced-id))))
          (let [run-report (clean-up-cards! [unedited-id edited-id unsynced-id])]
            (testing "the run leaves a list that it would otherwise clear as it is"
              (is (= unedited (metrics.tu/curated-dimensions unedited-id))))
            (testing "and a list that it would otherwise keep without some display names"
              (is (= edited (metrics.tu/curated-dimensions edited-id))))
            (testing "the report counts both as kept, with a reason of their own"
              (is (= {:card-id unedited-id, :reason :remote-sync-read-only} (kept-list run-report unedited-id)))
              (is (= {:card-id edited-id, :reason :remote-sync-read-only} (kept-list run-report edited-id)))
              (is (= {:lists 3, :default-list 2, :cleared 1, :kept 2}
                     (counted run-report))))
            (testing "control: the list of the metric outside the synced Collection is cleared"
              (is (nil? (metrics.tu/curated-dimensions unsynced-id))))))
        (testing "control: once remote sync leaves synced content writable, a run writes the same lists"
          (is (true? (writable? unedited-id)))
          (clean-up-cards! [unedited-id edited-id])
          (is (nil? (metrics.tu/curated-dimensions unedited-id)))
          (is (= ["Edited"] (keep :display-name (metrics.tu/curated-dimensions edited-id)))))))))

(deftest write-publishes-the-update-of-the-card-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored (metrics.tu/store-unedited-default-list! card-id)]
      (is (=? [{:previous-object {:curated_dimensions stored}
                :object          {:curated_dimensions nil}}]
              (into []
                    (comp (filter (fn [[topic _event]] (= :event/card-update topic)))
                          (mapcat (fn [[_topic event]] (:changes event)))
                          (filter #(= card-id (-> % :object :id))))
                    (events.tu/published-events! #(clean-up-cards! [card-id]))))))))

(deftest statement-count-does-not-grow-with-the-metrics-of-a-batch-test
  (let [store-lists! (fn [card-ids]
                       (run! metrics.tu/store-unedited-default-list! card-ids))
        counted-run  (fn [card-ids]
                       (store-lists! card-ids)
                       (events.tu/statement-count! #(clean-up-batch! card-ids)))]
    (mt/with-temp [:model/Card {a :id} {:type :metric, :dataset_query (orders-by-month-query)}
                   :model/Card {b :id} {:type :metric, :dataset_query (orders-by-month-query)}
                   :model/Card {c :id} {:type :metric, :dataset_query (orders-by-month-query)}
                   :model/Card {d :id} {:type :metric, :dataset_query (orders-by-month-query)}
                   :model/Card {e :id} {:type :metric, :dataset_query (orders-by-month-query)}
                   :model/Card {f :id} {:type :metric, :dataset_query (orders-by-month-query)}]
      (counted-run [a])
      (is (= (counted-run [a b])
             (counted-run [a b c d e f])))
      (testing "the lists were cleared"
        (is (every? nil? (map metrics.tu/curated-dimensions [a b c d e f])))))))

(deftest statement-count-of-kept-lists-grows-only-with-their-updates-test
  ;; A kept list that loses display names becomes a list of its own, so its Card gets an update of its own. A batch
  ;; runs nothing else for each such Card.
  (let [card          {:type :metric, :dataset_query (orders-by-month-query)}
        store-edited! (fn [card-id]
                        (let [stored (metrics.tu/store-unedited-default-list! card-id)]
                          (metrics.tu/store-curated-dimensions! card-id (assoc-in stored [0 :display-name] "Edited"))
                          stored))
        cleanup       (fn [card-ids]
                        (run! store-edited! card-ids)
                        (events.tu/statement-count! #(clean-up-batch! card-ids)))
        ;; The statements of the updates alone: each Card gets another list, with the metadata cache of a batch.
        updates       (fn [card-ids]
                        (let [rows (mapv (fn [card-id]
                                           {:id                 card-id
                                            :curated_dimensions (store-edited! card-id)
                                            :updated_at         :updated_at})
                                         card-ids)]
                          (events.tu/statement-count!
                           #(lib-be/with-metadata-provider-cache (card/update-cards! rows {:writer :sync})))))]
    (mt/with-temp [:model/Card {a :id} card
                   :model/Card {b :id} card
                   :model/Card {c :id} card
                   :model/Card {d :id} card
                   :model/Card {e :id} card
                   :model/Card {f :id} card]
      (cleanup [a])
      (updates [a])
      (let [more-updates (- (updates [a b c d e f]) (updates [a b]))]
        (testing "premise: the updates of more Cards run more statements"
          (is (pos? more-updates)))
        (is (= more-updates
               (- (cleanup [a b c d e f]) (cleanup [a b])))))
      (testing "premise: each list was kept, and lost every display name but the edited one"
        (is (= (repeat 6 ["Edited"])
               (map #(keep :display-name (metrics.tu/curated-dimensions %)) [a b c d e f])))))))

(deftest unedited-old-default-list-of-other-queries-is-cleared-test
  (let [mp      (mt/metadata-provider)
        queries {"a query with no breakout, so that the list marks no default dimension"
                 (metrics.tu/count-metric-query :orders)

                 "a breakout on a column reached through a foreign key, which is the default dimension"
                 (-> (metrics.tu/count-metric-query :orders)
                     (lib/breakout (m/find-first #(and (= "CATEGORY" (:name %)) (:fk-field-id %))
                                                 (lib/breakoutable-columns (metrics.tu/count-metric-query :orders)))))

                 "a join, whose columns get the display name of their group in front of their own"
                 (-> (orders-joined-to-products-query)
                     (lib/breakout (lib.metadata/field mp (mt/id :orders :quantity))))}]
    (doseq [[description query] queries]
      (testing description
        (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query query}]
          (let [stored (metrics.tu/store-unedited-old-default-list! card-id)]
            (testing "premise: the list holds columns reached through a foreign key"
              (is (some :fk stored)))
            (is (= {:lists 1, :old-default-list 1, :cleared 1}
                   (counted (clean-up-cards! [card-id]))))
            (is (nil? (metrics.tu/curated-dimensions card-id)))))))))

(deftest list-that-matches-old-default-list-without-fk-dimension-stays-test
  (let [mp          (mt/metadata-provider)
        by-category (-> (metrics.tu/count-metric-query :products)
                        (lib/breakout (lib.metadata/field mp (mt/id :products :category))))
        by-month    (-> (metrics.tu/count-metric-query :people)
                        (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :people :created_at))
                                        :month)))]
    ;; PRODUCTS and PEOPLE have no foreign key, so their old default list is their default list with the column of
    ;; the breakout as the default dimension. A user of a metric created in v64 or later stores the same list by
    ;; making that column the default dimension.
    (mt/with-temp [:model/Card {category-id :id} {:type :metric, :dataset_query by-category}
                   :model/Card {month-id :id}    {:type :metric, :dataset_query by-month}
                   :model/Card {year-id :id}     {:type :metric, :dataset_query by-month}
                   :model/Card {unedited-id :id} {:type :metric, :dataset_query by-month}]
      (let [set-default! (fn [card-id column unit]
                           (let [dimension-id (:id (m/find-first #(= column (:name %)) (dimensions-shown card-id)))]
                             (metrics/set-default-dimension! card-id dimension-id)
                             (when unit
                               (metrics/update-dimension! card-id dimension-id {:default_temporal_unit unit}))
                             (metrics.tu/curated-dimensions card-id)))
            category     (set-default! category-id "CATEGORY" nil)
            month        (set-default! month-id "CREATED_AT" "month")
            year         (set-default! year-id "CREATED_AT" "year")
            unedited     (metrics.tu/store-unedited-old-default-list! unedited-id)
            kept         {:reason :no-fk-dimension, :compared-with :old-default-list}]
        (testing "premise: each list holds the default dimension, and no dimension reached through a foreign key"
          (is (=? [{:column "CATEGORY", :default true}] (filter :default category)))
          (is (=? [{:column "CREATED_AT", :default true, :default-temporal-unit :month}] (filter :default month)))
          (is (=? [{:column "CREATED_AT", :default true, :default-temporal-unit :year}] (filter :default year)))
          (is (=? [{:column "CREATED_AT", :default true, :default-temporal-unit :month}] (filter :default unedited)))
          (is (not-any? :fk (concat category month year unedited))))
        (let [run-report (clean-up-cards! [category-id month-id year-id unedited-id])]
          (testing "a list that a user edited to equal the old default list stays"
            (is (= category (metrics.tu/curated-dimensions category-id)))
            (is (= (assoc kept :card-id category-id) (kept-list run-report category-id)))
            (is (= month (metrics.tu/curated-dimensions month-id)))
            (is (= (assoc kept :card-id month-id) (kept-list run-report month-id))))
          (testing "the old default list that nobody edited stays too, since it is the same list"
            (is (= (mapv #(dissoc % :display-name) unedited)
                   (metrics.tu/curated-dimensions unedited-id)))
            (is (= (assoc kept :card-id unedited-id) (kept-list run-report unedited-id))))
          (testing "control: with another unit than the breakout's, the list matches neither default list"
            (is (= year (metrics.tu/curated-dimensions year-id)))
            (is (=? {:reason :default-temporal-unit, :stored :year} (kept-list run-report year-id))))
          (is (= {:lists 4, :old-default-list 3, :kept 4, :display-names-removed 1}
                 (counted run-report))))))))

(deftest kept-list-with-other-columns-is-compared-with-the-closer-list-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored (metrics.tu/store-unedited-old-default-list! card-id)]
      (testing "control: the stored list matches the old default list"
        (is (=? [{:card-id card-id, :matches :old-default-list, :kept-list (symbol "nil #_\"key is not present.\"")}]
                (clean-up-batch! [card-id]))))
      (testing "the old default list with an entry for a column that no longer exists"
        (metrics.tu/store-curated-dimensions! card-id (conj stored {:id     (str (random-uuid))
                                                                    :name   "NO_SUCH_COLUMN"
                                                                    :column "NO_SUCH_COLUMN"}))
        (is (=? [{:kept-list {:card-id       card-id
                              :reason        :extra-entries
                              :compared-with :old-default-list
                              :missing       0
                              :extra         1}}]
                (clean-up-batch! [card-id])))))))

(deftest breakout-unit-a-user-cannot-pick-is-not-the-default-unit-test
  (let [by-second (-> (metrics.tu/count-metric-query :orders)
                      (lib/breakout (lib/with-temporal-bucket
                                      (lib.metadata/field (mt/metadata-provider) (mt/id :orders :created_at))
                                      :second)))]
    (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query by-second}]
      (let [stored (metrics.tu/store-unedited-old-default-list! card-id)]
        (testing "premise: the stored default is CREATED_AT with no unit"
          (is (=? [{:column "CREATED_AT", :default true}] (filter :default stored)))
          (is (= [nil] (map :default-temporal-unit (filter :default stored)))))
        (is (=? [{:card-id card-id, :matches :old-default-list, :cleared? true}]
                (clean-up-batch! [card-id])))))))

(deftest breakout-on-a-custom-expression-is-not-the-default-dimension-test
  (let [mp              (mt/metadata-provider)
        by-double-total (let [query (lib/expression (metrics.tu/count-metric-query :orders)
                                                    "Double total"
                                                    (lib/* (lib.metadata/field mp (mt/id :orders :total)) 2))]
                          (lib/breakout query (lib/expression-ref query "Double total")))
        queries         {"the only breakout, so that the list marks no default dimension"
                         [by-double-total []]

                         "the first breakout, so that the column of the second one is the default dimension"
                         [(lib/breakout by-double-total (lib.metadata/field mp (mt/id :orders :quantity)))
                          ["QUANTITY"]]}]
    (doseq [[description [query default-columns]] queries]
      (testing description
        (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query query}]
          (let [stored (metrics.tu/store-unedited-old-default-list! card-id)]
            (testing "premise: the default dimension of the stored list"
              (is (= default-columns (mapv :column (filter :default stored)))))
            (is (=? [{:card-id card-id, :matches :old-default-list, :cleared? true}]
                    (clean-up-batch! [card-id])))))))))

(deftest binned-breakout-is-the-default-dimension-test
  (let [binned (-> (metrics.tu/count-metric-query :orders)
                   (lib/breakout (lib/with-binning (lib.metadata/field (mt/metadata-provider) (mt/id :orders :total))
                                                   {:strategy :num-bins, :num-bins 10})))]
    (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query binned}]
      (let [stored (metrics.tu/store-unedited-old-default-list! card-id)]
        (testing "premise: the stored list marks TOTAL, the column of the binned breakout, as the default"
          (is (= ["TOTAL"] (mapv :column (filter :default stored)))))
        (is (= [{:card-id card-id, :matches :old-default-list, :cleared? true}]
               (mapv #(select-keys % [:card-id :matches :cleared?])
                     (clean-up-batch! [card-id]))))))))

(deftest every-batch-is-cleaned-up-test
  (mt/with-temp [:model/Card {a :id} {:type :metric, :dataset_query (orders-by-month-query)}
                 :model/Card {b :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (metrics.tu/store-unedited-default-list! a)
    (metrics.tu/store-unedited-default-list! b)
    (clean-up-cards! [a b] {:batch-size 1})
    (is (nil? (metrics.tu/curated-dimensions a)))
    (is (nil? (metrics.tu/curated-dimensions b)))))

(deftest run-limited-to-given-cards-leaves-other-metrics-alone-test
  ;; The tests of this namespace run the cleanup with [[clean-up-cards!]], so that a run writes no list of another
  ;; test.
  (let [metric {:type :metric, :dataset_query (orders-by-month-query)}]
    (mt/with-temp [:model/Card {before-id :id} metric
                   :model/Card {given-id :id}  metric
                   :model/Card {after-id :id}  metric]
      (let [before (metrics.tu/store-unedited-default-list! before-id)
            after  (metrics.tu/store-unedited-default-list! after-id)]
        (metrics.tu/store-unedited-default-list! given-id)
        (testing "premise: the worklist of a run that is not limited holds the three Cards"
          (is (= [before-id given-id after-id]
                 (filterv #{before-id given-id after-id} (metrics.db/curated-metric-card-ids 0 Integer/MAX_VALUE)))))
        (testing "the run examines and clears the list of the given Card"
          (is (= {:lists 1, :default-list 1, :cleared 1}
                 (counted (clean-up-cards! [given-id] {:batch-size 1}))))
          (is (nil? (metrics.tu/curated-dimensions given-id))))
        (testing "the lists of the Cards before and after it in the worklist stay"
          (is (= before (metrics.tu/curated-dimensions before-id)))
          (is (= after (metrics.tu/curated-dimensions after-id))))))))

(deftest only-metric-lists-are-cleaned-up-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (let [stored (metrics.tu/store-unedited-default-list! card-id)]
      (mt/with-temp-vals-in-db :model/Card card-id {:type "question"}
        (testing "premise: the question stores the list"
          (is (= stored (metrics.tu/curated-dimensions card-id))))
        (let [run-report (clean-up-cards! [card-id])]
          (testing "a Card that is not a metric is neither examined nor counted"
            (is (= {} (counted run-report)))
            (is (nil? (kept-list run-report card-id))))
          (testing "and keeps its list"
            (is (= stored (metrics.tu/curated-dimensions card-id))))))
      (testing "control: the same Card as a metric is examined, and its list is cleared"
        (is (= {:lists 1, :default-list 1, :cleared 1}
               (counted (clean-up-cards! [card-id]))))
        (is (nil? (metrics.tu/curated-dimensions card-id)))))))

(deftest report-lists-at-most-max-kept-lists-test
  (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (orders-by-month-query)}]
    (metrics.tu/store-curated-dimensions! card-id (assoc-in (metrics.tu/store-unedited-default-list! card-id)
                                                            [0 :display-name] "Edited"))
    (testing "control: with the default, the kept list is listed"
      (let [run-report (clean-up-cards! [card-id])]
        (is (= [card-id] (map :card-id (:kept-lists run-report))))
        (is (= 0 (:kept-lists-omitted run-report)))))
    (testing "with `:max-kept-lists` 0, the report counts the kept list and does not list it"
      (is (=? {:kept 1, :kept-reasons {:display-name 1}, :kept-lists [], :kept-lists-omitted 1}
              (clean-up-cards! [card-id] {:max-kept-lists 0}))))))

(defn- computed-id
  "The id of the dimension of the column named `column`, as computing a default list gives it."
  [column]
  (str "00000000-0000-4000-8000-00000000000" column))

(defn- other-id
  "An id for the dimension of the column named `column` that computing a default list does not give."
  [column]
  (str "ffffffff-ffff-4fff-8fff-fffffffffff" column))

(defn- entry
  "A comparable entry for a column named `column`, with `values` in place of its own."
  [column & {:as values}]
  (merge {:id                    (computed-id column)
          :name                  column
          :column-key            {:column column}
          :display-name          column
          :description           nil
          :default-temporal-unit nil
          :default               false}
         values))

(def ^:private computed-list
  [(entry "a") (entry "b") (entry "c" :column-key {:column "c", :fk "b"})])

(deftest ^:parallel first-difference-test
  (let [first-difference #'dimension-list-cleanup/first-difference
        with-entry       (fn [position & values]
                           (apply update computed-list position assoc values))]
    (testing "a list that agrees on every compared value has no difference"
      (is (nil? (first-difference computed-list computed-list))))
    (testing "the first compared value that differs in the first entry that differs"
      (doseq [[k stored] {:name                  "other"
                          :display-name          "Edited"
                          :description           "Described"
                          :default-temporal-unit :month
                          :default               true}]
        (testing k
          (is (= {:difference k, :position 1, :stored stored, :computed (get (entry "b") k)}
                 (first-difference (with-entry 1 k stored) computed-list)))))
      (testing "an earlier entry comes before a later one, and the name before the display name"
        (is (= {:difference :name, :position 1, :stored "other", :computed "b"}
               (first-difference (-> (with-entry 1 :name "other" :display-name "Edited")
                                     (update 2 assoc :description "Described"))
                                 computed-list)))))
    (testing "the same dimension on another column"
      (is (= {:difference :column-key, :position 1, :stored {:column "z"}, :computed {:column "b"}}
             (first-difference (with-entry 1 :column-key {:column "z"}) computed-list))))
    (testing "the same columns under other ids"
      (is (= {:difference :id, :position 0, :stored (other-id "a"), :computed (computed-id "a")}
             (first-difference (-> (with-entry 0 :id (other-id "a")) (update 2 assoc :id (other-id "c")))
                               computed-list))))
    (testing "the same entries in another order, by id or by column"
      (let [[a b c] computed-list]
        (is (= {:difference :order, :position 1}
               (first-difference [a c b] computed-list)))
        (is (= {:difference :order, :position 0}
               (first-difference [(assoc b :id (other-id "b")) (assoc a :id (other-id "a")) c] computed-list)))))
    (testing "other columns"
      (is (= {:difference :missing-entries, :missing 1, :extra 0}
             (first-difference (pop computed-list) computed-list)))
      (is (= {:difference :extra-entries, :missing 0, :extra 2}
             (first-difference (conj computed-list (entry "d") (entry "e")) computed-list)))
      (is (= {:difference :missing-and-extra-entries, :missing 1, :extra 1}
             (first-difference (conj (pop computed-list) (entry "d")) computed-list))))))

(deftest ^:parallel closer-difference-test
  (let [closer-difference #'dimension-list-cleanup/closer-difference
        other-columns     {:difference :extra-entries, :missing 0, :extra 3}
        other-order       {:difference :order, :position 0}
        other-value       {:difference :display-name, :position 2, :stored "Edited", :computed "Total"}]
    (testing "the list with the same entries, and then the one with the same order, is the closer one"
      (is (= {:compared-with :old-default-list, :difference other-value}
             (closer-difference other-columns other-value)))
      (is (= {:compared-with :old-default-list, :difference other-order}
             (closer-difference other-columns other-order)))
      (is (= {:compared-with :default-list, :difference other-order}
             (closer-difference other-order other-columns)))
      (is (= {:compared-with :default-list, :difference other-value}
             (closer-difference other-value other-order))))
    (testing "of two lists with other columns, the closer one has fewer columns that the stored list lacks or adds"
      (is (= {:compared-with :old-default-list, :difference (assoc other-columns :extra 1)}
             (closer-difference other-columns (assoc other-columns :extra 1))))
      (is (= {:compared-with :default-list, :difference other-columns}
             (closer-difference other-columns {:difference :missing-and-extra-entries, :missing 2, :extra 2}))))
    (testing "between equally close lists it is the default list"
      (is (= {:compared-with :default-list, :difference other-value}
             (closer-difference other-value (assoc other-value :position 5))))
      (is (= {:compared-with :default-list, :difference other-columns}
             (closer-difference other-columns {:difference :missing-entries, :missing 3, :extra 0}))))))
