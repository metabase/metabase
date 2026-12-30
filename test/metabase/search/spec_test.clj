(ns metabase.search.spec-test
  (:require
   [clojure.test :refer :all]
   [metabase.models.resolution :as models.resolution]
   [metabase.revisions.sql :as revisions.sql]
   [metabase.search.spec :as search.spec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel test-qualify-column
  (is (= [:table.column :column] (#'search.spec/qualify-column :table :column)))
  (is (= :qualified.column (#'search.spec/qualify-column :table :qualified.column)))
  (is (= [:table.column :alias] (#'search.spec/qualify-column :table [:column :alias])))
  (is (= [:qualified.column :alias] (#'search.spec/qualify-column :table [:qualified.column :alias]))))

(deftest ^:parallel test-qualify-columns
  (is (= [[:table.column :column]
          :qualified.column
          [:table.column :alias]
          [:qualified.column :alias]]
         (search.spec/qualify-columns :table
                                      [:column
                                       :qualified.column
                                       [:column :alias]
                                       [:qualified.column :alias]]))))

(deftest ^:parallel test-has-table?
  (is (#'search.spec/has-table? :table :table.column))
  (is (not (#'search.spec/has-table? :table :column)))
  (is (#'search.spec/has-table? nil :column))
  (is (not (#'search.spec/has-table? nil :table.column)))
  (is (not (#'search.spec/has-table? :table :qualified.column))))

(def ^:private example-spec
  {:model        :model/MadeUp
   :attrs        {:collection-id true
                  :db-id         :this.db_id
                  :table-id      :related.table_id}
   :search-terms [:this.name :description]
   :render-terms {:related-field [:lower :related.field]
                  :funky-field   [:now]}})

(deftest ^:parallel test-find-fields
  (is (= {:this    #{:name :description :collection_id :db_id}
          :related #{:field :table_id}}
         (#'search.spec/find-fields example-spec))))

(deftest ^:parallel replace-qualification-test
  (is (= :column (#'search.spec/replace-qualification :column :table :sable)))
  (is (= :sable.column (#'search.spec/replace-qualification :table.column :table :sable)))
  (is (= :table.column (#'search.spec/replace-qualification :table.column :cable :sable)))
  (is (= [:and :c.x [:or :c.y [:= [:now] :b.z :c.xx]]]
         (#'search.spec/replace-qualification [:and :a.x [:or :a.y [:= [:now] :b.z :a.xx]]] :a :c))))

(deftest ^:parallel search-model-hooks-test
  ;; TODO replace real specs with frozen test ones once things have stabilized
  (is (= #:model{:Card             #{{:search-model "card",
                                      :fields       #{:id
                                                      :description
                                                      :archived
                                                      :archived_directly
                                                      :collection_position
                                                      :collection_id
                                                      :creator_id
                                                      :dashboard_id
                                                      :database_id
                                                      :dataset_query
                                                      :display
                                                      :document_id
                                                      :last_used_at
                                                      :name
                                                      :query_type
                                                      :type
                                                      :view_count
                                                      :created_at
                                                      :updated_at},
                                      :where        [:= :updated.id :this.id]}},
                 :Collection       #{{:search-model "card",
                                      :fields       #{:authority_level :is_remote_synced :name :namespace :type :location},
                                      :where        [:= :updated.id :this.collection_id]}},
                 :Revision         #{{:search-model "card",
                                      :fields       #{:user_id :timestamp},
                                      :where        [:and
                                                     [:= :updated.model_id :this.id]
                                                     [:= :updated.model "Card"]
                                                     (revisions.sql/newest-revision-clause :updated "Card" :this.id)]}},
                 :ModerationReview #{{:search-model "card",
                                      :fields       #{:status},
                                      :where        [:and
                                                     [:= :updated.moderated_item_type "card"]
                                                     [:= :updated.moderated_item_id :this.id]
                                                     [:= :updated.most_recent true]]}}
                 ;; Disabled for performance reasons, see spec for :model/Card
                 #_#_:DashboardCard    #{{:search-model "card"
                                          :fields       nil
                                          :where        [:= :updated.card_id :this.id]}}}
         (#'search.spec/search-model-hooks (search.spec/search-model-spec "card")))))

(deftest ^:parallel search-model-hooks-test-2
  ;; TODO replace real specs with frozen test ones once things have stabilized
  (is (= #:model{:Table      #{{:search-model "segment",
                                :fields       #{:db_id :description :display_name :name :schema}
                                :where        [:= :updated.id :this.table_id]}
                               {:search-model "table",
                                :fields
                                #{:active :description :schema :name :id :db_id :initial_sync_status :display_name
                                  :view_count :created_at :updated_at
                                  :data_layer}
                                :where        [:= :updated.id :this.id]}},
                 :TableUserSettings #{{:search-model "segment"
                                       :fields       #{:collection_id :is_published}
                                       :where        [:= :updated.table_id :this.table_id]}
                                      {:search-model "table"
                                       :fields       #{:collection_id :is_published}
                                       :where        [:= :updated.table_id :this.id]}}
                 :Database   #{{:search-model "table"
                                :fields #{:name :router_database_id}
                                :where [:= :updated.id :this.db_id]}}
                 :Segment    #{{:search-model "segment"
                                :fields       #{:description :archived :table_id :name :id :updated_at :creator_id}
                                :where        [:= :updated.id :this.id]}}
                 :Collection #{{:search-model "collection"
                                :fields       #{:authority_level :archived :description :name :type :id
                                                :archived_directly :location :namespace :created_at}
                                :where        [:= :updated.id :this.id]}
                               {:search-model "table"
                                :fields       #{:authority_level :name :type :location}
                                :where        [:and [:= :settings.is_published true] [:= :updated.id :settings.collection_id]]}
                               {:search-model "segment"
                                :fields       #{:location :type}
                                :where        [:and [:= :table_settings.is_published true] [:= :updated.id :table_settings.collection_id]]}}}
         (#'search.spec/merge-hooks
          [(#'search.spec/search-model-hooks (search.spec/search-model-spec "table"))
           (#'search.spec/search-model-hooks (search.spec/search-model-spec "segment"))
           (#'search.spec/search-model-hooks (search.spec/search-model-spec "collection"))]))))

(deftest ^:parallel measure-parent-table-hooks-test
  (testing "a measure is reindexed when its parent table or its collection changes"
    (is (= #:model{:Table      #{{:search-model "measure"
                                  :fields       #{:db_id
                                                  :description
                                                  :display_name
                                                  :name
                                                  :schema}
                                  :where        [:= :updated.id :this.table_id]}}
                   :Collection #{{:search-model "measure"
                                  :fields       #{:location :type}
                                  :where        [:and [:= :table_settings.is_published true] [:= :updated.id :table_settings.collection_id]]}}
                   :TableUserSettings #{{:search-model "measure"
                                         :fields       #{:collection_id :is_published}
                                         :where        [:= :updated.table_id :this.table_id]}}}
           (select-keys (#'search.spec/merge-hooks [(#'search.spec/search-model-hooks (search.spec/search-model-spec "measure"))])
                        [:model/Table :model/Collection :model/TableUserSettings])))))

(deftest ^:parallel search-models-to-update-test
  (is (= #{}
         (search.spec/search-models-to-update (t2/instance :model/Database {}))))
  (is (= #{["table" [:= 123 :this.db_id]]
           ["database" [:= 123 :this.id]]}
         (search.spec/search-models-to-update (t2/instance :model/Database {:id 123 :name "databass"}))))
  (is (= #{["measure" [:= 321 :this.table_id]]
           ["segment" [:= 321 :this.table_id]]
           ["table" [:= 321 :this.id]]}
         (search.spec/search-models-to-update (t2/instance :model/Table {:id 321 :name "turn-tables"})))))

(deftest ^:parallel search-index-model-test
  (testing "All the required models, but Revision and QueryAction, which publish no lifecycle event, have a search spec or derive :search/indexed\n"
    ;; TODO restore hooks to ModelIndex when toucan issue is resolved
    (let [expected-models (keys (dissoc (#'search.spec/model-hooks) :model/ModelIndex :model/ModelIndexValue :model/Revision :model/QueryAction))
          ;; Some models have submodels, so absorb those too
          expected-models (into (set expected-models) (mapcat descendants) expected-models)
          spec-models     (keys (methods search.spec/spec))
          actual-models   (-> (set (descendants :search/indexed))
                              (into (mapcat #(cons % (descendants %))) spec-models)
                              (disj :model/ModelIndexValue))]
      (doseq [em (sort-by name expected-models)]
        (testing (str "- " em)
          (is (actual-models em))))
      (testing "... and nothing else does"
        (is (empty? (sort-by name (remove expected-models actual-models))))))))

(deftest ^:parallel model-hooks-are-cached-test
  ;; The first call resolves lazily loaded models, which registers more spec methods and changes the cache key.
  (search.spec/model-hooks)
  (is (identical? (search.spec/model-hooks) (search.spec/model-hooks))))

(deftest ^:synchronized model-hooks-cache-invalidates-on-spec-redefinition-test
  (testing "replacing a spec method invalidates the cached model-hooks"
    (let [spec-multifn search.spec/spec
          _            (search.spec/model-hooks)
          warm         (search.spec/model-hooks)
          original     (get-method spec-multifn :model/Card)]
      (is (identical? warm (search.spec/model-hooks)))
      (try
        (.addMethod ^clojure.lang.MultiFn spec-multifn
                    :model/Card
                    (fn [model]
                      (update-in (original model) ["card" :render-terms] assoc :cache-probe :cache_probe)))
        (is (contains? (->> (get (search.spec/model-hooks) :model/Card)
                            (filter #(= "card" (:search-model %)))
                            first
                            :fields)
                       :cache_probe))
        (finally
          (.addMethod ^clojure.lang.MultiFn spec-multifn :model/Card original))))))

(deftest ^:parallel search-models-match-declared-spec-names-test
  (is (= (set search.spec/search-models)
         (set (keys (models.resolution/spec-entries-by-name search.spec/spec)))))
  (is (apply distinct? search.spec/search-models)))

(deftest every-search-model-has-valid-spec-test
  (doseq [search-model search.spec/search-models]
    (testing search-model
      (let [spec (search.spec/search-model-spec search-model)]
        (is (= search-model (:name spec)))
        (is (contains? (search.spec/spec (:model spec)) search-model))
        (is (nil? (search.spec/validate-spec! spec)))))))

(deftest ^:parallel index-version-hash-test
  (testing "index-version-hash returns a consistent value"
    (let [hash1 (search.spec/index-version-hash)
          hash2 (search.spec/index-version-hash)]
      (is (string? hash1))
      (is (= 64 (count hash1)) "SHA-256 hex string should be 64 characters")
      (is (= hash1 hash2) "Hash should be deterministic"))))

(deftest ^:parallel index-version-hash-follows-specs-test
  (let [specs (search.spec/specifications)]
    (testing "the hash is stable across computations and map orders"
      (is (= (#'search.spec/compute-index-version-hash specs)
             (#'search.spec/compute-index-version-hash specs)
             (#'search.spec/compute-index-version-hash (into (sorted-map-by #(compare %2 %1)) specs))))
      (is (= (#'search.spec/compute-index-version-hash specs) (search.spec/index-version-hash))))
    (testing "the hash changes when an attribute of a spec changes"
      (is (not= (#'search.spec/compute-index-version-hash specs)
                (#'search.spec/compute-index-version-hash (assoc-in specs ["card" :attrs :archived] false)))))
    (testing "the hash changes when a function of a spec is replaced by another one"
      (is (not= (#'search.spec/compute-index-version-hash specs)
                (#'search.spec/compute-index-version-hash
                 (assoc-in specs ["database" :search-terms :name] str)))))
    (testing "a function is identified by its qualified name"
      (is (= "metabase.search.spec/explode-camel-case" (#'search.spec/canonicalize search.spec/explode-camel-case))))
    (testing "an anonymous function is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"anonymous function"
                            (#'search.spec/canonicalize (fn [x] x)))))))

(deftest ^:parallel collection-location-columns-test
  (let [columns (into {} (search.spec/collection-location-columns))]
    (testing "a collection's own location, and that of the collection an item is in"
      (is (=? {"collection" :this.location
               "card"       :collection.location
               "dataset"    :collection.location
               "metric"     :collection.location
               "dashboard"  :collection.location
               "document"   :collection.location
               ;; for the root collection type that gives an action's Library membership
               "action"     :collection.location}
              columns)))
    (testing "not the models that read nothing a move changes, as a model can have thousands of indexed values"
      (is (not (contains? columns "indexed-entity"))))))
