(ns metabase.search.models.search-index-metadata-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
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
        (is (= index-1 (search-index-metadata/activate-named-pending! conn engine version index-1)))
        (is (= {:active index-1} (indexes)))
        (testing "Deleting an active index is a no-op"
          (is (zero? (search-index-metadata/delete-non-active-index! engine version index-1)))
          (is (= {:active index-1} (indexes)))))
      (testing "If the named index is not pending, it returns the current index"
        (is (= index-1 (search-index-metadata/activate-named-pending! conn engine version index-2))))
      (testing "You can retire an index"
        (is (search-index-metadata/create-pending! engine version index-2))
        (testing "Deleting a pending index removes it"
          (is (= 1 (search-index-metadata/delete-non-active-index! engine version index-2)))
          (is (= {:active index-1} (indexes)))
          (is (search-index-metadata/create-pending! engine version index-2)))
        (is (= {:active index-1 :pending index-2} (indexes)))
        (is (= index-2 (search-index-metadata/activate-named-pending! conn engine version index-2)))
        (is (= {:retired index-1 :active index-2} (indexes))))
      (testing "You can continue the cycle indefinitely"
        (is (search-index-metadata/create-pending! engine version index-3))
        (is (= {:retired index-1 :active index-2 :pending index-3} (indexes)))
        (is (= index-3 (search-index-metadata/activate-named-pending! conn engine version index-3)))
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
      (is (= active-index (t2/with-transaction [conn]
                            (search-index-metadata/activate-named-pending! conn engine version active-index))))
      (is (search-index-metadata/create-pending! engine version pending-index))
      (mt/with-dynamic-fn-redefs
        [search.db/delete-retired-index-metadata!
         (fn [& args]
           (deliver lock-acquired true)
           @release-lock
           (apply original-prune args))]
        (let [promotion (future (t2/with-transaction [conn]
                                  (search-index-metadata/activate-named-pending! conn engine version pending-index)))]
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

(deftest promotion-retains-other-index-versions-test
  (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
    (let [engine      :something-futureproof
          old-version (str (random-uuid))
          new-version (str (random-uuid))
          old-index   (str (random-uuid))
          new-index   (str (random-uuid))]
      (is (search-index-metadata/create-pending! engine old-version old-index))
      (is (= old-index (search-index-metadata/activate-named-pending! conn engine old-version old-index)))
      (is (search-index-metadata/create-pending! engine new-version new-index))
      (is (= new-index (search-index-metadata/activate-named-pending! conn engine new-version new-index)))
      (is (= {:active old-index} (search-index-metadata/indexes conn engine old-version)))
      (is (= {:active new-index} (search-index-metadata/indexes conn engine new-version))))))

(def ^:private week-millis (* 7 24 60 60 1000))

(defn- insert-index-row!
  "Insert a metadata row last updated `age-millis` ago by the database clock."
  [conn engine version lang-code status age-millis]
  (t2/insert! :conn conn :search_index_metadata
              {:engine     (name engine)
               :version    version
               :lang_code  lang-code
               :status     status
               :index_name (str "search_index__" (u/generate-nano-id))
               :created_at [:current-timestamp-plus-ms (- age-millis)]
               :updated_at [:current-timestamp-plus-ms (- age-millis)]}))

(deftest delete-unused-index-metadata-test
  (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
    (let [engine   :something-futureproof
          [ours stale fresh leased half] (map str (repeatedly 5 random-uuid))
          day      (* 24 60 60 1000)
          coords   #(set (t2/select-fn-set (juxt :version :lang_code) :search_index_metadata
                                           :engine (name engine)))]
      (insert-index-row! conn engine ours "en" "active" (* 30 day))
      (insert-index-row! conn engine stale "en" "active" (* 8 day))
      (insert-index-row! conn engine stale "en" "retired" (* 9 day))
      (insert-index-row! conn engine ours "fr" "active" (* 8 day))
      (insert-index-row! conn engine fresh "en" "active" day)
      (insert-index-row! conn engine leased "en" "active" (* 8 day))
      (t2/insert! :conn conn :search_index_lease {:engine          (name engine)
                                                  :version         leased
                                                  :lang_code       "en"
                                                  :owner           "node"
                                                  :acquired_at     [:clock-timestamp :utc]
                                                  :last_renewed_at [:clock-timestamp :utc]
                                                  :expires_at      [:current-timestamp-plus-ms 60000 :utc]})
      ;; A coordinate one of whose rows is recent is in use.
      (insert-index-row! conn engine half "en" "active" (* 8 day))
      (insert-index-row! conn engine half "en" "pending" day)
      (is (= 3 (search.db/delete-unused-index-metadata! conn {:engine engine :version ours :lang-code "en"} week-millis)))
      (is (= #{[ours "en"] [fresh "en"] [leased "en"] [half "en"]} (coords))))))

(deftest touch-active-index-metadata-test
  (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
    (let [engine     :something-futureproof
          version    (str (random-uuid))
          coordinate {:engine engine :version version :lang-code "en"}
          hour       (* 60 60 1000)]
      (insert-index-row! conn engine version "en" "active" (* 2 hour))
      (insert-index-row! conn engine version "en" "retired" (* 2 hour))
      (testing "an active row older than the threshold is touched"
        (is (= 1 (search.db/touch-active-index-metadata! conn coordinate hour))))
      (testing "a freshly touched row is left alone"
        (is (= 0 (search.db/touch-active-index-metadata! conn coordinate hour))))
      (testing "a touched coordinate is not unused"
        (is (= 0 (search.db/delete-unused-index-metadata!
                  conn {:engine engine :version (str (random-uuid)) :lang-code "en"} hour)))
        (is (= #{"active" "retired"} (t2/select-fn-set :status :search_index_metadata :engine (name engine))))))))

(deftest index-metadata-upkeep-by-worktree-test
  (when config/ee-available?
    (t2/with-transaction [conn t2.connection/*current-connectable* {:rollback-only true}]
      (let [engine      :something-futureproof
            [ours stale used] (map str (repeatedly 3 random-uuid))
            worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str "upkeep-" (random-uuid))})
            hour        (* 60 60 1000)
            day         (* 24 hour)
            coordinate  {:engine engine :version ours :lang-code "en"}
            rows        #(mdb/with-all-worktrees-scope
                           (t2/select-fn-set (juxt :worktree_id :version) :search_index_metadata :engine (name engine)))]
        (doseq [id [mdb/default-worktree-id worktree-id]]
          (mdb/with-worktree-scope id
            (insert-index-row! conn engine ours "en" "active" (* 2 hour))
            (insert-index-row! conn engine stale "en" "active" (* 8 day))
            (insert-index-row! conn engine used "en" "active" (* 8 day))
            ;; only the default worktree still uses this version, for a rebuild
            (when (= id mdb/default-worktree-id)
              (insert-index-row! conn engine used "en" "pending" day))))
        (testing "a thread that works in every worktree touches the default worktree's rows only"
          (mdb/with-all-worktrees-scope
            (is (= 1 (search.db/touch-active-index-metadata! conn coordinate hour)))))
        (testing "a worktree's thread touches its own rows only"
          (mdb/with-worktree-scope worktree-id
            (is (= 1 (search.db/touch-active-index-metadata! conn coordinate hour)))))
        (testing "the default worktree's sweep deletes the unused rows of every worktree, and counts use by worktree"
          (mdb/with-default-worktree-scope
            (is (= 3 (search.db/delete-unused-index-metadata! conn coordinate week-millis))))
          (is (= #{[mdb/default-worktree-id ours] [mdb/default-worktree-id used] [worktree-id ours]} (rows)))
          (testing "keeping the old active row that the recent pending row protects"
            (is (= 2 (mdb/with-default-worktree-scope
                       (t2/count :search_index_metadata :engine (name engine) :version used))))))))))
