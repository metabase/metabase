(ns metabase-enterprise.search.curated-test
  (:require
   [clojure.test :refer :all]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest curated-follows-remote-sync-test
  (testing "an item only in an official collection is curated while remote sync is off, and not while it is on, as the
           frontend stops showing the collection as official then. Turning remote sync on or off needs no reindex
           (BOT-2955)"
    (mt/with-premium-features #{:official-collections :remote-sync}
      (search.tu/with-appdb-search-if-available-without-fallback
        (mt/with-temp [:model/Collection {official :id} {:authority_level "official"}
                       :model/Collection {synced :id}   {:location "/" :is_remote_synced true}
                       :model/Card       _              {:name "bot2955 official" :collection_id official}
                       :model/Card       _              {:name "bot2955 synced" :collection_id synced}
                       :model/Card       _              {:name "bot2955 plain"}]
          (search/reindex! {:async? false :in-place? true})
          (let [curated-flags (fn [ctx]
                                (into {} (map (juxt :name :curated)) (search.tu/search-results "bot2955" ctx)))]
            (testing "with remote sync off"
              (mt/with-temporary-setting-values [git-sync-url nil]
                (is (= {"bot2955 official" true, "bot2955 synced" true, "bot2955 plain" false}
                       (curated-flags {})))
                (is (= {"bot2955 official" true, "bot2955 synced" true}
                       (curated-flags {:curated true})))))
            (testing "with remote sync on"
              (mt/with-temporary-setting-values [git-sync-url "https://github.com/test/repo.git"]
                (is (= {"bot2955 official" false, "bot2955 synced" true, "bot2955 plain" false}
                       (curated-flags {})))
                (is (= {"bot2955 synced" true}
                       (curated-flags {:curated true})))))))))))
