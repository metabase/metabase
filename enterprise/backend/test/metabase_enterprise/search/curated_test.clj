(ns metabase-enterprise.search.curated-test
  (:require
   [clojure.test :refer :all]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest curated-filter-follows-remote-sync-test
  (testing "the curated filter returns an item that is only in an official collection while remote sync is off, and
           not while it is on, as the frontend stops showing the collection as official then (BOT-2955)"
    (mt/with-premium-features #{:official-collections :remote-sync}
      (search.tu/with-appdb-search-if-available-without-fallback
        (mt/with-temp [:model/Collection {official :id} {:authority_level "official"}
                       :model/Collection {synced :id}   {:location "/" :is_remote_synced true}
                       :model/Card       _              {:name "bot2955 official" :collection_id official}
                       :model/Card       _              {:name "bot2955 synced" :collection_id synced}
                       :model/Card       _              {:name "bot2955 plain"}]
          (let [curated (fn []
                          ;; the index stores whether an item is curated, so it changes only on reindex
                          (search/reindex! {:async? false :in-place? true})
                          (into #{} (map :name) (search.tu/search-results "bot2955" {:curated true})))]
            (testing "with remote sync off"
              (mt/with-temporary-setting-values [git-sync-url nil]
                (is (= #{"bot2955 official" "bot2955 synced"} (curated)))))
            (testing "with remote sync on"
              (mt/with-temporary-setting-values [git-sync-url "https://github.com/test/repo.git"]
                (is (= #{"bot2955 synced"} (curated)))))))))))
