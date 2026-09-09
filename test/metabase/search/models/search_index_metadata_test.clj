(ns metabase.search.models.search-index-metadata-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.search.db :as search.db]
   [metabase.search.models.search-index-metadata :as search-index-metadata]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.connection :as t2.connection]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest lifecycle-test
  (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
    (let [engine  :something-futureproof
          [version
           index-1
           index-2
           index-3
           index-4] (map str (repeatedly random-uuid))
          indexes #(->> (t2/select :model/SearchIndexMetadata :engine engine :version version)
                        (u/index-by :status :index_name))]
      (testing "You can create a pending index."
        (is (search-index-metadata/create-pending! engine version index-1)))
      (is (= {:pending index-1} (indexes)))
      (is (= {:pending index-1}
             (search-index-metadata/indexes conn engine version)))
      (testing "You cannot make a new index while there is already one pending."
        (is (false? (search-index-metadata/create-pending! engine version index-2))))
      (testing "You can activate an index"
        (is (= index-1 (search-index-metadata/active-pending! engine version)))
        (is (= {:active index-1} (indexes)))
        (testing "Deleting an active index is a no-op"
          (is (zero? (search-index-metadata/delete-non-active-index! engine version index-1)))
          (is (= {:active index-1} (indexes)))))
      (testing "If there is no pending index, it will return the current index"
        (is (= index-1 (search-index-metadata/active-pending! engine version))))
      (testing "You can retire an index"
        (is (search-index-metadata/create-pending! engine version index-2))
        (testing "Deleting a pending index removes it"
          (is (= 1 (search-index-metadata/delete-non-active-index! engine version index-2)))
          (is (= {:active index-1} (indexes)))
          (is (search-index-metadata/create-pending! engine version index-2)))
        (is (= {:active index-1 :pending index-2} (indexes)))
        (is (= index-2 (search-index-metadata/active-pending! engine version)))
        (is (= {:retired index-1 :active index-2} (indexes))))
      (testing "You can continue the cycle indefinitely"
        (is (search-index-metadata/create-pending! engine version index-3))
        (is (= {:retired index-1 :active index-2 :pending index-3} (indexes)))
        (is (= index-3 (search-index-metadata/active-pending! engine version)))
        (is (= {:retired index-2 :active index-3} (indexes)))
        (is (search-index-metadata/create-pending! engine version index-4))
        (is (= {:retired index-2 :active index-3 :pending index-4} (indexes))))
      (testing "Deleting retired and pending indexes removes them; the active index is untouched"
        (is (= 1 (search-index-metadata/delete-non-active-index! engine version index-2)))
        (is (= 1 (search-index-metadata/delete-non-active-index! engine version index-4)))
        (is (zero? (search-index-metadata/delete-non-active-index! engine version index-3)))
        (is (= {:active index-3} (indexes)))))))

(deftest delete-non-active-index-racing-with-promotion-test
  (let [engine         :something-futureproof
        version        (str (random-uuid))
        active-index   (str (random-uuid))
        pending-index  (str (random-uuid))
        lock-acquired  (promise)
        release-lock   (promise)
        deleting       (promise)
        original-prune (mt/original-fn #'search.db/delete-retired-index-metadata!)]
    (try
      (is (search-index-metadata/create-pending! engine version active-index))
      (is (= active-index (search-index-metadata/active-pending! engine version)))
      (is (search-index-metadata/create-pending! engine version pending-index))
      (mt/with-dynamic-fn-redefs
        [search.db/delete-retired-index-metadata!
         (fn [& args]
           (deliver lock-acquired true)
           @release-lock
           (apply original-prune args))]
        (let [promotion (future (search-index-metadata/active-pending! engine version))]
          (is (true? (deref lock-acquired 5000 false)))
          (let [deletion (future
                           (deliver deleting true)
                           (search-index-metadata/delete-non-active-index! engine version pending-index))]
            @deleting
            (is (= ::blocked (deref deletion 100 ::blocked)))
            (deliver release-lock true)
            (is (= pending-index (deref promotion 5000 ::timeout)))
            (is (zero? (deref deletion 5000 ::timeout)))
            (is (= pending-index
                   (t2/select-one-fn :index_name :model/SearchIndexMetadata
                                     :engine engine :version version :status :active))))))
      (finally
        (deliver release-lock true)
        (t2/delete! :model/SearchIndexMetadata :engine engine :version version)))))

(deftest delete-obsolete!-test
  (t2/with-transaction [_ t2.connection/*current-connectable* {:rollback-only true}]
    (let [engine        :something-futureproof
          n             5
          kept          3
          versions      (map str (repeatedly n random-uuid))
          ;; to make things interesting, we're not using the latest one
          our-version   (nth versions 3)
          index-count   #(t2/count :model/SearchIndexMetadata)
          initial-count (index-count)]
      ;; create a bunch of indexes, more than we will want to keep
      (doseq [v versions]
        ;; use the version as the index name, for convenience
        (search-index-metadata/create-pending! engine v v))
      (is (= n (- (index-count) initial-count)))
      (testing "It deletes all but N of the versions"
        (search-index-metadata/delete-obsolete! our-version)
        (is (= kept (index-count))))
      (testing "It is idempotent"
        (search-index-metadata/delete-obsolete! our-version)
        (is (= kept (index-count))))
      (testing "It keeps the latest versions"
        (is (= (set (take-last 3 versions))
               (t2/select-fn-set :version :model/SearchIndexMetadata))))
      (testing "After 1 day, it deletes version which are neither the latest, nor used by this instance"
        (mt/with-dynamic-fn-redefs [t/zoned-date-time (constantly (t/plus (t/zoned-date-time) (t/days 1) (t/minutes 1)))]
          (search-index-metadata/delete-obsolete! our-version)
          (is (= #{our-version (last versions)}
                 (t2/select-fn-set :version :model/SearchIndexMetadata))))))))

(comment
  (t2/delete! :model/SearchIndexMetadata :engine :something-futureproof))
