(ns metabase-enterprise.search.semantic.debug-test
  "Engine-owned diagnostic stages for the semantic search index. Mirrors the appdb coverage in
  [[metabase.search.debug-test]], but exercises [[semantic.index/diagnose-row]] directly against the
  mock-indexed pgvector test database (gated on MB_PGVECTOR_DB_URL via [[semantic.tu/once-fixture]])."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.env :as semantic.env]
   [metabase-enterprise.search.semantic.index :as semantic.index]
   [metabase-enterprise.search.semantic.settings :as semantic.settings]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.permissions.core :as perms]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(use-fixtures :once #'semantic.tu/once-fixture)

(def ^:private arctic-v2-index
  (assoc semantic.tu/mock-index :embedding-model (semantic.tu/resolved-mock-embedding-model
                                                  :model-name "Snowflake/snowflake-arctic-embed-l-v2.0")))

(defn- diagnose-row!
  ([search-context model id]
   (diagnose-row! semantic.tu/mock-index search-context model id))
  ([index search-context model id]
   (semantic.index/diagnose-row (semantic.env/get-pgvector-datasource!) index search-context model id)))

(deftest ^:synchronized semantic-diagnose-test
  (mt/with-premium-features #{:semantic-search}
    (mt/as-admin
      (semantic.tu/with-test-db! {:mode :mock-indexed}
        (let [card-id (t2/select-one-pk :model/Card :name "Dog Training Guide")
              all     {:models ["card" "dashboard" "table"] :archived? false}]
          (testing "a matching query is a candidate, with its rank among the rows the filters leave"
            (is (=? {:type :candidate :details {:distance number? :vector-rank pos-int? :within-cutoff pos-int?}}
                    (diagnose-row! (assoc all :search-string "puppy") "card" card-id))))
          (testing "a query whose embedding is beyond the cosine cutoff is not-matching"
            (is (=? {:type :not-matching :details {:max-cosine-distance 0.7 :distance number? :vector-rank pos-int? :vector-arm-rank nil}}
                    (diagnose-row! (assoc all :search-string "zzzznomatchzzz") "card" card-id))))
          (testing "the ranked search decides whether a far hit survives the floor"
            (is (=? {:type :needs-ranked-search, :details {:distance #(> % 0.7), :vector-k 10}}
                    (diagnose-row! (assoc all :search-string "zzzznomatchzzz" :vector-selection :floor)
                                   "card" card-id))))
          (testing "the index's embedding model decides whether a hit at a distance between 0.7 and 0.8 is dropped"
            ;; Chosen to sit between 0.7 and 0.8 from the embedding of "Dog Training Guide".
            (let [between [1.437 0.125 3.581 1.389]]
              (semantic.tu/with-mock-embeddings {"canine" between, "query: canine" between}
                (are [expected index rule] (=? {:type expected, :details {:distance #(< 0.7 % 0.8)}}
                                               (diagnose-row! index
                                                              (assoc all :search-string "canine" :vector-selection rule)
                                                              "card" card-id))
                  :not-matching        semantic.tu/mock-index nil
                  :not-matching        semantic.tu/mock-index :cutoff
                  :needs-ranked-search semantic.tu/mock-index :floor
                  :candidate           arctic-v2-index        nil
                  :candidate           arctic-v2-index        :cutoff
                  :needs-ranked-search arctic-v2-index        :floor))))
          (testing "excluded by a structural filter, attributed to the specific filter"
            (is (=? {:type :filtered :details {:excluded-by :models}}
                    (diagnose-row! {:models        ["dashboard"]
                                    :search-string "puppy"} "card" card-id))))
          (testing "absent from the index is missing-from-index"
            (is (=? {:type :missing-from-index}
                    (diagnose-row! (assoc all :search-string "puppy") "card" Integer/MAX_VALUE)))))))))

(deftest ^:synchronized floor-debug-endpoint-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [additional-search-engines ["semantic"]
                                       metabot-search-vector-selection :floor
                                       metabot-search-vector-k 50]
      (semantic.tu/with-test-db! {:mode :mock-indexed}
        (let [id      (t2/select-one-pk :model/Card :name "Dog Training Guide")
              request (fn [status & {:as params}]
                        (apply mt/user-http-request :crowberto :get status "search/debug"
                               :expected_result_type "card" :expected_result_id id
                               :search_engine "semantic"
                               (mapcat identity (merge {:q "zzzznomatchzzz", :context "metabot"} params))))]
          (testing "Metabot uses the configured floor and size when the request omits both"
            (is (=? {:type #(contains? #{"matched" "ranked-out"} %), :details {:vector-k 50}}
                    (request 200))))
          (is (=? {:type "not-matching"} (request 200 :context "api")))
          (is (=? {:type "ranked-out", :details {:vector-k 1}} (request 200 :vector_k 1)))
          (is (=? {:type "not-matching"} (request 200 :vector_selection "cutoff")))
          (mt/with-temporary-setting-values [metabot-search-vector-selection :cutoff]
            (is (=? {:type "not-matching"} (request 200)))
            (testing "a keyword match can survive the vector cutoff"
              (is (=? {:type "matched", :details {:distance #(> % 0.7)}}
                      (request 200 :q "Training")))))
          (is (some? (request 400 :vector_selection "other")))
          (is (some? (request 400 :vector_k 0))))))))

(defn- debug-card [id q & params]
  (apply mt/user-http-request :crowberto :get 200 "search/debug"
         :expected_result_type "card" :expected_result_id id :search_engine "semantic" :context "metabot" :q q params))

(deftest ^:synchronized semantic-debug-keyword-and-collection-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [additional-search-engines ["semantic"]]
      (semantic.tu/with-test-db! {:mode :mock-indexed}
        (let [{id :id, home :collection_id} (t2/select-one [:model/Card :id :collection_id] :name "Dog Training Guide")
              other                 (t2/select-one-pk :model/Collection :name "Cryptozoology")]
          (testing "a keyword hit survives a distant embedding"
            (is (=? {:type "matched", :details {:distance #(> % 0.7), :keyword-match? true}}
                    (debug-card id "training" :vector_selection "cutoff"))))
          (testing "the collection filter includes a hit in its own collection"
            (is (=? {:type "matched"} (debug-card id "puppy" :collection home))))
          (testing "the collection filter excludes an otherwise matching hit"
            (is (=? {:type "filtered", :details {:excluded-by "collection"}}
                    (debug-card id "puppy" :collection other)))))))))

(deftest ^:synchronized semantic-debug-keyword-arm-limit-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [additional-search-engines ["semantic"]
                                       semantic.settings/semantic-search-results-limit 1]
      (semantic.tu/with-mock-embeddings {"Shared review keyword" [1.0 0.0 0.0 0.0]
                                         "shared"                [0.0 1.0 0.0 0.0]}
        (semantic.tu/with-test-db! {:mode :mock-initialized}
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Card       {a :id}             {:name "First fixture", :collection_id collection-id}
                         :model/Card       {b :id}             {:name "Second fixture", :collection_id collection-id}]
            (let [[first-id second-id] (sort-by str [a b])]
              (semantic.tu/upsert-index!
               (for [id [a b]]
                 (assoc (first (semantic.tu/mock-documents))
                        :id id
                        :name "Shared review keyword"
                        :searchable_text "Shared review keyword"
                        :embeddable_text "Shared review keyword"
                        :collection_id collection-id
                        :legacy_input {:model "card", :id id, :collection_id collection-id})))
              (doseq [rule ["cutoff" "floor"]]
                (testing rule
                  (is (=? {:type "matched", :details {:keyword-match? true}}
                          (debug-card first-id "shared" :vector_selection rule :vector_k 1)))
                  (is (=? {:type    "ranked-out"
                           :details {:would-be-candidate? true, :keyword-match? true, :distance #(> % 0.7)}}
                          (debug-card second-id "shared" :vector_selection rule :vector_k 1))))))))))))

(deftest ^:synchronized semantic-debug-fallback-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [additional-search-engines ["semantic"]
                                       search-language "english"
                                       semantic-search-min-results-threshold 3]
      (search.tu/with-temp-index-table
        (semantic.tu/with-mock-embeddings {"Capacity planner"   [1.0 0.0 0.0 0.0]
                                           "Workforce planning" [0.0 1.0 0.0 0.0]
                                           "plann"              [1.0 0.0 0.0 0.0]}
          (semantic.tu/with-test-db! {:mode :mock-initialized}
            (mt/with-temp [:model/Collection {collection-id :id} {}
                           :model/Card {planner-id :id :as planner} {:name "Capacity planner", :collection_id collection-id}
                           :model/Card {id :id :as planning} {:name "Workforce planning", :collection_id collection-id}]
              (search.tu/index-labelled-documents! {:planner planner, :planning planning}
                                                   {:planner planner-id, :planning id})
              (semantic.tu/upsert-index!
               (for [{:keys [id name collection_id]} [planner planning]]
                 {:model "card", :id id, :name name, :searchable_text name, :embeddable_text name
                  :archived false, :collection_id collection_id
                  :legacy_input {:model "card", :id id, :name name, :collection_id collection_id}}))
              (let [params   [:q "plann" :search_engine "semantic" :models ["card"] :vector_selection "cutoff"]
                    diagnose (fn [context & page]
                               (apply mt/user-http-request :crowberto :get 200 "search/debug"
                                      :expected_result_id id :expected_result_type "card" :context context
                                      (concat params page)))]
                (is (some #(= id (:id %)) (:data (apply mt/user-http-request :crowberto :get 200 "search"
                                                        :context "api" params))))
                (is (=? {:type "matched", :details {:distance #(> % 0.7)}} (diagnose "api")))
                (is (=? {:type "ranked-out"} (diagnose "api" :limit 1 :offset 2)))
                (is (=? {:type "not-matching"} (diagnose "metabot")))))))))))

(deftest ^:synchronized nested-collection-debug-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [additional-search-engines ["semantic"]]
      (search.tu/with-temp-index-table
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (mt/with-temp [:model/Collection {root :id} {}
                         :model/Collection {parent :id} {:location (str "/" root "/")}]
            (let [{id :id, child :collection_id} (t2/select-one :model/Card :name "Dog Training Guide")
                  params [:q "puppy" :context "metabot" :collection parent :search_engine "semantic" :models ["card"]]]
              (t2/update! :model/Collection :id child {:location (str "/" root "/" parent "/")})
              (is (some #(= id (:id %)) (:data (apply mt/user-http-request :crowberto :get 200 "search" params))))
              (is (=? {:type "matched"}
                      (apply mt/user-http-request :crowberto :get 200 "search/debug"
                             :expected_result_id id :expected_result_type "card" params))))))))))

(deftest ^:synchronized semantic-debug-archived-read-only-test
  (mt/with-premium-features #{:semantic-search}
    (mt/with-temporary-setting-values [additional-search-engines ["semantic"]]
      (semantic.tu/with-test-db! {:mode :mock-indexed}
        (let [coll (t2/select-one :model/Collection :name "Archived Animals")
              id   (t2/select-one-pk :model/Card :name "Cat Behavior Study")]
          (mt/with-non-admin-groups-no-collection-perms coll
            (mt/with-temp [:model/PermissionsGroup           group {}
                           :model/PermissionsGroupMembership _     {:user_id  (mt/user->id :rasta)
                                                                    :group_id (:id group)}]
              (perms/grant-collection-read-permissions! group (:id coll))
              (is (=? {:type "not-permitted", :details {:excluded-by "permissions"}}
                      (debug-card id "feline" :archived true :models ["dashboard"]
                                  :for_user_id (mt/user->id :rasta)))))))))))

(deftest ^:synchronized semantic-not-permitted-test
  (testing "permissions are checked before structural filters, so an unreadable row reports :permissions even when
            a structural filter would also drop it"
    (mt/with-premium-features #{:semantic-search}
      (semantic.tu/with-test-db! {:mode :mock-indexed}
        (let [{card-id :id coll-id :collection_id} (t2/select-one [:model/Card :id :collection_id]
                                                                  :name "Dog Training Guide")]
          (mt/with-non-admin-groups-no-collection-perms (t2/select-one :model/Collection :id coll-id)
            (mt/with-test-user :rasta
              ;; :models ["dashboard"] would also exclude this card structurally; permission denial must win.
              (is (=? {:type :filtered :details {:excluded-by :permissions}}
                      (diagnose-row! {:models ["dashboard"] :search-string "puppy"} "card" card-id))))))))))

(deftest ^:synchronized semantic-diagnose-vector-limit-test
  (mt/with-premium-features #{:semantic-search}
    (mt/as-admin
      (semantic.tu/with-mock-embeddings {"Dog Training Guide"  [1.0 0.0 0.0 0.0]
                                         "Bird Watching Tips" [1.0 0.0 0.0 0.0]
                                         "puppy"              [1.0 0.0 0.0 0.0]}
        (semantic.tu/with-test-db! {:mode :mock-indexed}
          (mt/with-temporary-setting-values [semantic.settings/semantic-search-results-limit 1]
            (let [dog-id  (t2/select-one-pk :model/Card :name "Dog Training Guide")
                  bird-id (t2/select-one-pk :model/Card :name "Bird Watching Tips")
                  context {:models        ["card"]
                           :archived?     false
                           :search-string "puppy"
                           :vector-search {:strategy :brute-force}}
                  [first-id second-id] (sort-by str [dog-id bird-id])]
              (is (=? {:vector-rank 1, :vector-arm-rank 1, :vector-results-limit 1}
                      (:details (diagnose-row! context "card" first-id))))
              (is (=? {:vector-rank 2, :vector-arm-rank nil, :vector-results-limit 1}
                      (:details (diagnose-row! context "card" second-id)))))))))))
