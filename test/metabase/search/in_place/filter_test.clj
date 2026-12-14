(ns metabase.search.in-place.filter-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.config.core :as config]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.revisions.sql :as revisions.sql]
   [metabase.search.config :as search.config]
   [metabase.search.in-place.filter :as search.filter]
   [metabase.search.permissions :as search.permissions]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def default-search-ctx
  {:search-string                  nil
   :archived?                      false
   :models                         search.config/all-models
   :model-ancestors?               false
   :current-user-id                1
   :is-superuser?                  true
   :is-data-analyst?               false
   :calculate-available-models?    false
   :is-sandboxed-user?             false
   :is-impersonated-user?          false
   :is-routed-user?                false
   :enabled-transform-source-types #{"mbql"}})

(deftest ^:parallel ->applicable-models-test
  (testing "without optional filters"
    (testing "return :models as is"
      (is (= search.config/all-models
             (search.filter/search-context->applicable-models
              default-search-ctx)))
      (is (= #{}
             (search.filter/search-context->applicable-models
              (assoc default-search-ctx :models #{}))))
      (is (= search.config/all-models
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:archived? true}))))
      (is (= (disj search.config/all-models "transform")
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:enabled-transform-source-types #{}})))))))

(deftest ^:parallel ->applicable-models-test-2
  (testing "optional filters will return intersection of support models and provided models\n"
    (testing "created by"
      (is (= #{"dashboard" "dataset" "document" "exploration" "action" "card" "metric" "measure" "segment"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:created-by #{1}}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models #{"dashboard" "dataset" "table"}
                      :created-by #{1}})))))
    (testing "created at"
      (is (= (cond-> #{"dashboard" "table" "dataset" "document" "exploration" "collection" "database" "action" "card"
                       "metric" "transform" "measure"}
               config/ee-available? (conj "data-app"))
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:created-at "past3days"}))))
      (is (= #{"dashboard" "table" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models #{"dashboard" "dataset" "table"}
                      :created-at "past3days"})))))
    (testing "verified"
      (is (= #{"dashboard" "dataset" "card" "metric"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:verified true}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models   #{"dashboard" "dataset" "table"}
                      :verified true})))))
    (testing "last edited by"
      (is (= #{"dashboard" "dataset" "card" "metric"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:last-edited-by #{1}}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models         #{"dashboard" "dataset" "table"}
                      :last-edited-by #{1}})))))
    (testing "last edited at"
      (is (= #{"dashboard" "dataset" "action" "metric" "card"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:last-edited-at "past3days"}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models   #{"dashboard" "dataset" "table"}
                      :last-edited-at "past3days"})))))
    (testing "search native query"
      (is (= #{"dataset" "action" "card" "metric" "transform"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:search-native-query true})))))))

(deftest ^:parallel transform-superuser-visibility-test
  (testing "Transform model visibility is restricted to superusers"
    (testing "Superuser sees transform in applicable models"
      (is (contains?
           (search.filter/search-context->applicable-models
            (merge default-search-ctx
                   {:is-superuser? true
                    :models #{"dashboard" "card" "transform"}}))
           "transform")))
    (testing "Non-superuser does not see transform in applicable models"
      (is (not (contains?
                (search.filter/search-context->applicable-models
                 (merge default-search-ctx
                        {:is-superuser? false
                         :models #{"dashboard" "card" "transform"}}))
                "transform"))))
    (testing "Non-superuser with transform in models set - transform is filtered out"
      (is (= #{"dashboard" "card"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:is-superuser? false
                      :models #{"dashboard" "card" "transform"}})))))))

(deftest joined-with-table?-test
  (are [expected args]
       (= expected (apply #'search.filter/joined-with-table? args))

    false
    [{} :join :a]

    true
    [{:join [:a [:= :a.b :c.d]]} :join :a]

    false
    [{:join [:a [:= :a.b :c.d]]} :join :d]

    ;; work with multiple join types
    false
    [{:join [:a [:= :a.b :c.d]]} :left-join :d]

    ;; do the same with other join types too
    true
    [{:left-join [:a [:= :a.b :c.d]]} :left-join :a]

    false
    [{:left-join [:a [:= :a.b :c.d]]} :left-join :d]))

(def ^:private base-search-query
  {:select [:*]
   :from   [:table]})

(deftest ^:parallel build-archived-filter-test
  (testing "archived filters"
    (is (= [:= :card.archived false]
           (:where (search.filter/build-filters
                    base-search-query "card" default-search-ctx))))
    (is (= [:and
            [:= :table.active true]
            [:not= :table.data_layer "hidden"]
            [:not [:= :table.db_id audit/audit-db-id]]]
           (:where (search.filter/build-filters
                    base-search-query "table"  default-search-ctx))))))

(deftest ^:parallel build-table-filter-always-ignores-audit-tables
  (is (contains?
       (set (:where (search.filter/build-filters
                     base-search-query "table"  default-search-ctx)))
       [:not [:= :table.db_id audit/audit-db-id]])))

(deftest ^:parallel build-filter-with-search-string-test
  (testing "with search string"
    (is (= [:and
            [:or
             [:like [:lower :card.name] (funnysql.util/like-substring "a")]
             [:like [:lower :card.name] (funnysql.util/like-substring "string")]
             [:like [:lower :card.description] (funnysql.util/like-substring "a")]
             [:like [:lower :card.description] (funnysql.util/like-substring "string")]]
            [:= :card.archived false]]
           (:where (search.filter/build-filters
                    base-search-query "card"
                    (merge default-search-ctx {:search-string "a string"})))))))

(deftest date-range-filter-clause-test
  (mt/with-clock #t "2023-05-04T10:02:05Z[UTC]"
    (are [created-at expected-where]
         (= expected-where (#'search.filter/date-range-filter-clause :card.created_at created-at))
      ;; absolute datetime
      "Q1-2023"                                 [:and [:>= [:cast :card.created_at :date] #t "2023-01-01"]
                                                 [:< [:cast :card.created_at :date]  #t "2023-04-01"]]
      "2016-04-18~2016-04-23"                   [:and [:>= [:cast :card.created_at :date] #t "2016-04-18"]
                                                 [:< [:cast :card.created_at :date]  #t "2016-04-24"]]
      "2016-04-18"                              [:and [:>= [:cast :card.created_at :date] #t "2016-04-18"]
                                                 [:< [:cast :card.created_at :date]  #t "2016-04-19"]]
      "2023-05-04~"                             [:> [:cast :card.created_at :date]  #t "2023-05-04"]
      "~2023-05-04"                             [:< [:cast :card.created_at :date]  #t "2023-05-05"]
      "2016-04-18T10:30:00~2016-04-23T11:30:00" [:and [:>= :card.created_at #t "2016-04-18T10:30"]
                                                 [:< :card.created_at #t "2016-04-23T11:31:00"]]
      "2016-04-23T10:00:00"                     [:and [:>= :card.created_at #t "2016-04-23T10:00"]
                                                 [:< :card.created_at  #t "2016-04-23T10:01"]]
      "2016-04-18T10:30:00~"                    [:> :card.created_at #t "2016-04-18T10:30"]
      "~2016-04-18T10:30:00"                    [:< :card.created_at #t "2016-04-18T10:31"]
      ;; relative datetime
      "past3days"                               [:and [:>= [:cast :card.created_at :date] #t "2023-05-01"]
                                                 [:< [:cast :card.created_at :date]  #t "2023-05-04"]]
      "past3days~"                              [:and [:>= [:cast :card.created_at :date] #t "2023-05-01"]
                                                 [:< [:cast :card.created_at :date] #t "2023-05-05"]]
      "past3hours~"                             [:and [:>= :card.created_at #t "2023-05-04T07:00"]
                                                 [:< :card.created_at #t "2023-05-04T11:00"]]
      "next3days"                               [:and [:>= [:cast :card.created_at :date] #t "2023-05-05"]
                                                 [:< [:cast :card.created_at :date]  #t "2023-05-08"]]
      "thisminute"                              [:and [:>= :card.created_at #t "2023-05-04T10:02"]
                                                 [:< :card.created_at #t "2023-05-04T10:03"]]
      "lasthour"                                [:and [:>= :card.created_at #t "2023-05-04T09:00"]
                                                 [:< :card.created_at #t "2023-05-04T10:00"]]
      "past1months-from-36months"               [:and [:>= [:cast :card.created_at :date] #t "2020-04-01"]
                                                 [:< [:cast :card.created_at :date]  #t "2020-05-01"]]
      "today"                                   [:and [:>= [:cast :card.created_at :date] #t "2023-05-04"]
                                                 [:< [:cast :card.created_at :date] #t "2023-05-05"]]
      "yesterday"                               [:and [:>= [:cast :card.created_at :date] #t "2023-05-03"]
                                                 [:< [:cast :card.created_at :date] #t "2023-05-04"]])))

;; both created at and last-edited-at use [[search.filter/date-range-filter-clause]]
;; to generate the filter clause so for the full test cases, check [[date-range-filter-clause-test]]
;; these 2 tests are for checking the shape of the query
(deftest ^:parallel created-at-filter-test
  (testing "created-at filter"
    (is (= {:select [:*]
            :from   [:table]
            :where  [:and
                     [:= :card.archived false]
                     [:>= [:cast :card.created_at :date] #t "2016-04-18"]
                     [:< [:cast :card.created_at :date]  #t "2016-04-24"]]}
           (search.filter/build-filters
            base-search-query "card"
            (merge default-search-ctx {:created-at "2016-04-18~2016-04-23"}))))))

(def ^:private newest-revision
  "The filter that keeps the newest Revision of a card."
  (revisions.sql/newest-revision-clause :rev "Card" :card.id))

(deftest ^:parallel last-edited-at-filter-test
  (testing "last edited at filter"
    (is (= {:select [:*]
            :from   [:table]
            :join   [[(t2/table-name :model/Revision) :rev] [:= :rev.model_id :card.id]]
            :where  [:and
                     [:= :card.archived false]
                     [:= :rev.model "Card"]
                     newest-revision
                     [:>= [:cast :rev.timestamp :date] #t "2016-04-18"]
                     [:< [:cast :rev.timestamp :date] #t "2016-04-24"]]}
           (search.filter/build-filters
            base-search-query "dataset"
            (merge default-search-ctx {:last-edited-at "2016-04-18~2016-04-23"}))))
    (testing "do not join twice if has both last-edited-at and last-edited-by"
      (is (= {:select [:*]
              :from   [:table]
              :join   [[(t2/table-name :model/Revision) :rev] [:= :rev.model_id :card.id]]
              :where  [:and
                       [:= :card.archived false]
                       [:= :rev.model "Card"]
                       newest-revision
                       [:>= [:cast :rev.timestamp :date] #t "2016-04-18"]
                       [:< [:cast :rev.timestamp :date] #t "2016-04-24"]
                       [:= :rev.user_id 1]]}
             (search.filter/build-filters
              base-search-query "dataset"
              (merge default-search-ctx {:last-edited-at "2016-04-18~2016-04-23"
                                         :last-edited-by #{1}})))))
    (testing "for actiion"
      (is (= {:select [:*]
              :from   [:table]
              :where  [:and [:= :action.archived false]
                       [:>= [:cast :action.updated_at :date] #t "2016-04-18"]
                       [:< [:cast :action.updated_at :date] #t "2016-04-24"]]}
             (search.filter/build-filters
              base-search-query "action"
              (merge default-search-ctx {:last-edited-at "2016-04-18~2016-04-23"})))))))

(deftest ^:parallel build-created-by-filter-test
  (testing "created-by filter"
    (is (= [:and [:= :card.archived false] [:= :card.creator_id 1]]
           (:where (search.filter/build-filters
                    base-search-query "card"
                    (merge default-search-ctx
                           {:created-by #{1}})))))
    (is (= [:and [:= :card.archived false] [:in :card.creator_id #{1 2}]]
           (:where (search.filter/build-filters
                    base-search-query "card"
                    (merge default-search-ctx
                           {:created-by #{1 2}})))))))

(deftest ^:parallel build-last-edited-by-filter-test
  (testing "last edited by filter"
    (is (= {:select [:*]
            :from   [:table]
            :where  [:and
                     [:= :card.archived false]
                     [:= :rev.model "Card"]
                     newest-revision
                     [:= :rev.user_id 1]]
            :join   [[(t2/table-name :model/Revision) :rev] [:= :rev.model_id :card.id]]}
           (search.filter/build-filters
            base-search-query "dataset"
            (merge default-search-ctx
                   {:last-edited-by #{1}}))))))

(deftest ^:parallel build-last-edited-by-filter-test-2
  (testing "last edited by filter"
    (is (= {:select [:*]
            :from   [:table]
            :where  [:and
                     [:= :card.archived false]
                     [:= :rev.model "Card"]
                     newest-revision
                     [:in :rev.user_id #{1 2}]]
            :join   [[(t2/table-name :model/Revision) :rev] [:= :rev.model_id :card.id]]}
           (search.filter/build-filters
            base-search-query "dataset"
            (merge default-search-ctx
                   {:last-edited-by #{1 2}}))))))

(deftest ^:parallel build-verified-filter-test
  (testing "verified filter"
    (mt/with-premium-features #{:content-verification}
      (testing "for cards"
        (is (= (merge
                base-search-query
                {:where  [:and
                          [:= :card.archived false]
                          [:= :vmr.status "verified"]
                          [:= :vmr.moderated_item_type "card"]
                          [:= :vmr.most_recent true]]
                 :join   [[(t2/table-name :model/ModerationReview) :vmr] [:= :vmr.moderated_item_id :card.id]]})
               (search.filter/build-filters
                base-search-query "card"
                (merge default-search-ctx {:verified true}))))))))

(deftest ^:parallel build-verified-filter-test-1b
  (testing "verified filter"
    (mt/with-premium-features #{:content-verification}
      (testing "for models"
        (is (= (merge
                base-search-query
                {:where  [:and
                          [:= :card.archived false]
                          [:= :vmr.status "verified"]
                          [:= :vmr.moderated_item_type "card"]
                          [:= :vmr.most_recent true]]
                 :join   [[(t2/table-name :model/ModerationReview) :vmr] [:= :vmr.moderated_item_id :card.id]]})
               (search.filter/build-filters
                base-search-query "dataset"
                (merge default-search-ctx {:verified true}))))))))

(deftest ^:parallel build-verified-filter-test-2
  (testing "verified filter"
    (mt/with-premium-features #{}
      (testing "for cards without ee features"
        (is (= (merge
                base-search-query
                {:where  [:and
                          [:= :card.archived false]
                          [:= [:inline 0] [:inline 1]]]})
               (search.filter/build-filters
                base-search-query "card"
                (merge default-search-ctx {:verified true}))))))))

(deftest ^:parallel build-verified-filter-test-2b
  (testing "verified filter"
    (mt/with-premium-features #{}
      (testing "for models without ee features"
        (is (= (merge
                base-search-query
                {:where  [:and
                          [:= :card.archived false]
                          [:= [:inline 0] [:inline 1]]]})
               (search.filter/build-filters
                base-search-query "dataset"
                (merge default-search-ctx {:verified true}))))))))

(deftest ^:parallel build-filter-throw-error-for-unsuported-filters-test
  (testing "throw error for filtering with unsupport models"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":created-by filter for database is not supported"
         (search.filter/build-filters
          base-search-query
          "database"
          (merge default-search-ctx
                 {:created-by #{1}}))))))

(deftest build-filters-indexed-entity-test
  (testing "users that are not sandboxed or impersonated can search for indexed entity"
    (mt/with-dynamic-fn-redefs [search.permissions/sandboxed-impersonated-or-routed-user? (constantly false)]
      (is (= [:and
              [:or [:like [:lower :model-index-value.name] (funnysql.util/like-substring "foo")]]
              [:= [:inline 1] [:inline 1]]]
             (:where (search.filter/build-filters
                      base-search-query
                      "indexed-entity"
                      (merge default-search-ctx {:search-string "foo"}))))))))

(deftest build-filters-indexed-entity-test-2
  (testing "otherwise search result is empty"
    (mt/with-dynamic-fn-redefs [search.permissions/sandboxed-impersonated-or-routed-user? (constantly true)]
      (is (= [:and
              [:or [:= 0 1]]
              [:= [:inline 1] [:inline 1]]]
             (:where (search.filter/build-filters
                      base-search-query
                      "indexed-entity"
                      (merge default-search-ctx {:search-string "foo"}))))))))

(deftest ^:parallel build-filters-search-native-query
  (doseq [model ["dataset" "card"]]
    (testing model
      (testing "do not search for native query by default"
        (is (= [:and
                [:or [:like [:lower :card.name] (funnysql.util/like-substring "foo")] [:like [:lower :card.description] (funnysql.util/like-substring "foo")]]
                [:= :card.archived false]]
               (:where (search.filter/build-filters
                        base-search-query
                        model
                        (merge default-search-ctx {:search-string "foo"})))))))))

(deftest ^:parallel build-filters-search-native-query-2
  (doseq [model ["dataset" "card"]]
    (testing model
      (testing "search in both name, description and dataset_query if is enabled"
        (is (= [:and [:or
                      [:like [:lower :card.name] (funnysql.util/like-substring "foo")]
                      [:like [:lower :card.description] (funnysql.util/like-substring "foo")]
                      [:and
                       [:= :card.query_type "native"]
                       [:like [:lower :card.dataset_query] (funnysql.util/like-substring "foo")]]]
                [:= :card.archived false]]
               (:where (search.filter/build-filters
                        base-search-query
                        model
                        (merge default-search-ctx {:search-string "foo" :search-native-query true})))))))))

(deftest ^:parallel build-filters-search-native-query-3
  (testing "action"
    (testing "do not search for native query by default"
      (is (= [:and
              [:or [:like [:lower :action.name] (funnysql.util/like-substring "foo")] [:like [:lower :action.description] (funnysql.util/like-substring "foo")]]
              [:= :action.archived false]]
             (:where (search.filter/build-filters
                      base-search-query
                      "action"
                      (merge default-search-ctx {:search-string "foo"}))))))))

(deftest ^:parallel build-filters-search-native-query-4
  (testing "action"
    (testing "search in both name, description and dataset_query if is enabled"
      (is (= [:and
              [:or
               [:like [:lower :action.name] (funnysql.util/like-substring "foo")]
               [:like [:lower :action.description] (funnysql.util/like-substring "foo")]
               [:like [:lower :query_action.dataset_query] (funnysql.util/like-substring "foo")]]
              [:= :action.archived false]]
             (:where (search.filter/build-filters
                      base-search-query
                      "action"
                      (merge default-search-ctx {:search-string "foo" :search-native-query true}))))))))

(deftest ^:parallel build-collection-filter-for-non-collection-models-test
  (testing "collection filter on models without collections returns false-clause (no results, no error)"
    (doseq [model ["measure" "segment" "database" "action" "indexed-entity"]]
      (testing model
        (let [result (search.filter/build-filters
                      base-search-query model
                      (merge default-search-ctx {:collection 1}))]
          (is (some #{[:= [:inline 0] [:inline 1]]}
                    (tree-seq sequential? seq (:where result)))))))))

(deftest ^:synchronized curated-filter-library-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-additional-premium-features #{:library}
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Collection {library-id :id} {:type "library-dashboards", :is_remote_synced false}
                         :model/Collection {child-id :id}  {:type             "library-dashboards"
                                                            :location         (str "/" library-id "/")
                                                            :is_remote_synced false}
                         :model/Collection {plain-id :id}   {:is_remote_synced false}
                         :model/Collection {synced-id :id}  {:is_remote_synced true}
                         :model/Collection {imported-id :id} {:type "library-dashboards"
                                                              :location (str "/" plain-id "/")
                                                              :is_remote_synced false}
                         :model/Card       _                {:name "Quixotic library card" :collection_id library-id}
                         :model/Dashboard  _                {:name          "Quixotic library dashboard"
                                                             :collection_id child-id}
                         :model/Card       _                {:name "Quixotic imported card", :collection_id imported-id}
                         :model/Card       _                {:name "Quixotic synced card", :collection_id synced-id}
                         :model/Card       _                {:name "Quixotic plain card" :collection_id plain-id}
                         :model/Document   {doc-id :id}     {:name "Quixotic document" :collection_id library-id}
                         :model/Card       _                {:name          "Quixotic card in a document"
                                                             :collection_id library-id
                                                             :document_id   doc-id}]
            ;; AppDB must be active for request validation before the worktree selects in-place search.
            (mt/with-temp-env-var-value! [mb-search-engine "appdb"
                                          mb-git-sync-mode "git"
                                          mb-git-sync-type "read-write"
                                          mb-git-sync-url "https://example.com/repo.git"]
              (doseq [mark-official? [false true]]
                (mt/with-temp-env-var-value! [mb-git-sync-mark-official mark-official?]
                  (let [{:keys [data engine]}
                        (mt/user-http-request :crowberto :get 200 "search"
                                              (worktree.tu/worktree-request-options worktree-id)
                                              :q "quixotic" :curated true :search_engine "appdb")
                        expected (cond-> #{"Quixotic library card" "Quixotic library dashboard"}
                                   mark-official? (conj "Quixotic synced card"))]
                    (is (= "search.engine/in-place" engine))
                    (is (= expected (into #{} (map :name) data)))))))))))))
