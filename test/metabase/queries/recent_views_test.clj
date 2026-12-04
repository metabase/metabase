(ns metabase.queries.recent-views-test
  (:require
   [clojure.test :refer :all]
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
