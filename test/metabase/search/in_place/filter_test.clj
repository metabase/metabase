(ns metabase.search.in-place.filter-test
  (:require
   [clojure.test :refer :all]
   [metabase.audit-app.core :as audit]
   [metabase.config.core :as config]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.revisions.sql :as revisions.sql]
   [metabase.search.config :as search.config]
   [metabase.search.in-place.filter :as search.filter]
   [metabase.search.permissions :as search.permissions]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def default-search-ctx
  {:search-string                  nil
   :archived?                      false
   :filters                        {}
   :models                         search.config/all-models
   :current-user-id                1
   :is-superuser?                  true
   :calculate-available-models?    false
   :enabled-transform-source-types #{"mbql"}
   :is-impersonated-user?          false
   :is-sandboxed-user?             false
   :is-routed-user?                false})

(deftest ^:parallel ->applicable-models-test
  (testing "without optional filters"
    (testing "return :models as is"
      (is (= (disj search.config/all-models "indexed-record")
             (search.filter/search-context->applicable-models
              default-search-ctx)))
      (is (= #{}
             (search.filter/search-context->applicable-models
              (assoc default-search-ctx :models #{}))))
      (is (= (disj search.config/all-models "indexed-record")
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:archived? true}))))
      (is (= (disj search.config/all-models "transform" "indexed-record")
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:enabled-transform-source-types #{}})))))))

(deftest ^:parallel ->applicable-models-test-2
  (testing "optional filters will return intersection of support models and provided models\n"
    (testing "created by"
      (is (= #{"dashboard" "dataset" "document" "exploration" "action" "card" "metric" "measure" "segment"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:filters {:creator-id #{1}}}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models  #{"dashboard" "dataset" "table"}
                      :filters {:creator-id #{1}}})))))
    (testing "created at"
      (is (= (cond-> #{"dashboard" "table" "dataset" "document" "exploration" "collection" "database" "action" "card"
                       "metric" "transform" "measure"}
               config/ee-available? (conj "data-app"))
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:filters {:created-at "past3days"}}))))
      (is (= #{"dashboard" "table" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models  #{"dashboard" "dataset" "table"}
                      :filters {:created-at "past3days"}})))))
    (testing "verified"
      (is (= #{"dashboard" "dataset" "card" "metric"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:filters {:verified true}}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models  #{"dashboard" "dataset" "table"}
                      :filters {:verified true}})))))
    (testing "last edited by"
      (is (= #{"dashboard" "dataset" "card" "metric"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:filters {:last-editor-id #{1}}}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models  #{"dashboard" "dataset" "table"}
                      :filters {:last-editor-id #{1}}})))))
    (testing "last edited at"
      (is (= #{"dashboard" "dataset" "action" "metric" "card"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:filters {:last-edited-at "past3days"}}))))
      (is (= #{"dashboard" "dataset"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:models  #{"dashboard" "dataset" "table"}
                      :filters {:last-edited-at "past3days"}})))))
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
                    :models        #{"dashboard" "card" "transform"}}))
           "transform")))
    (testing "Non-superuser does not see transform in applicable models"
      (is (not (contains?
                (search.filter/search-context->applicable-models
                 (merge default-search-ctx
                        {:is-superuser? false
                         :models        #{"dashboard" "card" "transform"}}))
                "transform"))))
    (testing "Non-superuser with transform in models set - transform is filtered out"
      (is (= #{"dashboard" "card"}
             (search.filter/search-context->applicable-models
              (merge default-search-ctx
                     {:is-superuser? false
                      :models        #{"dashboard" "card" "transform"}})))))))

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

;; These tests check the query shape. Full date boundary cases are in
;; [[metabase.search.filter-test/date-range-filter-clause-test]].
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
            (merge default-search-ctx {:filters {:created-at "2016-04-18~2016-04-23"}}))))))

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
            (merge default-search-ctx {:filters {:last-edited-at "2016-04-18~2016-04-23"}}))))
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
              (merge default-search-ctx {:filters {:last-edited-at "2016-04-18~2016-04-23"
                                                   :last-editor-id #{1}}})))))
    (testing "for actiion"
      (is (= {:select [:*]
              :from   [:table]
              :where  [:and [:= :action.archived false]
                       [:>= [:cast :action.updated_at :date] #t "2016-04-18"]
                       [:< [:cast :action.updated_at :date] #t "2016-04-24"]]}
             (search.filter/build-filters
              base-search-query "action"
              (merge default-search-ctx {:filters {:last-edited-at "2016-04-18~2016-04-23"}})))))))

(deftest ^:parallel build-created-by-filter-test
  (testing "created-by filter"
    (is (= [:and [:= :card.archived false] [:= :card.creator_id 1]]
           (:where (search.filter/build-filters
                    base-search-query "card"
                    (merge default-search-ctx
                           {:filters {:creator-id #{1}}})))))
    (is (= [:and [:= :card.archived false] [:in :card.creator_id #{1 2}]]
           (:where (search.filter/build-filters
                    base-search-query "card"
                    (merge default-search-ctx
                           {:filters {:creator-id #{1 2}}})))))))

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
                   {:filters {:last-editor-id #{1}}}))))))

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
                   {:filters {:last-editor-id #{1 2}}}))))))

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
                (merge default-search-ctx {:filters {:verified true}}))))))))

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
                (merge default-search-ctx {:filters {:verified true}}))))))))

(deftest ^:parallel build-filter-throw-error-for-unsuported-filters-test
  (testing "throw error for filtering with unsupport models"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":creator-id filter for database is not supported"
         (search.filter/build-filters
          base-search-query
          "database"
          (merge default-search-ctx
                 {:filters {:creator-id #{1}}}))))))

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
                        (merge default-search-ctx {:search-string       "foo"
                                                   :search-native-query true})))))))))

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
                      (merge default-search-ctx {:search-string       "foo"
                                                 :search-native-query true}))))))))

(deftest ^:parallel build-collection-filter-for-non-collection-models-test
  (testing "collection filter on models without collections returns false-clause (no results, no error)"
    (doseq [model ["measure" "segment" "database" "action" "indexed-entity"]]
      (testing model
        (let [result (search.filter/build-filters
                      base-search-query model
                      (merge default-search-ctx {:filters {:collection-id 1}}))]
          (is (some #{[:= [:inline 0] [:inline 1]]}
                    (tree-seq sequential? seq (:where result)))))))))
