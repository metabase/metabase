(ns metabase.queries.recent-views-test
  (:require
   [clojure.test :refer :all]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.config.core :as config]
   [metabase.queries.db :as queries.db]
   [metabase.queries.recent-views :as recent-views]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest recent-model-curation-test
  (collections.tu/with-library [{data :data}]
    (mt/with-temp [:model/Collection {official-id :id} {:authority_level "official"}
                   :model/Card {library-id :id} {:type :model, :collection_id (:id data)}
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
                               models))))))))))))

(deftest recent-remote-synced-model-curation-test
  (when config/ee-available?
    (mt/with-temp [:model/Collection {synced-id :id} {:is_remote_synced true}
                   :model/Collection {official-id :id} {:authority_level "official"}
                   :model/Card {synced-card-id :id} {:type :model, :collection_id synced-id}
                   :model/Card {official-card-id :id} {:type :model, :collection_id official-id}
                   :model/Card {verified-id :id} {:type :model}
                   :model/Card {plain-id :id} {:type :model}]
      (mt/with-test-user :crowberto
        (mt/with-verified! {:card [verified-id]}
          (mt/with-premium-features #{:remote-sync :official-collections :content-verification}
            (let [ids [synced-card-id official-card-id verified-id plain-id]
                  curated-ids (fn []
                                (into #{}
                                      (comp (map #(recent-views/render-model % {:model_id (:id %)}))
                                            (filter :curated)
                                            (map :id))
                                      (recent-views/load-cards ids)))]
              (mt/with-temporary-setting-values [git-sync-url "https://example.com/repo.git"
                                                 git-sync-mark-official true]
                (is (= #{synced-card-id} (curated-ids)))
                (mt/with-premium-features #{:official-collections :content-verification}
                  (is (= #{official-card-id verified-id} (curated-ids))))
                (mt/with-temporary-setting-values [git-sync-mark-official false]
                  (is (= #{official-card-id verified-id} (curated-ids))))))))))))

(deftest recent-personal-model-collection-test
  (mt/with-premium-features #{:content-verification}
    (mt/with-temp [:model/User {owner-id :id} {}
                   :model/Collection {personal-id :id} {:personal_owner_id owner-id}
                   :model/Collection {nested-id :id} {:location (str "/" personal-id "/")}
                   :model/Card {personal-model :id} {:type :model, :collection_id personal-id}
                   :model/Card {nested-model :id} {:type :model, :collection_id nested-id}
                   :model/Card {root-model :id} {:type :model}]
      (let [ids [personal-model nested-model root-model]]
        (mt/with-verified! {:card ids}
          (mt/with-test-user :crowberto
            (is (= {personal-model {:curated true, :collection_is_personal true}
                    nested-model   {:curated true, :collection_is_personal true}
                    root-model     {:curated true}}
                   (into {}
                         (map (fn [{:keys [id] :as card}]
                                [id (select-keys (recent-views/render-model card {:model_id id})
                                                 [:curated :collection_is_personal])]))
                         (recent-views/load-cards ids))))))))))

(deftest recent-document-owned-model-is-not-curated-test
  (mt/with-premium-features #{:library}
    (collections.tu/with-library [{data :data}]
      (mt/with-temp [:model/Document {document-id :id} {:collection_id (:id data)}
                     :model/Card {owned-id :id} {:type :model, :collection_id (:id data), :document_id document-id}
                     :model/Card {plain-id :id} {:type :model, :collection_id (:id data)}]
        (mt/with-test-user :crowberto
          (is (= {owned-id false, plain-id true}
                 (into {} (map (juxt :id :curated)) (recent-views/load-cards [owned-id plain-id])))))))))

(defn- statement-count
  [f]
  (t2/with-call-count [calls]
    (f)
    (calls)))

(deftest recent-curation-queries-are-batched-test
  (mt/with-premium-features #{:content-verification :library :official-collections}
    (collections.tu/with-library [{library :library, data :data}]
      (mt/with-temp [:model/Collection {plain-id :id} {}
                     :model/Collection {plain-nested-id :id} {:location (str "/" plain-id "/")}
                     :model/Collection {official-id :id} {:authority_level "official"}
                     :model/Collection {official-nested-id :id} {:authority_level "official"
                                                                 :location        (str "/" official-id "/")}
                     :model/Card {id-1 :id} {:type :model, :collection_id (:id data)}
                     :model/Card {id-2 :id} {:type :model, :collection_id (:id library)}
                     :model/Card {id-3 :id} {:type :model, :collection_id plain-id}
                     :model/Card {id-4 :id} {:type :model, :collection_id plain-nested-id}
                     :model/Card {id-5 :id} {:type :model, :collection_id official-id}
                     :model/Card {id-6 :id} {:type :model, :collection_id official-nested-id}]
        (doseq [user [:crowberto :rasta]]
          (testing (str "as " user)
            (mt/with-test-user user
              (let [ids   [id-1 id-2 id-3 id-4 id-5 id-6]
                    counted (fn [ids] (statement-count #(recent-views/load-cards ids)))]
                (recent-views/load-cards ids)
                (is (= (counted [id-1]) (counted ids)))))))))))

(deftest recent-card-curation-query-count-test
  (mt/with-premium-features #{:content-verification :library :official-collections}
    (collections.tu/with-library [{data :data}]
      (mt/with-temp [:model/Card {question-id :id} {:type :question, :collection_id (:id data)}
                     :model/Card {metric-id :id} {:type :metric, :collection_id (:id data)}
                     :model/Card {model-id :id} {:type :model, :collection_id (:id data)}]
        (mt/with-test-user :crowberto
          (let [queries (fn [loader ids] (statement-count #(loader ids)))]
            (recent-views/load-cards [question-id metric-id model-id])
            (testing "questions and metrics cost no more than loading them"
              (doseq [ids [[] [question-id] [metric-id] [question-id metric-id]]]
                (is (= (queries queries.db/recent-view-cards ids)
                       (queries recent-views/load-cards ids)))))
            (testing "a question and a metric add no statements to the curation of a Model"
              (is (= (queries recent-views/load-cards [model-id])
                     (queries recent-views/load-cards [model-id question-id metric-id]))))))))))

(deftest recent-mixed-card-curation-test
  (mt/with-premium-features #{:library}
    (collections.tu/with-library [{data :data}]
      (mt/with-temp [:model/Card {question-id :id} {:type :question, :collection_id (:id data)}
                     :model/Card {metric-id :id} {:type :metric, :collection_id (:id data)}
                     :model/Card {model-id :id} {:type :model, :collection_id (:id data)}]
        (mt/with-test-user :crowberto
          (let [ids       [question-id metric-id model-id]
                original  (queries.db/recent-view-cards ids)
                loaded    (recent-views/load-cards ids)
                renderers {:question recent-views/render-card
                           :metric   recent-views/render-metric
                           :model    recent-views/render-model}]
            (is (= original (mapv #(dissoc % :curated) loaded)))
            (is (= {question-id {}, metric-id {}, model-id {:curated true}}
                   (into {} (map (juxt :id #(select-keys % [:curated]))) loaded)))
            (testing "a Model loaded without a verdict renders without :curated"
              (is (= [false]
                     (into []
                           (comp (filter (comp #{:model} :type))
                                 (map #(contains? (recent-views/render-model % {:model_id (:id %)}) :curated)))
                           original))))
            (doseq [[before after] (map vector original loaded)
                    :let [render (renderers (:type before))
                          view   {:model_id (:id before), :timestamp "2026-12-04T00:00:00Z"}]]
              (is (= (cond-> (render before view)
                       (= :model (:type before)) (assoc :curated true))
                     (render after view))))))))))
