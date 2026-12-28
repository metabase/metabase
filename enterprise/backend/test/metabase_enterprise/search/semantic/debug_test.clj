(ns metabase-enterprise.search.semantic.debug-test
  "Engine-owned diagnostic stages for the semantic search index. Mirrors the appdb coverage in
  [[metabase.search.debug-test]], but exercises [[semantic.index/diagnose-row]] directly against the
  mock-indexed pgvector test database (gated on MB_PGVECTOR_DB_URL via [[semantic.tu/once-fixture]])."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.search.semantic.env :as semantic.env]
   [metabase-enterprise.search.semantic.index :as semantic.index]
   [metabase-enterprise.search.semantic.test-util :as semantic.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(use-fixtures :once #'semantic.tu/once-fixture)

(defn- diagnose-row! [search-context model id]
  (semantic.index/diagnose-row (semantic.env/get-pgvector-datasource!) semantic.tu/mock-index search-context model id))

(deftest ^:synchronized semantic-diagnose-test
  (mt/with-premium-features #{:semantic-search}
    (mt/as-admin
      (semantic.tu/with-test-db! {:mode :mock-indexed}
        (let [card-id (t2/select-one-pk :model/Card :name "Dog Training Guide")
              all     {:models ["card" "dashboard" "table"] :archived? false}]
          (testing "a matching query is a candidate"
            (is (=? {:type :candidate}
                    (diagnose-row! (assoc all :search-string "puppy") "card" card-id))))
          (testing "a query whose embedding is beyond the cosine cutoff is not-matching"
            (is (=? {:type :not-matching :details {:max-cosine-distance 0.7 :distance number?}}
                    (diagnose-row! (assoc all :search-string "zzzznomatchzzz") "card" card-id))))
          (testing "the index's embedding model decides whether a hit at a distance between 0.7 and 0.8 is dropped"
            (semantic.tu/with-mock-embeddings {"canine" [1.437 0.125 3.581 1.389]}
              (are [expected model-name] (=? {:type expected, :details {:distance #(< 0.7 % 0.8)}}
                                             (semantic.index/diagnose-row
                                              (semantic.env/get-pgvector-datasource!)
                                              (assoc semantic.tu/mock-index :embedding-model
                                                     (semantic.tu/resolved-mock-embedding-model :model-name model-name))
                                              (assoc all :search-string "canine") "card" card-id))
                :not-matching "model"
                :candidate    "Snowflake/snowflake-arctic-embed-l-v2.0")))
          (testing "excluded by a structural filter, attributed to the specific filter"
            (is (=? {:type :filtered :details {:excluded-by :models}}
                    (diagnose-row! {:models ["dashboard"] :search-string "puppy"} "card" card-id))))
          (testing "absent from the index is missing-from-index"
            (is (=? {:type :missing-from-index}
                    (diagnose-row! (assoc all :search-string "puppy") "card" Integer/MAX_VALUE)))))))))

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
