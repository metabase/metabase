(ns metabase.queries.sandbox-question-compare-test
  (:require
   [clojure.test :refer :all]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private no-differences
  {:changed #{}, :added #{}, :dropped #{}})

(defn- differences [copy-id]
  (get (queries/fresh-copy-differences [copy-id]) copy-id))

(defn- nested!
  "A native question that names a model built on an MBQL question with a join, and an MBQL question that aggregates a
  metric over the native one's table, all saved; returns the ids by role."
  []
  (let [mp         (mt/metadata-provider)
        categories (queries.tu/card! (queries.tu/table-query :categories))
        join-card  (lib.metadata/card mp categories)
        bottom     (queries.tu/card! (-> (queries.tu/table-query :venues)
                                         (lib/join (lib/join-clause join-card
                                                                    [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                            (->> (lib/returned-columns (lib/query mp join-card))
                                                                                 (filter #(= "ID" (:name %)))
                                                                                 first))]))
                                         (lib/limit 20)))
        model      (queries.tu/card! (-> (queries.tu/card-query bottom) (lib/limit 10)) :type :model)
        metric     (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/aggregate (lib/count))) :type :metric)
        tagged     (queries.tu/card! (-> (queries.tu/table-query :venues)
                                         (lib/aggregate (lib.metadata/metric mp metric))
                                         (lib/breakout (lib.metadata/field mp (mt/id :venues :price)))))
        top        (queries.tu/card! (queries.tu/native-query (format "SELECT count(*) FROM {{#%d-model}} AS m WHERE ID IN (SELECT PRICE FROM {{#%d}})"
                                                                      model tagged)))]
    {:categories categories, :bottom bottom, :model model, :metric metric, :tagged tagged, :top top}))

(deftest unchanged-copy-has-no-differences-test
  (mt/with-model-cleanup [:model/Card]
    (let [{:keys [top]}      (nested!)
          {:keys [copy-ids]} (queries.tu/copy-question! top)
          cards              (t2/count :model/Card)]
      (is (= no-differences (differences (copy-ids top))))
      (testing "the comparison copies nothing"
        (is (= cards (t2/count :model/Card)))))))

(deftest comparison-writes-nothing-test
  (mt/with-model-cleanup [:model/Card]
    (let [{:keys [top]}      (nested!)
          {:keys [copy-ids]} (queries.tu/copy-question! top)]
      (mt/with-dynamic-fn-redefs [card/create-cards! (fn [& _] (throw (ex-info "The comparison wrote a Card." {})))]
        (is (= no-differences (differences (copy-ids top))))
        (is (= (zipmap (vals copy-ids) (repeat {:state :current}))
               (queries/snapshot-states (t2/select :model/Card :id [:in (vals copy-ids)]))))))))

(deftest several-copies-are-compared-together-test
  (mt/with-model-cleanup [:model/Card]
    (let [originals (vec (repeatedly 6 #(queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 3)))))
          copies    (mapv #(get (:copy-ids (queries.tu/copy-question! %)) %) originals)
          deleted   (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 4)))
          orphan    (get (:copy-ids (queries.tu/copy-question! deleted)) deleted)
          counted   (fn [ids] (events.tu/statement-count! #(queries/fresh-copy-differences ids)))]
      (card/update-cards! [{:id (first originals), :dataset_query (-> (queries.tu/table-query :venues) (lib/limit 5))}] nil)
      (t2/delete! :model/Card :id deleted)
      (testing "each copy has its own answer, and one that cannot be compared does not stop the others"
        (is (=? {(first copies)  {:changed #{(first copies)}}
                 (second copies) no-differences
                 orphan          {:error #(= :missing-question (:reason (ex-data %)))}}
                (queries/fresh-copy-differences [(first copies) (second copies) orphan]))))
      (testing "the statements do not grow with the copies"
        (counted (subvec copies 0 1))
        (is (= (counted (subvec copies 0 2)) (counted copies)))))))

(deftest renamed-original-has-no-differences-test
  (mt/with-model-cleanup [:model/Card]
    (let [{:keys [top model]} (nested!)
          {:keys [copy-ids]}  (queries.tu/copy-question! top)]
      (card/update-cards! [{:id model, :name "Renamed"} {:id top, :description "Described"}] nil)
      (is (= no-differences (differences (copy-ids top)))))))

(deftest edited-copy-is-changed-test
  (mt/with-model-cleanup [:model/Card]
    (let [{:keys [top model]} (nested!)
          {:keys [copy-ids]}  (queries.tu/copy-question! top)
          top-copy            (copy-ids top)]
      (testing "an admin's edit of the top sandbox question"
        (card/update-cards! [{:id            top-copy
                              :dataset_query (queries.tu/native-query (format "SELECT count(*) FROM {{#%d-model}} AS m"
                                                                              (copy-ids model)))}]
                            {:writer :sandbox})
        (is (=? {:changed #{top-copy}} (differences top-copy)))))))

(deftest changed-source-question-test
  (mt/with-model-cleanup [:model/Card]
    (testing "a nested source question whose query changed, and no longer joins a question"
      (let [{:keys [top bottom categories]} (nested!)
            {:keys [copy-ids]}              (queries.tu/copy-question! top)]
        (card/update-cards! [{:id bottom, :dataset_query (-> (queries.tu/table-query :venues) (lib/limit 5))}] nil)
        (is (= {:changed #{(copy-ids bottom)}, :added #{}, :dropped #{(copy-ids categories)}}
               (differences (copy-ids top))))))
    (testing "a source question that now reads another question"
      (let [{:keys [top tagged metric]} (nested!)
            {:keys [copy-ids]}          (queries.tu/copy-question! top)
            other                       (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 3)))]
        (card/update-cards! [{:id tagged, :dataset_query (-> (queries.tu/card-query other) (lib/aggregate (lib/count)))}] nil)
        (is (= {:changed #{(copy-ids tagged)}, :added #{other}, :dropped #{(copy-ids metric)}}
               (differences (copy-ids top))))))
    (testing "a source question whose type changed"
      (let [{:keys [top model]} (nested!)
            {:keys [copy-ids]}  (queries.tu/copy-question! top)]
        (card/update-cards! [{:id model, :type :question}] nil)
        (is (= {:changed #{(copy-ids model)}, :added #{}, :dropped #{}}
               (differences (copy-ids top))))))))

(defn- refusal-reason [copy-id]
  (let [{:keys [error]} (differences copy-id)]
    (if error
      (:reason (ex-data error))
      :compared)))

(deftest uncomparable-copy-test
  (mt/with-model-cleanup [:model/Card]
    (let [original           (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 3)))
          {:keys [copy-ids]} (queries.tu/copy-question! original)]
      (testing "a question with no source question"
        (is (= :no-source-question (refusal-reason original))))
      (testing "a copy whose source question is deleted"
        (t2/delete! :model/Card :id original)
        (is (= :missing-question (refusal-reason (copy-ids original))))))))

(deftest snapshot-states-statement-count-test
  (mt/with-model-cleanup [:model/Card]
    (let [snapshots (vec (repeatedly 6 #(let [lower              (queries.tu/card! (-> (queries.tu/table-query :venues) (lib/limit 3)))
                                              upper              (queries.tu/card! (queries.tu/card-query lower))
                                              {:keys [copy-ids]} (queries.tu/copy-question! upper)]
                                          (t2/delete! :model/Card :id lower)
                                          (t2/select-one :model/Card :id (copy-ids upper)))))
          counted   (fn [snapshots] (events.tu/statement-count! #(queries/snapshot-states snapshots)))]
      (testing "a snapshot whose source question cannot be copied now is changed, with the reason"
        (is (=? {:state :changed, :error {:reason :missing-question}}
                (get (queries/snapshot-states snapshots) (:id (first snapshots))))))
      (testing "the statements do not grow with the snapshots that cannot be copied"
        (counted (subvec snapshots 0 1))
        (is (= (counted (subvec snapshots 0 2)) (counted snapshots)))))))
