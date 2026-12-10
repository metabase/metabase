(ns metabase-enterprise.sandbox.upgraded-sandbox-writes-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase-enterprise.stale.impl :as stale]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.native-query-snippets.models.native-query-snippet :as native-query-snippet]
   [metabase.queries.core :as queries]
   [metabase.queries.models.card :as queries.card]
   [metabase.queries.test-util :as queries.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (java.time LocalDate OffsetDateTime)))

(set! *warn-on-reflection* true)

(defn- convert!
  [group]
  (let [original (:card_id (met/sandbox-of group))]
    (met/convert-sandboxes!)
    (is (queries/sandbox-question? (t2/select-one :model/Card :id (:card_id (met/sandbox-of group)))))
    original))

(defn- with-upgraded-sandbox!
  [policy-query f]
  (mt/with-temp [:model/Collection other-collection {}]
    (met/do-with-gtaps-for-user!
     (constantly {:gtaps {:venues {:query policy-query}}, :old-shape? true})
     :rasta
     (fn [group]
       (let [original (convert! group)]
         (met/with-writer! [other-collection]
           (fn [writer]
             (f {:group group, :original original, :writer writer, :other-collection other-collection}))))))))

(defn- api-venues-col
  [col-name]
  (let [{:keys [id base_type]} (t2/select-one [:model/Field :id :base_type] :table_id (mt/id :venues) :name col-name)]
    {:id             id
     :name           col-name
     :display_name   col-name
     :base_type      base_type
     :effective_type base_type
     :field_ref      [:field id nil]
     :table_id       (mt/id :venues)
     :source         :fields}))

(defn- check-card-writes!
  [writer card-id other-collection expected]
  (doseq [[action method status body]
          [["edit the query"           :put    200 {:dataset_query (queries.tu/price-venues-columns-query 2)}]
           ["edit the result metadata" :put    200 {:result_metadata (mapv api-venues-col ["ID" "NAME" "LATITUDE" "PRICE"])}]
           ["edit the result metadata so that its types no longer match the Table"
            :put 200 {:result_metadata [(assoc (api-venues-col "ID") :base_type "type/Text" :effective_type "type/Text")]}]
           ["move"                     :put    200 {:collection_id (:id other-collection)}]
           ["archive"                  :put    200 {:archived true}]
           ["delete"                   :delete 204 nil]]]
    (testing action
      (if body
        (mt/user-http-request writer method status (str "card/" card-id) body)
        (mt/user-http-request writer method status (str "card/" card-id)))
      (is (= expected (met/sandboxed-venues)))))
  (is (not (t2/exists? :model/Card :id card-id))))

(deftest non-admin-writes-a-former-sandbox-card-test
  (testing "a non-admin edits, moves, archives and deletes the Card a sandbox read before its upgrade"
    (met/in-db-copy!
     (fn []
       (with-upgraded-sandbox! (queries.tu/price-venues-columns-query 1)
         (fn [{:keys [original writer other-collection]}]
           (let [expected (met/sandboxed-venues)]
             (is (= 22 (count (:rows expected))))
             (check-card-writes! writer original other-collection expected))))))))

(deftest non-admin-writes-a-question-a-former-sandbox-card-was-built-on-test
  (testing "a non-admin edits, moves, archives and deletes the question the sandbox's card was built on"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card source {:dataset_query (queries.tu/price-venues-columns-query 1)}]
         (with-upgraded-sandbox! (queries.tu/card-query (:id source))
           (fn [{:keys [writer other-collection]}]
             (let [expected (met/sandboxed-venues)]
               (is (= 22 (count (:rows expected))))
               (check-card-writes! writer (:id source) other-collection expected)))))))))

(deftest non-admin-deletes-a-dashboard-holding-a-former-sandbox-card-test
  (testing "a source question moved onto a Dashboard goes with it, and the sandbox is unaffected"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card      source    {:dataset_query (queries.tu/price-venues-columns-query 1)}
                      :model/Dashboard dashboard {}]
         (with-upgraded-sandbox! (queries.tu/card-query (:id source))
           (fn [{:keys [original writer]}]
             (let [expected (met/sandboxed-venues)]
               (doseq [card-id [original (:id source)]]
                 (mt/user-http-request writer :put 200 (str "card/" card-id) {:dashboard_id (:id dashboard)})
                 (is (= expected (met/sandboxed-venues))))
               (mt/user-http-request writer :delete 204 (str "dashboard/" (:id dashboard)))
               (is (not (t2/exists? :model/Card :id [:in [original (:id source)]])))
               (is (= expected (met/sandboxed-venues)))))))))))

(deftest non-admin-deletes-a-document-holding-a-former-sandbox-card-test
  (testing "a source question in a Document goes with it, and the sandbox is unaffected"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card     source   {:dataset_query (queries.tu/price-venues-columns-query 1)}
                      :model/Document document {}]
         (with-upgraded-sandbox! (queries.tu/card-query (:id source))
           (fn [{:keys [original writer]}]
             (let [expected (met/sandboxed-venues)]
               (mt/with-current-user (:id writer)
                 (queries.card/update-cards! [{:id original :document_id (:id document)}
                                              {:id (:id source) :document_id (:id document)}]))
               (is (= expected (met/sandboxed-venues)))
               (mt/user-http-request writer :put 200 (str "document/" (:id document)) {:archived true})
               (mt/user-http-request writer :delete 204 (str "document/" (:id document)))
               (is (not (t2/exists? :model/Card :id [:in [original (:id source)]])))
               (is (= expected (met/sandboxed-venues)))))))))))

(defn- snippet-query
  [snippet-name]
  (lib/native-query (mt/metadata-provider) (format "SELECT * FROM VENUES WHERE {{snippet: %s}}" snippet-name)))

(deftest non-admin-writes-a-snippet-a-former-sandbox-card-used-test
  (testing "a non-admin edits, renames and archives the snippets the sandbox's card used, nested ones too"
    (met/in-db-copy!
     (fn []
       ;; the write function, unlike a plain insert, stores the nested snippet's tag on the outer snippet
       (let [inner-name    (mt/random-name)
             [inner outer] (native-query-snippet/create-snippets!
                            [{:name inner-name, :content "ID < 3", :creator_id (mt/user->id :crowberto)}
                             {:name       (mt/random-name)
                              :content    (format "{{snippet: %s}}" inner-name)
                              :creator_id (mt/user->id :crowberto)}])]
         (with-upgraded-sandbox! (snippet-query (:name outer))
           (fn [{:keys [writer]}]
             (let [expected (met/sandboxed-venues)]
               (is (= 2 (count (:rows expected))))
               (doseq [[action snippet changes] [["edit the nested snippet" inner {:content "1 = 1"}]
                                                 ["edit the snippet"        outer {:content "ID < 10"}]
                                                 ["rename the snippet"      outer {:name (mt/random-name)}]
                                                 ["archive the snippet"     outer {:archived true}]]]
                 (testing action
                   (mt/user-http-request writer :put 200 (str "native-query-snippet/" (:id snippet)) changes)
                   (is (= expected (met/sandboxed-venues)))))))))))))

(defn- price-above [n]
  (lib/filter (queries.tu/venues-query) (lib/> (lib.metadata/field (mt/metadata-provider) (mt/id :venues :price)) n)))

(defn- segment-query [segment-id]
  (lib/filter (queries.tu/venues-query) (lib.metadata/segment (mt/metadata-provider) segment-id)))

(deftest non-admin-writes-a-segment-a-former-sandbox-card-used-test
  (testing "a non-admin edits and archives the Segments the sandbox's card used, nested ones too"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Segment inner {:table_id (mt/id :venues), :definition (price-above 3)}
                      :model/Segment outer {:table_id (mt/id :venues), :definition (segment-query (:id inner))}]
         (with-upgraded-sandbox! (segment-query (:id outer))
           (fn [{:keys [writer]}]
             (let [expected (met/sandboxed-venues)]
               (is (= 6 (count (:rows expected))))
               (doseq [[action segment changes] [["edit the nested segment" inner {:definition (price-above 1)}]
                                                 ["edit the segment"        outer {:definition (price-above 2)}]
                                                 ["archive the segment"     outer {:archived true}]]]
                 (testing action
                   (mt/user-http-request writer :put 200 (str "segment/" (:id segment))
                                         (assoc changes :revision_message "Changed"))
                   (is (= expected (met/sandboxed-venues)))))))))))))

(defn- sum-of-price-where [segment-id]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (queries.tu/venues-query)
                   (lib/sum-where (lib.metadata/field mp (mt/id :venues :price))
                                  (lib.metadata/segment mp segment-id)))))

(defn- sum-of-latitude []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (queries.tu/venues-query) (lib/sum (lib.metadata/field mp (mt/id :venues :latitude))))))

(defn- ids-with-measure-above
  [measure-id]
  (let [mp         (mt/metadata-provider)
        aggregated (-> (queries.tu/venues-query)
                       (lib/aggregate (lib.metadata/measure mp measure-id))
                       (lib/breakout (lib.metadata/field mp (mt/id :venues :id))))
        measure    (m/find-first #(:is-aggregation (lib/display-info aggregated %)) (lib/returned-columns aggregated))
        stage-2    (lib/append-stage aggregated)
        measure-2  (m/find-first #(= (lib/display-name stage-2 %) (lib/display-name aggregated measure))
                                 (lib/filterable-columns stage-2))]
    (lib/filter stage-2 (lib/> measure-2 2))))

(deftest non-admin-writes-a-measure-a-former-sandbox-card-used-test
  (testing "a non-admin edits and archives the Measure the sandbox's card used, and the Segment the Measure used"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Segment segment {:table_id (mt/id :venues), :definition (price-above 2)}
                      :model/Measure measure {:definition (sum-of-price-where (:id segment))}]
         (with-upgraded-sandbox! (ids-with-measure-above (:id measure))
           (fn [{:keys [writer]}]
             (let [expected (met/sandboxed-venues)]
               (is (seq (:rows expected)))
               (doseq [[action endpoint changes] [["edit the segment of the measure" (str "segment/" (:id segment))
                                                   {:definition (price-above 3)}]
                                                  ["edit the measure"                (str "measure/" (:id measure))
                                                   {:definition (sum-of-latitude)}]
                                                  ["archive the measure"             (str "measure/" (:id measure))
                                                   {:archived true}]]]
                 (testing action
                   (mt/user-http-request writer :put 200 endpoint (assoc changes :revision_message "Changed"))
                   (is (= expected (met/sandboxed-venues)))))))))))))

(deftest non-admin-run-of-a-former-sandbox-card-writes-its-metadata-test
  (testing "a non-admin's run of a native question the sandbox read, whose stored metadata has drifted, stores its
           metadata, and the sandbox is unaffected"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card source {:dataset_query   (lib/native-query (mt/metadata-provider)
                                                                             "SELECT ID, NAME FROM VENUES WHERE PRICE = 1")
                                          :result_metadata [{:name "ID", :display_name "ID", :base_type :type/BigInteger}]}]
         (with-upgraded-sandbox! (queries.tu/card-query (:id source))
           (fn [{:keys [writer]}]
             (let [expected (met/sandboxed-venues)]
               (is (= ["ID"] (:cols expected)))
               (mt/user-http-request writer :post 202 (format "card/%d/query" (:id source)))
               (is (= ["ID" "NAME"] (mapv :name (t2/select-one-fn :result_metadata :model/Card :id (:id source)))))
               (is (= expected (met/sandboxed-venues)))))))))))

(deftest non-admin-archives-a-collection-of-former-sandbox-cards-test
  (testing "a non-admin archives the Collection that holds what the sandbox read before, and an admin deletes it"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card source {:dataset_query (queries.tu/price-venues-columns-query 1)}]
         (with-upgraded-sandbox! (queries.tu/card-query (:id source))
           (fn [{:keys [original writer other-collection]}]
             (let [expected (met/sandboxed-venues)]
               (doseq [card-id [original (:id source)]]
                 (mt/user-http-request writer :put 200 (str "card/" card-id) {:collection_id (:id other-collection)}))
               (mt/user-http-request writer :put 200 (str "collection/" (:id other-collection)) {:archived true})
               (is (= expected (met/sandboxed-venues)))
               (mt/with-current-user (mt/user->id :crowberto)
                 (collection/delete-collections! [(:id other-collection)]))
               (is (not (t2/exists? :model/Card :id [:in [original (:id source)]])))
               (is (= expected (met/sandboxed-venues)))))))))))

(defn- stale-card-ids [collection-ids]
  (into #{} (map :id) (:rows (stale/find-candidates {:collection-ids collection-ids
                                                     :cutoff-date    (.minusMonths (LocalDate/now) 6)
                                                     :limit          100
                                                     :offset         0
                                                     :sort-column    :name
                                                     :sort-direction :asc}))))

(deftest former-sandbox-card-is-stale-content-test
  (testing "the Card a sandbox read before its upgrade can be stale, and the sandbox's own questions cannot"
    (met/in-db-copy!
     (fn []
       (with-upgraded-sandbox! (queries.tu/price-venues-columns-query 1)
         (fn [{:keys [group original]}]
           (let [copy-id (:card_id (met/sandbox-of group))]
             (t2/update! :model/Card :id [:in [original copy-id]] {:last_used_at (.minusMonths (OffsetDateTime/now) 7)})
             (is (contains? (stale-card-ids #{nil}) original))
             (is (not (contains? (stale-card-ids :all) copy-id)))
             (is (not (contains? (stale-card-ids #{(:collection_id (t2/select-one :model/Card :id copy-id))})
                                 copy-id))))))))))
