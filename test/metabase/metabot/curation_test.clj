(ns metabase.metabot.curation-test
  (:require
   [clojure.test :refer :all]
   [metabase.collections.models.collection :as collection]
   [metabase.content-verification.models.moderation-review :as moderation-review]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.curation :as metabot.curation]
   [metabase.queries.models.card :as card]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.search.core :as search]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouse-schema.models.table-user-settings :as table-user-settings]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private curation-features
  "The features the verified, official, remote-synced, and Library curation signals are gated on; the index precomputes
  `curated` without a gate, so the two agree only while the features are active."
  #{:content-verification :official-collections :remote-sync :library})

(use-fixtures :each (fn [thunk] (mt/with-additional-premium-features curation-features (thunk))))

(deftest curated-ids-consistent-with-index-test
  (testing "curated-ids reads the same verdict from source-of-truth tables that the search index
            precomputes from the specs, so the two definitions stay consistent (BOT-1570)"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-model-cleanup [:model/Card :model/Dashboard :model/Table :model/Database :model/Collection]
        (let [[{db :id}] (database/create-databases! [(mt/with-temp-defaults :model/Database)])
              [{off :id}] (collection/create-collections! [{:name (mt/random-name) :authority_level "official"}])
              [{pt :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "curationfixture published" :active true
                                                                                                                              :data_layer :final})])
              _ (table-user-settings/create-table-user-settings! [{:table_id pt :is_published true}])
              [{it :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "curationfixture ingested" :active true
                                                                                                                              :data_authority :ingested})])
              [{xt :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "curationfixture plaintable" :active true})])
              [{ult :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "curationfixture unpublishedlib" :active true
                                                                                                                               :data_layer :final})])
              mp                           (mt/metadata-provider)
              query                        (lib/query mp (lib.metadata/table mp (mt/id :venues)))
              [{vq :id} {oq :id} {pq :id}] (card/create-cards!
                                            [{:name                   "curationfixture verified"
                                              :creator_id             (mt/user->id :rasta)
                                              :database_id            (mt/id)
                                              :display                :table
                                              :visualization_settings {}
                                              :dataset_query          query}
                                             {:name                   "curationfixture official"
                                              :collection_id          off
                                              :creator_id             (mt/user->id :rasta)
                                              :database_id            (mt/id)
                                              :display                :table
                                              :visualization_settings {}
                                              :dataset_query          query}
                                             {:name                   "curationfixture plain"
                                              :creator_id             (mt/user->id :rasta)
                                              :database_id            (mt/id)
                                              :display                :table
                                              :visualization_settings {}
                                              :dataset_query          query}])]
          (moderation-review/create-moderation-reviews! [{:moderated_item_id   vq
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :crowberto)
                                                          :status              "verified"}])
          ;; re-ingest the now-verified card so the index reflects it
          (search/update! (t2/select-one :model/Card :id vq) true)
          (let [items    [["card" vq] ["card" oq] ["card" pq]
                          ["table" pt] ["table" it] ["table" xt] ["table" ult]]
                source   (metabot.curation/curated-ids items)
                ;; the index-derived verdict, read back off search results (which now carry :curated)
                indexed  (into #{} (comp (filter :curated) (map (juxt :model :id)))
                               (search.tu/search-results "curationfixture"))
                ->strs   #(into #{} (map (fn [[m id]] [m (str id)])) %)]
            (is (= #{["card" vq] ["card" oq] ["table" pt]} source)
                "source-of-truth marks verified/official cards and published-final tables curated")
            (is (= (->strs source) (->strs indexed))
                "source-of-truth agrees with the index's precomputed curated column")))))))

(deftest curated-ids-parity-with-search-filter-under-remote-sync-test
  (testing "curated-ids agrees with `search :curated true` about official and remote-synced cards whether remote sync is
            on or off, and counts the official card only while it is off (BOT-2955)"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-model-cleanup [:model/Card :model/Collection]
        (let [[{off :id}] (collection/create-collections! [{:name (mt/random-name) :authority_level "official"}])
              [{syn :id}] (collection/create-collections! [{:name (mt/random-name) :is_remote_synced true}])
              mp          (mt/metadata-provider)
              card        (fn [card-name collection-id]
                            {:name                   card-name
                             :collection_id          collection-id
                             :creator_id             (mt/user->id :rasta)
                             :database_id            (mt/id)
                             :display                :table
                             :visualization_settings {}
                             :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :venues)))})
              [{oq :id} {sq :id}] (card/create-cards! [(card "rsparityfixture official" off)
                                                       (card "rsparityfixture synced" syn)])
              curated     (fn []
                            ;; the index stores whether an item is curated, so it changes only on reindex
                            (search/reindex! {:async? false :in-place? true})
                            {:source  (metabot.curation/curated-ids [["card" oq] ["card" sq]])
                             :indexed (into #{} (map (juxt :model :id))
                                            (search.tu/search-results "rsparityfixture" {:curated true}))})]
          (doseq [[remote-sync-enabled? expected] [[false #{["card" oq] ["card" sq]}]
                                                   [true  #{["card" sq]}]]]
            (testing (str "remote sync enabled: " remote-sync-enabled?)
              (mt/with-dynamic-fn-redefs [remote-sync/enabled? (constantly remote-sync-enabled?)]
                (is (= {:source expected, :indexed expected}
                       (curated)))))))))))

(deftest curated-ids-parity-with-search-filter-test
  (testing "curated-ids agrees with `search :curated true` over every model it recognizes, in more than one batch,
            and on the rows search excludes (archived, hidden, document-owned)"
    (search.tu/with-appdb-search-if-available-without-fallback
      (mt/with-model-cleanup [:model/Card :model/Dashboard :model/Table :model/Database :model/Collection]
        (let [[{db :id}] (database/create-databases! [(mt/with-temp-defaults :model/Database)])
              [{off :id}] (collection/create-collections! [{:name (mt/random-name) :authority_level "official"}])
              [{lib :id}] (collection/create-collections! [{:type "library-metrics" :name "fixturelibcoll two"}])
              [{syn :id}] (collection/create-collections! [{:name (mt/random-name) :is_remote_synced true}])
              [{od :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "parityfixture official dashboard" :collection_id off})])
              [{sd :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "parityfixture synced dashboard" :collection_id syn})])
              [{pd :id}] (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at) {:name "parityfixture plain dashboard"})])
              [{pt :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "parityfixture published" :active true
                                                                                                                              :data_layer :final})])
              [{st :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "parityfixture staged" :active true
                                                                                                                              :data_layer :internal})])
              _ (table-user-settings/create-table-user-settings! [{:table_id pt :is_published true} {:table_id st :is_published true}])
              [{it :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "parityfixture ingested" :active true
                                                                                                                              :data_authority :ingested})])
              [{ht :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "parityfixture hidden" :active true
                                                                                                                              :data_layer :hidden :data_authority :ingested})])
              [{xt :id}] (table/create-tables! [(merge (dissoc (mt/with-temp-defaults :model/Table) :created_at :updated_at) {:db_id db :name "parityfixture plaintable" :active true})])
              mp     (mt/metadata-provider)
              query  (lib/query mp (lib.metadata/table mp (mt/id :venues)))
              metric (lib/aggregate query (lib/count))
              [{vq :id} {oq :id} {aq :id} {lm :id} {om :id} {pm :id} {sq :id}]
              (card/create-cards!
               [{:name                   "parityfixture verified question"
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          query}
                {:name                   "parityfixture official question"
                 :collection_id          off
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          query}
                {:name                   "parityfixture archived official"
                 :collection_id          off
                 :archived               true
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          query}
                {:name                   "parityfixture library metric"
                 :type                   :metric
                 :collection_id          lib
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          metric}
                {:name                   "parityfixture official metric"
                 :type                   :metric
                 :collection_id          off
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          metric}
                {:name                   "parityfixture plain metric"
                 :type                   :metric
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          metric}
                {:name                   "parityfixture synced question"
                 :collection_id          syn
                 :creator_id             (mt/user->id :rasta)
                 :database_id            (mt/id)
                 :display                :table
                 :visualization_settings {}
                 :dataset_query          query}])]
          (moderation-review/create-moderation-reviews! [{:moderated_item_id   vq
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :crowberto)
                                                          :status              "verified"}])
          (search/update! (t2/select-one :model/Card :id vq) true)
          (let [items   [["card" vq] ["card" oq] ["card" aq] ["metric" lm] ["metric" om] ["metric" pm] ["card" sq]
                         ["dashboard" od] ["dashboard" pd] ["dashboard" sd]
                         ["table" pt] ["table" st] ["table" it] ["table" ht] ["table" xt]
                         ;; a duplicate id is judged once and returned once
                         ["card" vq]]
                source  (with-redefs [metabot.curation/curation-batch-size 2]
                          (metabot.curation/curated-ids items))
                indexed (into #{} (comp (filter :curated) (map (juxt :model :id)))
                              (search.tu/search-results "parityfixture"))
                ->strs  #(into #{} (map (fn [[m id]] [m (str id)])) %)]
            (is (= #{["card" vq] ["card" oq] ["metric" lm] ["metric" om] ["card" sq] ["dashboard" od] ["dashboard" sd]
                     ["table" pt]}
                   source))
            (is (= (->strs source) (->strs indexed))
                "source-of-truth agrees with the index's precomputed curated column")))))))

(deftest curated-ids-table-publication-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table {published :id} {:db_id db :active true :data_layer :final}
                 :model/TableUserSettings _ {:table_id published :is_published true}
                 :model/Table {unpublished :id} {:db_id db :active true :data_layer :final}
                 :model/TableUserSettings _ {:table_id unpublished :is_published false}
                 :model/Table {no-settings :id} {:db_id db :active true :data_layer :final}]
    (testing "only Table with published settings is curated"
      (is (= #{["table" published]}
             (metabot.curation/curated-ids [["table" published] ["table" unpublished] ["table" no-settings]]))))
    (testing "signals carry boolean is_published"
      (is (= {published true, unpublished false, no-settings false}
             (into {}
                   (map (fn [[id signals]] [id (:is_published signals)]))
                   (#'metabot.curation/table-curation-signals [published unpublished no-settings])))))))

(defn- card-in-child-of-root!
  "Create a root Collection, a Collection in it and a Card in that one, returning `[root-id card-id]`."
  [root-attrs]
  (let [mp            (mt/metadata-provider)
        [{root :id}]  (collection/create-collections! [(merge {:name (mt/random-name)} root-attrs)])
        [{child :id}] (collection/create-collections! [{:name (mt/random-name) :location (format "/%d/" root)}])
        [{card :id}]  (card/create-cards! [{:name                   "curationfixture nested"
                                            :collection_id          child
                                            :creator_id             (mt/user->id :rasta)
                                            :database_id            (mt/id)
                                            :display                :table
                                            :visualization_settings {}
                                            :dataset_query          (lib/query mp (lib.metadata/table mp (mt/id :venues)))}])]
    [root card]))

(deftest curated-ids-nested-cards-statement-count-test
  (testing "Cards in Collections under fresh roots read the types of the roots in as many statements for 2 roots as for 6"
    (mt/with-model-cleanup [:model/Card :model/Collection]
      (let [counted (fn [n]
                      (let [items (vec (for [_ (range n)]
                                         ["card" (second (card-in-child-of-root! {}))]))]
                        (t2/with-call-count [call-count]
                          (is (= #{} (metabot.curation/curated-ids items)))
                          (call-count))))]
        (counted 1)
        (is (= (counted 2) (counted 6)))))))

(deftest curated-ids-follow-root-type-change-test
  (testing "a Card under a root Collection is curated right after the root becomes a Library"
    (mt/with-model-cleanup [:model/Card :model/Collection]
      (let [[root card] (card-in-child-of-root! {})]
        (is (= #{} (metabot.curation/curated-ids [["card" card]])))
        (t2/update! :model/Collection :id root {:type "library-metrics"})
        (is (= #{["card" card]} (metabot.curation/curated-ids [["card" card]])))))))

(deftest ^:parallel doctor-is-exempt-from-curation-test
  (let [metabot {:use_verified_content true}]
    (testing "the doctor's tools and its search reach content that is not curated"
      (is (false? (metabot.curation/curated-only? metabot :doctor)))
      (is (false? (metabot.curation/curated-search? metabot "doctor"))))
    (testing "the other exempt profiles still search only curated content"
      (is (false? (metabot.curation/curated-only? metabot :sql)))
      (is (true? (metabot.curation/curated-search? metabot "sql"))))
    (testing "a profile that is not exempt reaches only curated content"
      (is (true? (metabot.curation/curated-only? metabot :internal)))
      (is (true? (metabot.curation/curated-search? metabot "internal"))))
    (testing "without use_verified_content, nothing is limited"
      (is (false? (metabot.curation/curated-search? {} "internal"))))))
