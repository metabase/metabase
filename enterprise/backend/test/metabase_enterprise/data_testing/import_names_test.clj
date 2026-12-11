(ns metabase-enterprise.data-testing.import-names-test
  "An import writes tests whose names another test of the same card holds: the instance it comes from may hold them."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.models.card-test :as card-test]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- refusal
  "The status code and error code of the refusal that `thunk` throws, or that the exception it throws wraps; the
  message when none has them; nil when `thunk` throws none."
  [thunk]
  (try
    (thunk)
    nil
    (catch clojure.lang.ExceptionInfo e
      (or (some #(not-empty (select-keys (ex-data %) [:status-code :error-code]))
                (take-while some? (iterate ex-cause e)))
          {:message (ex-message e)}))))

(def ^:private taken
  {:status-code 400 :error-code "card-test.duplicate-name"})

(defn- names-on
  "The names of the tests of the card `card-id`, sorted."
  [card-id]
  (sort (t2/select-fn-vec :name :model/CardTest :card_id card-id)))

(defn- names-of
  "The names of the card tests with `ids`, in that order."
  [ids]
  (mapv #(t2/select-one-fn :name :model/CardTest :id %) ids))

(deftest serdes-load-writes-tests-that-share-a-name-test
  (mt/with-premium-features #{:transforms-testing :serialization}
    (mt/with-temp [:model/Card {card-x :id} {:dataset_query (data-testing.test-util/table-query :venues)}
                   :model/Card {card-y :id} {:dataset_query (data-testing.test-util/table-query :venues)}]
      (mt/with-model-cleanup [:model/CardTest]
        (let [row     (fn [card-id test-name]
                        {:card_id card-id :creator_id (mt/user->id :crowberto) :name test-name
                         :inputs [] :expectations []})
              [a b]   (card-test/create-card-tests! [(row card-x "A") (row card-x "B")])
              [p q]   (card-test/create-card-tests! [(row card-y "P") (row card-y "Q")])
              [ea eb ep eq] (mapv #(ts/extract-one "CardTest" (:id %)) [a b p q])
              load!   #(refusal (fn [] (serdes.load/load-metabase! (ts/ingestion-in-memory %))))]
          (testing "premise: each test is exported"
            (is (= ["A" "B" "P" "Q"] (mapv :name [ea eb ep eq]))))
          (testing "a user's rename of B to A is refused"
            (is (= taken (refusal #(card-test/update-card-tests! [{:id (:id b) :name "A"}]))))
            (is (= ["A" "B"] (names-on card-x))))
          (testing "a load that renames B to A writes it"
            (is (nil? (load! [(assoc eb :name "A")])))
            (is (= ["A" "A"] (names-on card-x))))
          (testing "a load of two new tests of the card, both named A, writes both"
            (is (nil? (load! [(assoc ea :entity_id (u/generate-nano-id))
                              (assoc ea :entity_id (u/generate-nano-id))])))
            (is (= ["A" "A" "A" "A"] (names-on card-x))))
          (testing "a load that swaps the names of two tests writes both"
            (is (nil? (load! [(assoc ep :name "Q") (assoc eq :name "P")])))
            (is (= ["Q" "P"] (names-of [(:id p) (:id q)])))))))))

(defn- set-yaml-key
  "`yaml` with the top-level key `k` set to `value`."
  [yaml k value]
  (str/replace yaml (re-pattern (str "(?m)^" k ": .*$")) (str k ": " value)))

(deftest remote-sync-pull-writes-tests-that-share-a-name-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-premium-features #{:remote-sync :transforms-testing}
        (mt/with-model-cleanup [:model/Card :model/CardTest]
          (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                         :model/Card       card-x {:name "Card X" :collection_id (:id synced)}
                         :model/Card       card-y {:name "Card Y" :collection_id (:id synced)}
                         :model/CardTest   a      {:card_id (:id card-x) :name "A"}
                         :model/CardTest   b      {:card_id (:id card-x) :name "B"}
                         :model/CardTest   p      {:card_id (:id card-y) :name "P"}
                         :model/CardTest   q      {:card_id (:id card-y) :name "Q"}]
            (let [{v1 :version}     (remote-sync.tu/push! url nil)
                  [pa pb pp pq]     (mapv #(remote-sync.tu/entity-path! url "main" %) [a b p q])
                  _                 (is (every? some? [pa pb pp pq]) "the push wrote each test's file")
                  [ya yb yp yq]     (mapv #(remote-sync.tu/read-file! url "main" %) [pa pb pp pq])
                  new-path          (str/replace pa #"[^/]+\.yaml$" "new_a.yaml")]
              (testing "a user's rename of B to A is refused"
                (is (= taken (refusal #(card-test/update-card-tests! [{:id (:id b) :name "A"}]))))
                (is (= ["A" "B"] (names-on (:id card-x)))))
              (testing "a pull that renames B to A, adds a test of the card named A, and swaps P and Q writes them all"
                (remote-sync.tu/commit! url "main"
                                        {pb       (set-yaml-key yb "name" "A")
                                         new-path (set-yaml-key ya "entity_id" (u/generate-nano-id))
                                         pp       (set-yaml-key yp "name" "Q")
                                         pq       (set-yaml-key yq "name" "P")})
                (is (=? {:status :success :outcome {:kind "pulled" :count 4}} (remote-sync.tu/pull! url v1)))
                (is (= ["A" "A" "A"] (names-on (:id card-x))))
                (is (= ["Q" "P"] (names-of [(:id p) (:id q)])))))))))))
