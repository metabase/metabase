(ns metabase.query-processor.model-test
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.metadata.result-metadata :as lib.metadata.result-metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor :as qp]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]))

(deftest ^:parallel join-in-model-display-name-test
  (let [mp       (mt/metadata-provider)
        mp       (lib.tu/mock-metadata-provider
                  mp
                  {:cards [{:id            1
                            :dataset-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                               ;; I guess this join is named `Reviews`
                                               (lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :reviews))
                                                                              [(lib/=
                                                                                (lib.metadata/field mp (mt/id :products :id))
                                                                                (lib.metadata/field mp (mt/id :reviews :product_id)))])
                                                             (lib/with-join-fields :all))))
                            :database-id   (mt/id)
                            :name          "Products+Reviews"
                            :type          :model}]})
        question (binding [lib.metadata.calculation/*display-name-style* :long]
                   (as-> (lib/query mp (lib.metadata/card mp 1)) $q
                     (lib/breakout $q (-> (m/find-first (comp #{"Reviews → Created At"} :display-name)
                                                        (lib/breakoutable-columns $q))
                                          (lib/with-temporal-bucket :month)))
                     (lib/aggregate $q (lib/avg (->> $q
                                                     lib/available-aggregation-operators
                                                     (m/find-first (comp #{:avg} :short))
                                                     :columns
                                                     (m/find-first (comp #{"Rating"} :display-name)))))))]
    (is (= ["Reviews → Created At: Month"
            "Average of Rating"]
           (mapv :display_name (qp.preprocess/query->expected-cols question))))))

;;; see also [[metabase.lib.field-test/model-self-join-test-display-name-test]]
(deftest ^:parallel model-self-join-test
  (testing "Field references from model joined a second time can be resolved (#48639)"
    (let [mp       (mt/metadata-provider)
          mp       (lib.tu/mock-metadata-provider
                    mp
                    {:cards [{:id            1
                              :dataset-query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                                 ;; I guess this join is named `Reviews`
                                                 (lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :reviews))
                                                                                [(lib/=
                                                                                  (lib.metadata/field mp (mt/id :products :id))
                                                                                  (lib.metadata/field mp (mt/id :reviews :product_id)))])
                                                               (lib/with-join-fields :all))))
                              :database-id   (mt/id)
                              :name          "Products+Reviews"
                              :type          :model}]})
          mp       (lib.tu/mock-metadata-provider
                    mp
                    {:cards [{:id            2
                              :dataset-query (binding [lib.metadata.calculation/*display-name-style* :long]
                                               (as-> (lib/query mp (lib.metadata/card mp 1)) $q
                                                 (lib/aggregate $q (lib/sum (->> $q
                                                                                 lib/available-aggregation-operators
                                                                                 (m/find-first (comp #{:sum} :short))
                                                                                 :columns
                                                                                 (m/find-first (comp #{"Price"} :display-name)))))
                                                 (lib/breakout $q (-> (m/find-first (comp #{"Reviews → Created At"} :display-name)
                                                                                    (lib/breakoutable-columns $q))
                                                                      (lib/with-temporal-bucket :month)))))
                              :database-id   (mt/id)
                              :name          "Products+Reviews Summary"
                              :type          :model}]})
          question (binding [lib.metadata.calculation/*display-name-style* :long]
                     (as-> (lib/query mp (lib.metadata/card mp 1)) $q
                       (lib/breakout $q (-> (m/find-first (comp #{"Reviews → Created At"} :display-name)
                                                          (lib/breakoutable-columns $q))
                                            (lib/with-temporal-bucket :month)))
                       (lib/aggregate $q (lib/avg (->> $q
                                                       lib/available-aggregation-operators
                                                       (m/find-first (comp #{:avg} :short))
                                                       :columns
                                                       (m/find-first (comp #{"Rating"} :display-name)))))
                       (lib/append-stage $q)
                       (letfn [(find-col [query display-name]
                                 (or (m/find-first #(= (:display-name %) display-name)
                                                   (lib/breakoutable-columns query))
                                     (throw (ex-info "Failed to find column with display name"
                                                     {:display-name display-name
                                                      :found        (map :display-name (lib/breakoutable-columns query))}))))]
                         (lib/join $q (-> (lib/join-clause (lib.metadata/card mp 2)
                                                           [(lib/=
                                                             (lib/with-temporal-bucket (find-col $q "Reviews → Created At: Month")
                                                               :month)
                                                             (lib/with-temporal-bucket (find-col
                                                                                        (lib/query mp (lib.metadata/card mp 2))
                                                                                        "Reviews → Created At: Month")
                                                               :month))])
                                          (lib/with-join-fields :all))))))]
      (is (= ["Reviews → Created At: Month"
              "Average of Rating"
              "Products+Reviews Summary - Reviews → Created At: Month → Reviews → Created At: Month"
              "Products+Reviews Summary - Reviews → Created At: Month → Sum of Price"]
             (mapv :display_name (qp.preprocess/query->expected-cols question)))))))

(defn- read-metadata [filename]
  (->> filename
       slurp
       (edn/read-string {:readers {'id (fn [id]
                                         (apply mt/id (map keyword (str/split (name id) #"\."))))}})))

(deftest ^:parallel preserve-model-display-names-test
  (testing "Edited display names for columns in Models should get preserved (#65532)"
    ;; 1. Create a Model of ORDERS joining PRODUCTS
    ;;
    ;; 2. Edit display name for "Products → ID", change to "[RENAMED]"
    ;;
    ;; 3. Create a new Saved Question using the first Model as its source
    ;;
    ;; 4. Run the Saved Question; results metadata incorrectly returns "Products → [RENAMED]"
    ;;
    ;; Note that the metadata here was captured from following these repro steps in the GUI in 0.55.0; the issue does
    ;; not seem to reproduce with newly created metadata. NOTE THAT THE METADATA CAPTURED FROM 55 IS WRONG! THE
    ;; METADATA FOR THE SECOND CARD INCORRECTLY USES the `:id` of `orders.id` for the `products.id` column. We need to
    ;; work around this 😢
    (let [model-metadata-55    (read-metadata "test/metabase/query_processor/model_test/preserve-model-display-names-test-metadata-1.edn")
          bad-card-metadata-55 (read-metadata "test/metabase/query_processor/model_test/preserve-model-display-names-test-metadata-2.edn")
          returned-col         (fn [query]
                                 (m/find-first (fn [col]
                                                 (and (= (:table-id col) (mt/id :products))
                                                      ;; the column `:id` in `bad-card-metadata-55` is WRONG, we
                                                      ;; should be stripping it out; look for a match based on the
                                                      ;; source column alias instead. Note the 55 metadata will have
                                                      ;; `ID_2` instead of `Products__ID`
                                                      (#{"Products__ID" "ID_2"} (:lib/source-column-alias col))))
                                               (lib.metadata.result-metadata/returned-columns query)))
          mp                   (mt/metadata-provider)
          model-query          (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                   (lib/join (lib.metadata/table mp (mt/id :products))))
          model-new-metadata   (mapv (fn [col]
                                       (cond-> col
                                         (= (:display-name col) "Products → ID")
                                         (assoc :display-name "[RENAMED]")))
                                     (lib.metadata.result-metadata/returned-columns model-query))]
      (doseq [with-55-model-metadata?    [true false]
              with-bad-55-card-metadata? [true false]]
        (testing (format "with-55-model-metadata? = %b; with-bad-55-card-metadata? = %b"
                         with-55-model-metadata?
                         with-bad-55-card-metadata?)
          (let [mp    (as-> mp $mp
                        (lib.tu/mock-metadata-provider
                         $mp
                         {:cards [{:id              1
                                   :type            :model
                                   :dataset-query   model-query
                                   :result-metadata (if with-55-model-metadata?
                                                      model-metadata-55
                                                      model-new-metadata)}]})
                        (lib.tu/mock-metadata-provider
                         $mp
                         {:cards [(let [query (lib/query $mp (lib.metadata/card $mp 1))]
                                    (merge
                                     {:id             2
                                      :dataset-query  query
                                      :source-card-id 1}
                                     (when with-bad-55-card-metadata?
                                       {:result-metadata bad-card-metadata-55})))]}))
                query (lib/query mp (lib.metadata/card mp 2))]
            (is (=? {:display-name "[RENAMED]"
                     :id           (if with-bad-55-card-metadata?
                                     (mt/id :orders :id) ; note that this is the wrong ID
                                     (mt/id :products :id))}
                    (returned-col query)))
            ;; the bug only seems to trigger if we preprocess the query first
            (testing "preprocessed query should have the same returned display name"
              (is (=? {:display-name "[RENAMED]"
                       :id           (mt/id :products :id)}
                      (returned-col (qp.preprocess/preprocess query)))))))))))

(deftest ^:parallel outer-expression-shadowing-model-column-does-not-inherit-model-metadata-test
  (testing "An outer aggregation or expression with the same name as a Model column does not inherit Model metadata"
    (let [mp         (mt/metadata-provider)
          venues     (lib.metadata/table mp (mt/id :venues))
          model-q    (lib/query mp venues)
          model-meta (->> (lib.metadata.result-metadata/returned-columns model-q)
                          (mapv (fn [col]
                                  (case (:name col)
                                    "NAME"  (assoc col :display-name "Curated Venue", :semantic-type :type/Title)
                                    "PRICE" (assoc col :display-name "Curated Tier", :semantic-type :type/Score)
                                    col))))
          mp         (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id              501
                                :type            :model
                                :name            "Venues Model"
                                :database-id     (mt/id)
                                :dataset-query   model-q
                                :result-metadata model-meta}]})
          absent     (symbol "nil #_\"key is not present.\"")
          query      (as-> (lib/query mp (lib.metadata/card mp 501)) q
                       (lib/breakout q (m/find-first #(= (:name %) "NAME")
                                                     (lib/breakoutable-columns q)))
                       (lib/aggregate q (lib/with-expression-name (lib/count) "PRICE")))]
      (is (=? [{:name          "NAME"
                :display_name  "Curated Venue"
                :semantic_type :type/Title
                :id            (mt/id :venues :name)}
               {:name          "PRICE"
                :display_name  "PRICE"
                :semantic_type :type/Quantity
                :id            absent}]
              (qp.preprocess/query->expected-cols query))))))

(deftest ^:parallel model-with-window-aggregation-preserves-stage-metadata-across-nest-breakouts-test
  (testing "Preprocessing a Model with a window aggregation split by nest-breakouts keeps curated stage metadata"
    (let [mp         (mt/metadata-provider)
          orders     (lib.metadata/table mp (mt/id :orders))
          model-q    (-> (lib/query mp orders)
                         (lib/breakout (-> (lib.metadata/field mp (mt/id :orders :created_at))
                                           (lib/with-temporal-bucket :month)))
                         (lib/aggregate (lib/cum-sum (lib.metadata/field mp (mt/id :orders :total)))))
          model-meta (->> (lib.metadata.result-metadata/returned-columns model-q)
                          (mapv (fn [col]
                                  (if (= (:name col) "sum")
                                    (assoc col :display-name "Running Revenue")
                                    col))))
          mp         (lib.tu/mock-metadata-provider
                      mp
                      {:cards [{:id              502
                                :type            :model
                                :name            "Running Revenue Model"
                                :database-id     (mt/id)
                                :dataset-query   model-q
                                :result-metadata model-meta}]})
          query      (lib/query mp (lib.metadata/card mp 502))]
      (is (=? [{:name "CREATED_AT", :display_name "Created At: Month"}
               {:name "sum", :display_name "Running Revenue"}]
              (qp.preprocess/query->expected-cols query))))))

(deftest ^:parallel native-model-column-drift-overlays-metadata-without-error-test
  (testing "Running a Native Model whose SQL columns were reordered, added, or removed overlays metadata by column name"
    (let [mp     (mt/metadata-provider)
          absent (symbol "nil #_\"key is not present.\"")
          mp     (lib.tu/mock-metadata-provider
                  mp
                  {:cards [{:id              503
                            :type            :model
                            :name            "Drifted Venues Native Model"
                            :database-id     (mt/id)
                            :dataset-query   (lib/native-query mp "SELECT PRICE, NAME, ID FROM VENUES LIMIT 1")
                            :result-metadata [{:name         "ID"
                                               :base_type    :type/BigInteger
                                               :display_name "Venue ID"}
                                              {:name          "NAME"
                                               :base_type     :type/Text
                                               :display_name  "Curated Venue Name"
                                               :id            (mt/id :venues :name)
                                               :semantic_type :type/Name}
                                              {:name         "REMOVED_COL"
                                               :base_type    :type/Text
                                               :display_name "Removed Column"}]}]})
          query  (lib/card->underlying-query mp (lib.metadata/card mp 503))]
      (is (=? [{:name          "PRICE"
                :display_name  "PRICE"
                :base_type     :type/Integer
                :semantic_type nil
                :id            absent}
               {:name          "NAME"
                :display_name  "Curated Venue Name"
                :base_type     :type/Text
                :semantic_type :type/Name
                :id            (mt/id :venues :name)}
               {:name          "ID"
                :display_name  "Venue ID"
                :base_type     :type/BigInteger
                :semantic_type :type/PK
                :id            absent}]
              (get-in (qp/process-query query) [:data :results_metadata :columns]))))))
