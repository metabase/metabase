(ns metabase.bookmarks.api-test
  "Tests for /api/bookmark endpoints."
  (:require
   [clojure.test :refer :all]
   [metabase.bookmarks.db :as bookmarks.db]
   [metabase.bookmarks.models.bookmark :as bookmark]
   [metabase.collections.models.collection :as collection]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest bookmarks-test
  (mt/initialize-if-needed! :db)
  (testing "POST /api/bookmark/:model/:model-id"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{coll-id :id :as collection}] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Card       card {:name "Test Card", :display "area", :collection_id coll-id}
                       :model/Dashboard  dashboard {:name "Test Dashboard", :collection_id coll-id}]
          (testing "check that we can bookmark a Collection"
            (is (= (u/the-id collection)
                   (->> (mt/user-http-request :rasta :post 200 (str "bookmark/collection/" (u/the-id collection)))
                        :collection_id))))
          (testing "check that we can bookmark a Card"
            (is (= (u/the-id card)
                   (->> (mt/user-http-request :rasta :post 200 (str "bookmark/card/" (u/the-id card)))
                        :card_id))))
          (let [card-result (->> (mt/user-http-request :rasta :get 200 "bookmark")
                                 (filter #(= (:type %) "card"))
                                 first)]
            (testing "check a card bookmark has `:display` key"
              (is (contains? card-result :display)))
            (testing "check a card bookmark has `:type` key"
              (is (contains? card-result :type))))
          (testing "check that we can bookmark a Dashboard"
            (is (= (u/the-id dashboard)
                   (->> (mt/user-http-request :rasta :post 200 (str "bookmark/dashboard/" (u/the-id dashboard)))
                        :dashboard_id))))
          (testing "check that we can retreive the user's bookmarks"
            (let [result (mt/user-http-request :rasta :get 200 "bookmark")]
              (is (= #{"card" "collection" "dashboard"}
                     (into #{} (map :type) result)))))
          (testing "check that we can delete bookmarks"
            (mt/user-http-request :rasta :delete 204 (str "bookmark/card/" (u/the-id card)))
            (is (= #{"collection" "dashboard"}
                   (->> (mt/user-http-request :rasta :get 200 "bookmark")
                        (map :type)
                        set)))
            (mt/user-http-request :rasta :delete 204 (str "bookmark/collection/" (u/the-id collection)))
            (mt/user-http-request :rasta :delete 204 (str "bookmark/dashboard/" (u/the-id dashboard)))
            (is (= #{}
                   (->> (mt/user-http-request :rasta :get 200 "bookmark")
                        (map :type)
                        set)))))))))

(deftest bookmark-survives-card-dashboard-move-test
  (testing "A CardBookmark survives moving the card to a Dashboard (metabase#dashboard-questions)"
    (mt/with-temp [:model/Card card {}
                   :model/Dashboard d {}]
      (mt/user-http-request :rasta :post 200 (str "bookmark/card/" (u/the-id card)))
      (mt/user-http-request :rasta :put 200 (str "card/" (u/the-id card)) {:dashboard_id (u/the-id d)})
      (is (some #(= (u/the-id card) (:item_id %))
                (mt/user-http-request :rasta :get 200 "bookmark"))))))

(deftest insert-bookmark!-idempotent-test
  (testing "GHY-4152: insert-bookmark! returns the existing row rather than tripping the (user_id, item)
            unique constraint, so a caller racing itself gets the state it asked for"
    (mt/with-temp [:model/Card card {}]
      (let [user-id (mt/user->id :rasta)
            card-id (u/the-id card)
            first!  (first (bookmark/create-bookmarks! [{:type "card" :item_id card-id :user_id user-id}]))]
        (is (= (:id first!) (:id (first (bookmark/create-bookmarks! [{:type "card" :item_id card-id :user_id user-id}])))))
        (is (= 1 (t2/count :model/CardBookmark :card_id card-id :user_id user-id)))))))

(deftest unknown-bookmark-model-test
  (testing "GHY-4152: bookmark-exists?, insert-bookmark!, and delete-bookmark! all fail the same way for a model
            string none of them recognize, now that metabase.bookmarks.db is module API and can be reached
            directly by callers the REST/MCP schemas don't validate"
    (let [user-id (mt/user->id :rasta)]
      (doseq [[label thunk] [["bookmark-exists?" #(bookmarks.db/bookmark-exists? "bogus" 1 user-id)]
                             ["create-bookmarks!" #(bookmark/create-bookmarks! [{:type "bogus" :item_id 1 :user_id user-id}])]
                             ["delete-bookmarks!" #(bookmark/delete-bookmarks! [{:type "bogus" :item_id 1 :user_id user-id}])]]]
        (testing label
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown bookmarkable model" (thunk))))))))

(deftest duplicate-bookmark-post-returns-400-test
  (testing "GHY-4152: POST /api/bookmark/:model/:id returns 400 \"Bookmark already exists\" on a duplicate request.
            Regression guard for the insert-bookmark! swap from t2/insert-returning-instance! to
            mdb/select-or-insert!, which could silently succeed on a duplicate instead of 400ing."
    (mt/with-temp [:model/Card card {}]
      (mt/user-http-request :rasta :post 200 (str "bookmark/card/" (u/the-id card)))
      (is (= "Bookmark already exists"
             (mt/user-http-request :rasta :post 400 (str "bookmark/card/" (u/the-id card))))))))

(deftest bookmark-requires-only-read-perms-test
  (testing "POST /api/bookmark/card/:id succeeds for a read-only (collection-read) user"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card {:collection_id (u/the-id collection)}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) collection)
        (is (some? (mt/user-http-request :rasta :post 200 (str "bookmark/card/" (u/the-id card)))))))))

(deftest bookmark-hidden-when-parent-collection-trashed-test
  (testing "GET /api/bookmark hides a bookmark whose parent collection was trashed, and shows it again on restore (metabase#44499)"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{coll-id :id}] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Card       {card-id :id} {:collection_id coll-id}]
          (mt/user-http-request :rasta :post 200 (str "bookmark/card/" card-id))
          (mt/user-http-request :crowberto :put 200 (str "collection/" coll-id) {:archived true})
          (is (empty? (mt/user-http-request :rasta :get 200 "bookmark")))
          (mt/user-http-request :crowberto :put 200 (str "collection/" coll-id) {:archived false})
          (is (= [card-id] (map :item_id (mt/user-http-request :rasta :get 200 "bookmark")))))))))

(defn- bookmarked-items
  "Set of [type item_id] pairs currently returned by GET /api/bookmark for `user`."
  [user]
  (set (map (juxt :type :item_id) (mt/user-http-request user :get 200 "bookmark"))))

(deftest bookmark-hidden-when-collection-read-revoked-test
  (testing "GET /api/bookmark re-checks read permission at read time: revoking a collection read grant (no archiving)
            hides bookmarks of items in that collection (SEC-669)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  {coll-id :id :as coll} {:name "Readable"}
                     :model/Card        {card-id :id} {:name "Secret Card" :collection_id coll-id}
                     :model/Dashboard   {dash-id :id} {:name "Secret Dashboard" :collection_id coll-id}
                     :model/Document    {doc-id :id}  {:name "Secret Document" :collection_id coll-id}
                     :model/Exploration {expl-id :id} {:name "Secret Exploration" :collection_id coll-id}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
        ;; rasta bookmarks each item (including the collection itself) while access is granted; POST read-check passes.
        (doseq [[model id] [["card" card-id] ["dashboard" dash-id] ["document" doc-id]
                            ["exploration" expl-id] ["collection" coll-id]]]
          (mt/user-http-request :rasta :post 200 (format "bookmark/%s/%d" model id)))
        (testing "happy path: all bookmarks are visible while access is granted"
          (is (= #{["card" card-id] ["dashboard" dash-id] ["document" doc-id]
                   ["exploration" expl-id] ["collection" coll-id]}
                 (bookmarked-items :rasta))))
        (testing "after revoking read access (nothing archived), none of the bookmarks are returned"
          (perms/revoke-collection-permissions! (perms/all-users-group) coll)
          (is (= #{} (bookmarked-items :rasta))))))))

(deftest bookmark-hidden-when-item-moved-to-unreadable-collection-test
  (testing "GET /api/bookmark omits a bookmark once its item is moved into a collection the user cannot read (SEC-669)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection  {readable-id :id :as readable} {:name "Readable"}
                     :model/Collection  {hidden-id :id}                {:name "Hidden"}
                     :model/Card        {card-id :id} {:name "Secret Card" :collection_id readable-id}
                     :model/Dashboard   {dash-id :id} {:name "Secret Dashboard" :collection_id readable-id}
                     :model/Document    {doc-id :id}  {:name "Secret Document" :collection_id readable-id}
                     :model/Exploration {expl-id :id} {:name "Secret Exploration" :collection_id readable-id}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) readable)
        (doseq [[model id] [["card" card-id] ["dashboard" dash-id] ["document" doc-id] ["exploration" expl-id]]]
          (mt/user-http-request :rasta :post 200 (format "bookmark/%s/%d" model id)))
        (is (= #{["card" card-id] ["dashboard" dash-id] ["document" doc-id] ["exploration" expl-id]}
               (bookmarked-items :rasta)))
        (testing "moving each item into an unreadable collection (admin action; nothing archived) hides its bookmark"
          ;; stand in for the admin PUT /api/card|document ... {:collection_id hidden} in the attack
          (t2/update! :model/Card :id card-id {:collection_id hidden-id})
          (t2/update! :model/Dashboard :id dash-id {:collection_id hidden-id})
          (t2/update! :model/Document :id doc-id {:collection_id hidden-id})
          (t2/update! :model/Exploration :id expl-id {:collection_id hidden-id})
          (is (= #{} (bookmarked-items :rasta))))))))

(deftest bookmark-card-type-tracks-current-card-type-test
  (testing "GET /api/bookmark's card_type reflects the card's current type after it changes (e.g. Turn into a model)"
    (mt/with-temp [:model/Card {card-id :id} {:name "My Card"}]
      (mt/user-http-request :rasta :post 200 (str "bookmark/card/" card-id))
      (is (= "question" (:card_type (first (mt/user-http-request :rasta :get 200 "bookmark")))))
      (t2/update! :model/Card :id card-id {:type :model})
      (is (= "model" (:card_type (first (mt/user-http-request :rasta :get 200 "bookmark"))))))))

(defn bookmark-models [user-id & models]
  (doseq [model models]
    (cond
      (mi/instance-of? :model/Collection model)
      (t2/insert! :model/CollectionBookmark
                  {:user_id user-id
                   :collection_id (u/the-id model)})

      (mi/instance-of? :model/Card model)
      (t2/insert! :model/CardBookmark
                  {:user_id user-id
                   :card_id (u/the-id model)})

      (mi/instance-of? :model/Dashboard model)
      (t2/insert! :model/DashboardBookmark
                  {:user_id user-id
                   :dashboard_id (u/the-id model)})

      (mi/instance-of? :model/Document model)
      (t2/insert! :model/DocumentBookmark
                  {:user_id user-id
                   :document_id (u/the-id model)})

      (mi/instance-of? :model/Exploration model)
      (t2/insert! :model/ExplorationBookmark
                  {:user_id user-id
                   :exploration_id (u/the-id model)})

      :else
      (throw (ex-info "Unknown type" {:user-id user-id :model model})))))

(deftest synced-collection-bookmark-test
  (testing "GET /api/bookmark returns is_remote_synced: true for remote-synced collection bookmarks"
    (mt/with-model-cleanup [:model/Collection]
      (let [[synced-coll] (collection/create-collections! [{:name "Synced" :is_remote_synced true}])]
        (bookmark-models (mt/user->id :rasta) synced-coll)
        (is (true? (->> (mt/user-http-request :rasta :get 200 "bookmark")
                        (filter #(= (:name %) "Synced"))
                        first
                        :is_remote_synced)))))))

(deftest collection-bookmark-collection-type-test
  (testing "GET /api/bookmark returns the type of a bookmarked collection as collection_type"
    (mt/with-temp [:model/Collection coll {:name "Usage analytics" :type "instance-analytics"}]
      (bookmark-models (mt/user->id :crowberto) coll)
      (is (= "instance-analytics"
             (->> (mt/user-http-request :crowberto :get 200 "bookmark")
                  (filter #(= (:item_id %) (:id coll)))
                  first
                  :collection_type))))))

(deftest bookmarks-on-archived-items-test
  (testing "POST /api/bookmark/:model/:model-id"
    (mt/with-temp [:model/Collection archived-collection {:name "Test Collection"
                                                          :archived true}
                   :model/Card       archived-card {:name "Test Card" :archived true}
                   :model/Dashboard  archived-dashboard {:name "Test Dashboard" :archived true}]
      (bookmark-models (mt/user->id :rasta) archived-collection archived-card archived-dashboard)
      (testing "check that we don't receive bookmarks of archived items"
        (is (= #{}
               (->> (mt/user-http-request :rasta :get 200 "bookmark")
                    (map :type)
                    set)))))))

(deftest bookmarks-ordering-test
  (testing "PUT /api/bookmark/ordering"
    (mt/with-model-cleanup [:model/Collection]
      (let [[collection] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Card       card {:name "Test Card"}
                       :model/Dashboard  dashboard {:name "Test Dashboard"}]
          (mt/with-model-cleanup [:model/BookmarkOrdering]
            (bookmark-models (mt/user->id :rasta) collection card dashboard)
            (testing "Check that ordering works"
              (is (= nil
                     (mt/user-http-request :rasta :put 204 "bookmark/ordering"
                                           {:orderings [{:type "dashboard" :item_id (u/the-id dashboard)}
                                                        {:type "card" :item_id (u/the-id card)}
                                                        {:type "collection" :item_id (u/the-id collection)}]})))
              (is (= ["dashboard" "card" "collection"]
                     (map :type
                          (mt/user-http-request :rasta :get 200 "bookmark")))))
            (testing "Check that re-ordering works"
              (is (= nil
                     (mt/user-http-request :rasta :put 204 "bookmark/ordering"
                                           {:orderings [{:type "card" :item_id (u/the-id card)}
                                                        {:type "collection" :item_id (u/the-id collection)}
                                                        {:type "dashboard" :item_id (u/the-id dashboard)}]})))
              (is (= ["card" "collection" "dashboard"]
                     (map :type
                          (mt/user-http-request :rasta :get 200 "bookmark")))))))))))

(deftest document-bookmarks-test
  (testing "Document bookmarks"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{coll-id :id}] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Document document {:name "Test Document" :collection_id coll-id}]
          (testing "can bookmark a document"
            (is (= (u/the-id document)
                   (->> (mt/user-http-request :rasta :post 200 (str "bookmark/document/" (u/the-id document)))
                        :document_id))))
          (testing "document appears in bookmark list"
            (let [result (mt/user-http-request :rasta :get 200 "bookmark")
                  document-bookmark (first (filter #(= (:type %) "document") result))]
              (is (some? document-bookmark))
              (is (= "Test Document" (:name document-bookmark)))
              (is (= (u/the-id document) (:item_id document-bookmark)))))
          (testing "can delete document bookmark"
            (mt/user-http-request :rasta :delete 204 (str "bookmark/document/" (u/the-id document)))
            (is (empty? (filter #(= (:type %) "document")
                                (mt/user-http-request :rasta :get 200 "bookmark")))))
          (testing "document bookmarks are included in ordering"
            (mt/with-temp [:model/Card card {:name "Test Card"}]
              (mt/with-model-cleanup [:model/BookmarkOrdering]
                (bookmark-models (mt/user->id :rasta) document card)
                (mt/user-http-request :rasta :put 204 "bookmark/ordering"
                                      {:orderings [{:type "document" :item_id (u/the-id document)}
                                                   {:type "card" :item_id (u/the-id card)}]})
                (is (= ["document" "card"]
                       (map :type (mt/user-http-request :rasta :get 200 "bookmark"))))))))))))

(deftest document-bookmarks-archived-test
  (testing "Document bookmarks on archived documents"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Test Collection"}
                   :model/Document archived-document {:name "Archived Document"
                                                      :collection_id coll-id
                                                      :archived true}]
      (bookmark-models (mt/user->id :rasta) archived-document)
      (testing "archived documents don't appear in bookmark list"
        (is (empty? (filter #(= (:type %) "document")
                            (mt/user-http-request :rasta :get 200 "bookmark"))))))))

(deftest exploration-bookmarks-test
  (testing "Exploration bookmarks"
    (mt/with-model-cleanup [:model/Collection]
      (let [[{coll-id :id}] (collection/create-collections! [{:name "Test Collection"}])]
        (mt/with-temp [:model/Exploration exploration {:name "Test Exploration" :collection_id coll-id}]
          (testing "can bookmark an exploration"
            (is (= (u/the-id exploration)
                   (->> (mt/user-http-request :rasta :post 200 (str "bookmark/exploration/" (u/the-id exploration)))
                        :exploration_id))))
          (testing "exploration appears in bookmark list"
            (let [result (mt/user-http-request :rasta :get 200 "bookmark")
                  exploration-bookmark (first (filter #(= (:type %) "exploration") result))]
              (is (some? exploration-bookmark))
              (is (= "Test Exploration" (:name exploration-bookmark)))
              (is (= (u/the-id exploration) (:item_id exploration-bookmark)))))
          (testing "can delete exploration bookmark"
            (mt/user-http-request :rasta :delete 204 (str "bookmark/exploration/" (u/the-id exploration)))
            (is (empty? (filter #(= (:type %) "exploration")
                                (mt/user-http-request :rasta :get 200 "bookmark")))))
          (testing "exploration bookmarks are included in ordering"
            (mt/with-temp [:model/Card card {:name "Test Card"}]
              (mt/with-model-cleanup [:model/BookmarkOrdering]
                (bookmark-models (mt/user->id :rasta) exploration card)
                (mt/user-http-request :rasta :put 204 "bookmark/ordering"
                                      {:orderings [{:type "exploration" :item_id (u/the-id exploration)}
                                                   {:type "card" :item_id (u/the-id card)}]})
                (is (= ["exploration" "card"]
                       (map :type (mt/user-http-request :rasta :get 200 "bookmark"))))))))))))

(deftest exploration-bookmarks-archived-test
  (testing "Exploration bookmarks on archived explorations"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "Test Collection"}
                   :model/Exploration archived-exploration {:name "Archived Exploration"
                                                            :collection_id coll-id
                                                            :archived true}]
      (bookmark-models (mt/user->id :rasta) archived-exploration)
      (testing "archived explorations don't appear in bookmark list"
        (is (empty? (filter #(= (:type %) "exploration")
                            (mt/user-http-request :rasta :get 200 "bookmark"))))))))

(deftest data-analyst-transforms-collection-bookmark-test
  (testing "GET /api/bookmark lists transforms Collection bookmarked by data analyst"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection         {coll-id :id} {:name "Transforms folder" :namespace "transforms"}
                     :model/CollectionBookmark _             {:user_id (mt/user->id :rasta) :collection_id coll-id}]
        (let [bookmarked-ids #(into #{} (map :item_id) (mt/user-http-request :rasta :get 200 "bookmark"))]
          (is (not (contains? (bookmarked-ids) coll-id)))
          (perms.tu/with-data-analyst-role! (mt/user->id :rasta)
            (is (contains? (bookmarked-ids) coll-id))))))))
