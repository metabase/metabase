(ns metabase.queries.recent-views-test
  (:require
   [clojure.test :refer :all]
   [metabase.queries.db :as queries.db]
   [metabase.queries.recent-views :as recent-views]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest recent-model-curation-test
  (mt/with-temp [:model/Collection {root-id :id} {:type "library"}
                 :model/Collection {nested-id :id} {:location (str "/" root-id "/")}
                 :model/Collection {official-id :id} {:authority_level "official"}
                 :model/Card {library-id :id} {:type :model, :collection_id nested-id}
                 :model/Card {official-card-id :id} {:type :model, :collection_id official-id}
                 :model/Card {verified-id :id} {:type :model}
                 :model/Card {plain-id :id} {:type :model}]
    (mt/with-verified! {:card [verified-id]}
      (mt/with-test-user :crowberto
        (doseq [[features expected] [[#{} #{}]
                                     [#{:library} #{library-id}]
                                     [#{:official-collections} #{official-card-id}]
                                     [#{:content-verification} #{verified-id}]
                                     [#{:content-verification :library :official-collections}
                                      #{library-id official-card-id verified-id}]]]
          (testing (str features)
            (mt/with-premium-features features
              (let [models (recent-views/load-cards [library-id official-card-id verified-id plain-id])]
                (is (= expected (into #{} (comp (filter :curated) (map :id)) models)))
                (is (= expected
                       (into #{}
                             (comp (map #(recent-views/render-model % {:model_id (:id %)}))
                                   (filter :curated)
                                   (map :id))
                             models)))))))))))

(deftest recent-curation-queries-are-batched-test
  (mt/with-premium-features #{:library}
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Collection {root-id :id} {:type "library"}
                     :model/Collection {nested-id :id} {:location (str "/" root-id "/")}
                     :model/Card {first-id :id} {:type :model, :collection_id nested-id}
                     :model/Card {second-id :id} {:type :model, :collection_id nested-id}]
        (let [queries (fn [ids]
                        (t2/with-call-count [calls]
                          (recent-views/load-cards ids)
                          (calls)))]
          (recent-views/load-cards [first-id second-id])
          (is (= (queries [first-id]) (queries [first-id second-id]))))))))

(deftest recent-card-curation-query-count-test
  (mt/with-premium-features #{:content-verification :library :official-collections}
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Collection {root-id :id} {:type "library"}
                     :model/Collection {nested-id :id} {:location (str "/" root-id "/")}
                     :model/Card {question-id :id} {:type :question, :collection_id nested-id}
                     :model/Card {metric-id :id} {:type :metric, :collection_id nested-id}
                     :model/Card {model-id :id} {:type :model, :collection_id nested-id}]
        (let [queries (fn [loader ids]
                        (t2/with-call-count [calls]
                          (loader ids)
                          (calls)))]
          (recent-views/load-cards [question-id metric-id model-id])
          (doseq [[label ids extra-queries] [["empty" [] 0]
                                             ["questions" [question-id] 0]
                                             ["metrics" [metric-id] 0]
                                             ["questions and metrics" [question-id metric-id] 0]
                                             ["models" [model-id] 1]
                                             ["mixed cards" [question-id metric-id model-id] 1]]]
            (testing label
              (is (= (+ (queries queries.db/recent-view-cards ids) extra-queries)
                     (queries recent-views/load-cards ids))))))))))

(deftest recent-mixed-card-curation-test
  (mt/with-premium-features #{:library}
    (mt/with-test-user :crowberto
      (mt/with-temp [:model/Collection {root-id :id} {:type "library"}
                     :model/Collection {nested-id :id} {:location (str "/" root-id "/")}
                     :model/Card {question-id :id} {:type :question, :collection_id nested-id}
                     :model/Card {metric-id :id} {:type :metric, :collection_id nested-id}
                     :model/Card {model-id :id} {:type :model, :collection_id nested-id}]
        (let [ids       [question-id metric-id model-id]
              original  (queries.db/recent-view-cards ids)
              loaded    (recent-views/load-cards ids)
              renderers {:question recent-views/render-card
                         :metric   recent-views/render-metric
                         :model    recent-views/render-model}]
          (is (= original (mapv #(dissoc % :curated) loaded)))
          (is (= {question-id {}, metric-id {}, model-id {:curated true}}
                 (into {} (map (juxt :id #(select-keys % [:curated]))) loaded)))
          (doseq [[before after] (map vector original loaded)
                  :let [render (renderers (:type before))
                        view   {:model_id (:id before), :timestamp "2026-12-04T00:00:00Z"}]]
            (is (= (cond-> (render before view)
                     (= :model (:type before)) (assoc :curated true))
                   (render after view)))))))))
