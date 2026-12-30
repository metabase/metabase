(ns metabase-enterprise.sandbox.sandbox-question-integrity-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.sandbox.test-util :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.core :as queries]
   [metabase.queries.test-util :as queries.tu]
   [metabase.request.core :as request]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private refused
  {:status "failed", :error_type "bad-configuration", :row_count 0})

(deftest unconverted-sandbox-is-not-enforced-test
  (testing "a sandbox whose card is an ordinary question, which the upgrade has not converted, fails every query of its
           group on its table, before and after a non-admin edits that question"
    (met/in-db-copy!
     (fn []
       (met/do-with-gtaps-for-user!
        (constantly {:gtaps {:venues {:query (queries.tu/price-venues-columns-query 1)}}, :old-shape? true})
        :rasta
        (fn [group]
          (let [card-id (:card_id (met/sandbox-of group))]
            (is (not (queries/sandbox-question? (t2/select-one :model/Card :id card-id))))
            (is (= refused (met/sandboxed-venues)))
            (met/with-writer! []
              (fn [writer]
                (mt/user-http-request writer :put 200 (str "card/" card-id) {:dataset_query (queries.tu/price-venues-columns-query 2)})
                (is (= refused (met/sandboxed-venues)))))
            (testing "control: once converted, the sandbox is enforced"
              (met/convert-sandboxes!)
              (mt/with-test-user :rasta
                (is (= 59 (count (:rows (met/sandboxed-venues))))))))))))))

(deftest converted-sandbox-is-enforced-test
  (testing "the test helpers give a sandbox its own sandbox questions, which are enforced"
    (met/in-db-copy!
     (fn []
       (met/do-with-gtaps-for-user!
        (constantly {:gtaps {:venues {:query (queries.tu/price-venues-columns-query 1)}}})
        :rasta
        (fn [group]
          (let [{card-id :card_id, sandbox-id :id} (met/sandbox-of group)]
            (is (=? {:sandbox_id sandbox-id} (t2/select-one :model/Card :id card-id)))
            (is (= 22 (count (:rows (met/sandboxed-venues))))))))))))

(deftest admin-cannot-change-the-query-of-a-sandbox-question-test
  (testing "an admin's PUT /api/card on a sandbox question cannot point it at an ordinary question, so a non-admin's
           edit of that question does not change the sandboxed user's rows"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card source {:dataset_query (queries.tu/price-venues-columns-query 1)}]
         (met/do-with-gtaps-for-user!
          (constantly {:gtaps {:venues {:query (queries.tu/price-venues-columns-query 1)}}})
          :rasta
          (fn [group]
            (let [top-id (:card_id (met/sandbox-of group))
                  before (met/sandboxed-venues)]
              (is (= 22 (count (:rows before))))
              (mt/user-http-request :crowberto :put 400 (str "card/" top-id)
                                    {:dataset_query (queries.tu/card-query (:id source))})
              (met/with-writer! []
                (fn [writer]
                  (mt/user-http-request writer :put 200 (str "card/" (:id source)) {:dataset_query (queries.tu/price-venues-columns-query 2)})
                  (is (= before (met/sandboxed-venues)))))))))))))

(deftest delete-of-a-sandbox-snapshot-is-refused-test
  (testing "DELETE /api/card/:id refuses every Card that a sandbox owns, not only the sandbox's top question"
    (mt/with-premium-features #{:sandboxes}
      (mt/with-model-cleanup [:model/Card]
        (met/with-gtaps! {:gtaps {:venues {}}}
          (let [sandbox-id (t2/select-one-pk :model/Sandbox :group_id (:id &group) :table_id (mt/id :venues))
                mp         (mt/metadata-provider)
                x          (:id (mt/user-http-request
                                 :crowberto :post 200 "card"
                                 {:name                   (mt/random-name)
                                  :display                :table
                                  :visualization_settings {}
                                  :dataset_query          (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                      (lib/= (lib.metadata/field mp (mt/id :venues :price)) 1))}))
                snapshot   (:id (first (:questions (mt/user-http-request :crowberto :post 200 "mt/gtap/copy" {:card_ids [x]}))))
                _          (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) {:query (queries.tu/card-query snapshot)})
                top        (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id)
                venues     #(count (:rows (met/sandboxed-venues)))]
            (testing "premise: the sandbox owns its top question and the snapshot that the top question reads"
              (is (= #{top snapshot} (t2/select-pks-set :model/Card :sandbox_id sandbox-id)))
              (is (= 22 (venues))))
            (testing "control: deleting the top question is refused"
              (mt/user-http-request :crowberto :delete 400 (str "card/" top))
              (is (t2/exists? :model/Card :id top)))
            (testing "deleting the snapshot is refused, and the group keeps its rows"
              (mt/user-http-request :crowberto :delete 400 (str "card/" snapshot))
              (is (t2/exists? :model/Card :id snapshot))
              (is (= 22 (venues))))
            (testing "deleting the sandbox deletes its sandbox questions"
              (mt/user-http-request :crowberto :delete 204 (str "mt/gtap/" sandbox-id))
              (is (not (t2/exists? :model/Card :id [:in [top snapshot]]))))))))))

(deftest ordinary-card-cannot-read-a-sandbox-question-test
  (testing "an admin cannot save an ordinary card whose query reads a sandbox question"
    (mt/with-premium-features #{:sandboxes}
      (mt/with-model-cleanup [:model/Card]
        (met/with-gtaps! {:gtaps {:venues {}}}
          (let [sandbox-id (t2/select-one-pk :model/Sandbox :group_id (:id &group) :table_id (mt/id :venues))
                mp         (mt/metadata-provider)
                venues     (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                card       (fn [query] {:name                   (mt/random-name)
                                        :display                :table
                                        :visualization_settings {}
                                        :dataset_query          query})
                x          (:id (mt/user-http-request :crowberto :post 200 "card" (card venues)))
                snapshot   (:id (first (:questions (mt/user-http-request :crowberto :post 200 "mt/gtap/copy" {:card_ids [x]}))))
                _          (testing "control: a sandbox question that reads a sandbox question is saved through its sandbox"
                             (mt/user-http-request :crowberto :put 200 (str "mt/gtap/" sandbox-id) {:query (queries.tu/card-query snapshot)}))
                top        (t2/select-one-fn :card_id :model/Sandbox :id sandbox-id)
                cards      (t2/count :model/Card)]
            (testing "POST /api/card"
              (doseq [id [top snapshot]]
                (is (= "A sandbox question cannot be used here."
                       (mt/user-http-request :crowberto :post 400 "card" (card (queries.tu/card-query id))))))
              (is (= cards (t2/count :model/Card))))
            (testing "PUT /api/card/:id"
              (mt/user-http-request :crowberto :put 400 (str "card/" x) {:dataset_query (queries.tu/card-query top)})
              (is (empty? (lib/all-source-card-ids (lib/query mp (t2/select-one-fn :dataset_query :model/Card :id x))))))))))))

(defn- with-top-query!
  "Writes `query` into the top sandbox question of the sandbox of `group` with no check, as a write path that skipped
  the card checks would."
  [group query]
  (t2/update! :model/Card :id (:card_id (met/sandbox-of group)) {:dataset_query query}))

(deftest query-time-refuses-what-a-sandbox-does-not-own-test
  (testing "a sandbox whose sandbox questions read something other than sandbox questions it owns fails closed"
    (met/in-db-copy!
     (fn []
       (mt/with-temp [:model/Card    ordinary {:dataset_query (queries.tu/price-venues-columns-query 1)}
                      :model/Segment segment  {:table_id   (mt/id :venues)
                                               :definition (let [mp (mt/metadata-provider)]
                                                             (lib/filter (queries.tu/venues-query)
                                                                         (lib/= (lib.metadata/field mp (mt/id :venues :price)) 1)))}]
         (met/do-with-gtaps-for-user!
          (constantly {:gtaps {:venues {:query (queries.tu/price-venues-columns-query 1)}}})
          :rasta
          (fn [group]
            (is (= 22 (count (:rows (met/sandboxed-venues)))))
            (testing "an ordinary question"
              (with-top-query! group (queries.tu/card-query (:id ordinary)))
              (is (= refused (met/sandboxed-venues))))
            (testing "a sandbox question of no sandbox"
              (let [{[copy] :copies} (request/as-admin (queries/copy-questions! [(:id ordinary)] nil))]
                (with-top-query! group (queries.tu/card-query (:id copy)))
                (is (= refused (met/sandboxed-venues)))))
            (testing "a segment"
              (with-top-query! group (let [mp (mt/metadata-provider)]
                                       (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                           (lib/filter (lib.metadata/segment mp (:id segment))))))
              (is (= refused (met/sandboxed-venues))))
            (testing "a snippet"
              (mt/with-temp [:model/NativeQuerySnippet snippet {:name (mt/random-name) :content "PRICE = 1"}]
                (with-top-query! group (lib/native-query (mt/metadata-provider)
                                                         (format "SELECT * FROM VENUES WHERE {{snippet: %s}}"
                                                                 (:name snippet))))
                (is (= #{(:id snippet)} (lib/all-template-tag-snippet-ids (t2/select-one-fn :dataset_query :model/Card
                                                                                            :id (:card_id (met/sandbox-of group))))))
                (is (= refused (met/sandboxed-venues)))))
            (testing "control: its own query again is enforced"
              (with-top-query! group (queries.tu/price-venues-columns-query 1))
              (is (= 22 (count (:rows (met/sandboxed-venues)))))))))))))
