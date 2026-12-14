(ns metabase.search.options-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.search.config :as search.config]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private params
  {:current-user-id       1
   :is-superuser?         true
   :is-impersonated-user? false
   :is-sandboxed-user?    false
   :is-routed-user?       false
   :models                #{"card" "dashboard"}
   :search-string         "bird"})

(deftest context-shape-test
  (let [ctx (search.impl/search-context
             (assoc params :filters {:creator-id #{1}, :id #{2}}
                    :models #{"card"}
                    :vector-search {:strategy :brute-force, :explain? false}))]
    (is (= {:creator-id #{1}, :id #{2}} (:filters ctx)))
    (is (= {:strategy :brute-force, :explain? false} (:vector-search ctx)))
    (is (= [false false false]
           ((juxt :is-impersonated-user? :is-sandboxed-user? :is-routed-user?) ctx)))
    (is (not-any? #(contains? ctx %) [:is-data-analyst? :model-ancestors? :created-by :ids]))
    (is (mr/validate search.config/SearchContext ctx))))

(deftest empty-options-test
  (let [ctx (search.impl/search-context
             (assoc params :filters {:creator-id #{}, :created-at nil}
                    :vector-search {} :search-native-query false))]
    (is (= {} (:filters ctx)))
    (is (not (contains? ctx :vector-search)))
    (is (not (contains? ctx :search-native-query)))))

(deftest restriction-flags-required-test
  (mu/disable-enforcement
    (doseq [flag [:is-impersonated-user? :is-sandboxed-user? :is-routed-user?]
            value [nil :missing]]
      (is (thrown? AssertionError
                   (search.impl/search-context (if (= value :missing)
                                                 (dissoc params flag)
                                                 (assoc params flag value))))))))

(deftest restriction-flags-are-preserved-test
  (doseq [flag [:is-impersonated-user? :is-sandboxed-user? :is-routed-user?]]
    (let [ctx (search.impl/search-context (assoc params flag true))]
      (is (true? (get ctx flag)))
      (is (= [flag] (filter #(true? (get ctx %))
                            [:is-impersonated-user? :is-sandboxed-user? :is-routed-user?]))))))

(defn do-with-filter-fixture!
  "Call a test runner with search options, expected hits, and matching index rows for every registered filter."
  [thunk]
  (search.tu/with-appdb-search-if-available-otherwise-legacy
    (binding [search.ingestion/*force-sync* true]
      (let [search-term   (mt/random-name)
            query-term    (mt/random-name)
            first-date    #t "2023-05-04T10:30Z[UTC]"
            second-date   (t/plus first-date (t/days 1))
            revision-date (t/plus second-date (t/days 1))
            creator       (mt/user->id :rasta)
            other-creator (mt/user->id :crowberto)
            db-id         (mt/id)]
        (mt/with-temp [:model/Database {other-db-id :id} {}
                       :model/Collection {collection-id :id} {}
                       :model/Collection {other-collection-id :id} {}
                       :model/Card {first-id :id} {:name          search-term
                                                   :collection_id collection-id
                                                   :creator_id    creator
                                                   :created_at    first-date
                                                   :updated_at    second-date
                                                   :display       :table
                                                   :dataset_query (lib/native-query
                                                                   (lib-be/application-database-metadata-provider db-id)
                                                                   (str "select '" query-term "'"))}
                       :model/Card {second-id :id} {:name          search-term
                                                    :collection_id other-collection-id
                                                    :creator_id    other-creator
                                                    :created_at    second-date
                                                    :updated_at    second-date
                                                    :display       :bar
                                                    :dataset_query (lib/native-query
                                                                    (lib-be/application-database-metadata-provider
                                                                     other-db-id)
                                                                    "select 2")}
                       :model/Card {archived-id :id} {:name search-term}]
          (mt/user-http-request :crowberto :put 200 (str "card/" archived-id) {:archived true})
          (doseq [[id user-id timestamp] [[first-id creator first-date] [second-id other-creator revision-date]]]
            (t2/insert! :model/Revision {:model     "Card"
                                         :model_id  id
                                         :user_id   user-id
                                         :timestamp timestamp
                                         :object    {}}))
          (mt/with-verified! {:card [first-id]}
            (mt/with-premium-features #{:content-verification}
              (search/reindex! {:async? false, :in-place? true})
              (let [cases {:archived       {:options {:archived? true}, :expected #{archived-id}}
                           :native-query   {:options  {:search-native-query true, :search-string query-term}
                                            :expected #{first-id}}
                           :collection-id  {:value collection-id, :expected #{first-id}}
                           :created-at     {:value "2023-05-04", :expected #{first-id}}
                           :creator-id     {:value #{creator}, :expected #{first-id}}
                           :database-id    {:value db-id, :expected #{first-id}}
                           :id             {:value #{first-id}, :expected #{first-id}}
                           :last-edited-at {:value "2023-05-04", :expected #{first-id}}
                           :last-editor-id {:value #{creator}, :expected #{first-id}}
                           :verified       {:value true, :expected #{first-id}}
                           :curated        {:value true, :expected #{first-id}}
                           :display-type   {:value #{"table"}, :expected #{first-id}}}]
                (thunk
                 {:cases          cases
                  :base
                  (assoc params :current-user-id other-creator :search-string search-term :models #{"card"})
                  :boundary-cases (into [[[:last-edited-at "2023-05-06"]
                                          {:options {:filters {:last-edited-at "2023-05-06"}}, :expected #{second-id}}]]
                                        (for [k [:created-at :last-edited-at]
                                              value ["2023-05-04~" "2023-05-04T10:30:00~"]]
                                          [[k value] {:options {:filters {k value}}, :expected #{second-id}}]))
                  :rows           [{:model            "card"
                                    :model_id         (str first-id)
                                    :collection_id    collection-id
                                    :creator_id       creator
                                    :last_editor_id   creator
                                    :database_id      db-id
                                    :archived         false
                                    :verified         true
                                    :curated          true
                                    :display_type     "table"
                                    :model_created_at first-date
                                    :model_updated_at second-date
                                    :last_edited_at   first-date
                                    :name             search-term
                                    :native-content   query-term}
                                   {:model            "card"
                                    :model_id         (str second-id)
                                    :collection_id    other-collection-id
                                    :creator_id       other-creator
                                    :last_editor_id   other-creator
                                    :database_id      other-db-id
                                    :archived         false
                                    :verified         false
                                    :curated          false
                                    :display_type     "bar"
                                    :model_created_at second-date
                                    :model_updated_at second-date
                                    :last_edited_at   revision-date
                                    :name             search-term
                                    :native-content   "select 2"}
                                   {:model            "card"
                                    :model_id         (str archived-id)
                                    :collection_id    nil
                                    :creator_id       other-creator
                                    :last_editor_id   other-creator
                                    :database_id      db-id
                                    :archived         true
                                    :verified         false
                                    :curated          false
                                    :display_type     "table"
                                    :model_created_at first-date
                                    :model_updated_at first-date
                                    :name             search-term
                                    :native-content   "select 3"}]})))))))))

(defn filter-options
  "Search options for one case from the shared filter fixture."
  [filter-key {:keys [value options]}]
  (or options {:filters {filter-key value}}))

(deftest registered-filters-narrow-results-test
  (do-with-filter-fixture!
   (fn [{:keys [cases boundary-cases base rows]}]
     (is (= (set (keys search.config/filters)) (set (keys cases))))
     (doseq [engine (filter search.engine/supported-engine? [:search.engine/appdb :search.engine/in-place])]
       (let [run-search (fn [options]
                          (->> (search/search (search.impl/search-context
                                               (merge base {:search-engine engine} options)))
                               :data (map :id) set))]
         (is (= (into #{} (comp (remove :archived) (map (comp parse-long :model_id))) rows)
                (run-search {})))
         (doseq [[filter-key {:keys [expected], :as filter-case}] (concat cases boundary-cases)]
           (testing (str engine " " filter-key)
             (is (= expected (run-search (filter-options filter-key filter-case)))))))))))

(deftest database-filter-scopes-tables-test
  (search.tu/with-appdb-search-if-available-otherwise-legacy
    (let [search-term (mt/random-name)]
      (mt/with-temp [:model/Database {first-db :id} {}
                     :model/Database {second-db :id} {}
                     :model/Table {first-table :id} {:db_id first-db, :name search-term}
                     :model/Table _ {:db_id second-db, :name search-term}]
        (search/reindex! {:async? false, :in-place? true})
        (mt/with-test-user :crowberto
          (doseq [engine (filter search.engine/supported-engine? [:search.engine/appdb :search.engine/in-place])]
            (testing (str engine)
              (let [ctx (search.impl/search-context
                         (assoc params :current-user-id (mt/user->id :crowberto)
                                :search-string search-term :search-engine engine
                                :models #{"table"} :filters {:database-id first-db}))]
                (is (= #{first-table} (into #{} (map :id) (:data (search/search ctx)))))))))))))

(deftest id-filter-supports-available-models-test
  (do-with-filter-fixture!
   (fn [{:keys [cases base]}]
     (let [id-case (:id cases)]
       (doseq [engine (filter search.engine/supported-engine? [:search.engine/appdb :search.engine/in-place])]
         (testing (str engine)
           (let [ctx (search.impl/search-context
                      (merge base (filter-options :id id-case)
                             {:search-engine engine, :calculate-available-models? true}))
                 response (search/search ctx)]
             (is (= (:expected id-case) (into #{} (map :id) (:data response))))
             (is (= #{"card"} (:available_models response))))))))))
