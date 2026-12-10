(ns metabase.collections.curation-test
  (:require
   [clojure.test :refer :all]
   [metabase.collections.curation :as collections.curation]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- curated?
  "[[collections.curation/curated?]] of `signals` while remote sync is off."
  [signals]
  (collections.curation/curated? signals {:remote-sync-enabled? false}))

(deftest curated?-test
  (testing "verified card/dashboard is curated"
    (is (curated? {:model "card" :verified true}))
    (is (curated? {:model "dashboard" :verified true})))
  (testing "official-collection content is curated"
    (is (curated? {:model "card" :official_collection true})))
  (testing "remote-synced collection content is curated"
    (is (curated? {:model "card" :is_remote_synced true}))
    (is (curated? {:model "dashboard" :is_remote_synced true})))
  (testing "plain content is not curated"
    (is (not (curated? {:model "card"})))
    (is (not (curated? {:model "table"}))))
  (testing "non-table library content is always curated"
    (is (curated? {:model "metric" :root_collection_type "library-metrics"}))
    (is (curated? {:model "segment" :root_collection_type "library"})))
  (testing "published tables count only when at the final data layer (BOT-1536)"
    (is (curated? {:model "table" :is_published true :data_layer "final"}))
    (is (not (curated? {:model "table" :is_published true :data_layer "internal"})))
    (is (not (curated? {:model "table" :is_published true :data_layer "hidden"}))))
  (testing "a table's data authority doesn't make it curated (BOT-2735)"
    (is (not (curated? {:model "table", :data_authority "authoritative", :data_layer "final"}))))
  (testing "text signals are normalized whether keyword or string"
    (is (curated? {:model "table" :is_published true :data_layer :final}))
    (is (curated? {:model :metric :root_collection_type :library-metrics})))
  (testing "boolean signals are coerced — only true/1 count, not numeric 0 (DB driver quirk)"
    (is (curated? {:model "card" :verified 1}))
    (is (curated? {:model "card" :official_collection 1}))
    (is (curated? {:model "card" :is_remote_synced 1}))
    (is (not (curated? {:model "card" :verified 0})))
    (is (not (curated? {:model "card" :official_collection 0})))
    (is (not (curated? {:model "card" :is_remote_synced 0})))
    (is (not (curated? {:model "table" :is_published 0 :data_layer "final"})))))

(def ^:private official-signals
  "Signals of each kind of collection-housed content, by name, whose curation depends on remote sync."
  {:official          {:model "card" :official_collection true}
   :official-verified {:model "card" :official_collection true :verified true}
   :official-synced   {:model "card" :official_collection true :is_remote_synced true}
   :official-library  {:model "card" :official_collection true :root_collection_type "library-metrics"}})

(deftest ^:parallel curated?-remote-sync-test
  (testing "while remote sync is on, an official collection doesn't make content curated, as the frontend stops showing
           it as official, but its other signals still do (BOT-2955)"
    (is (= {:official false, :official-verified true, :official-synced true, :official-library true}
           (update-vals official-signals
                        #(collections.curation/curated? % {:remote-sync-enabled? true}))))))

(deftest curated-honeysql-matches-curated?-test
  (testing "curated-honeysql gives the verdict of curated? under each remote sync setting"
    (doseq [remote-sync-enabled? [false true]
            :let [opts {:remote-sync-enabled? remote-sync-enabled?}]]
      (testing (str "remote sync enabled: " remote-sync-enabled?)
        (is (= (update-vals official-signals #(collections.curation/curated? % opts))
               (update-vals official-signals
                            (fn [signals]
                              ;; a row comes back only when the signals are curated
                              (some? (t2/query-one {:select [[[:inline 1] :one]]
                                                    :where  (collections.curation/curated-honeysql signals opts)}))))))))))
