(ns metabase-enterprise.remote-sync.api-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.git :as git]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.remote-sync.sync :as sync]
   [metabase-enterprise.remote-sync.task.auto-import :as auto-import]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase-enterprise.remote-sync.util :as remote-sync.util]
   [metabase-enterprise.transforms-python.models.python-library :as python-library]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.test-utils :as collections.tu]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.curation :as metabot.curation]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as card]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:remote-sync}
                        (remote-sync.tu/with-tasks-on-this-thread (thunk)))))

(defn- push!
  "Pushes the synced content to `main` through the API, returning the ended task."
  []
  (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export"
                                                {:message "Push synced content"})]
    (remote-sync.tu/wait-for-task! task_id)))

(defn- rename-remotely!
  "Renames `card` to `new-name` in its YAML file at the tip of `branch`, `main` by default, of the repository of `url`,
  as another instance would."
  ([url card new-name]
   (rename-remotely! url "main" card new-name))
  ([url branch card new-name]
   (let [path (remote-sync.tu/entity-path! url branch card)]
     (remote-sync.tu/commit! url branch {path (str/replace (remote-sync.tu/read-file! url branch path)
                                                           (str "name: " (:name card))
                                                           (str "name: " new-name))}))))

(deftest endpoints-require-superuser-test
  (doseq [path ["ee/remote-sync/has-synced-content"
                "ee/remote-sync/is-dirty" "ee/remote-sync/dirty" "ee/remote-sync/current-task"
                "ee/remote-sync/branches" "ee/remote-sync/has-remote-changes"]]
    (testing path
      (mt/user-http-request :rasta :get 403 path)))
  (testing "ee/remote-sync/export-preflight"
    (mt/user-http-request :rasta :get 403 "ee/remote-sync/export-preflight"))
  (mt/with-temporary-setting-values [git-sync-url nil]
    (let [task-count (t2/count :model/RemoteSyncTask)]
      (doseq [[method path body] [[:post "ee/remote-sync/import" {}]
                                  [:post "ee/remote-sync/export" {}]
                                  [:post "ee/remote-sync/stash" {:new_branch "stashed" :message "Stash"}]
                                  [:put "ee/remote-sync/settings" {:git-sync-url "https://example.com/repo.git"}]
                                  [:post "ee/remote-sync/current-task/cancel" {}]
                                  [:post "ee/remote-sync/test-connection"
                                   {:git-sync-url "https://example.com/repo.git"}]]]
        (testing path
          (mt/user-http-request :rasta method 403 path body)))
      (testing "a refused request changes nothing"
        (is (= task-count (t2/count :model/RemoteSyncTask)))
        (is (nil? (t2/select-one-fn :value :model/Setting :key "git-sync-url")))))))

(deftest has-synced-content-test
  (doseq [url [nil "https://example.com/repo.git"]
          has-content? [false true]]
    (mt/with-temporary-setting-values [git-sync-url url]
      (mt/with-dynamic-fn-redefs [sync/has-synced-content? (constantly has-content?)]
        (is (= {:has_synced_content has-content?}
               (mt/user-http-request :crowberto :get 200 "ee/remote-sync/has-synced-content")))))))

(deftest settings-test
  (remote-sync.tu/with-repository [url]
    (mt/with-temporary-setting-values [git-sync-url    nil
                                       git-sync-token  nil
                                       git-sync-branch nil
                                       git-sync-type   :read-write]
      (mt/with-temp [:model/Collection collection {:name "To sync" :location "/"}]
        (testing "saving the settings checks the repository, syncs the default branch, and the given collections"
          (is (= {:success true}
                 (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                       {:git-sync-url  url
                                        :git-sync-type "read-write"
                                        :collections      {(:id collection) true}})))
          (is (= "main" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch")))
          (is (true? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id collection)))))
        (testing "a repository URL with a scheme other than http, https or file is refused"
          (doseq [branch ["main" ""]]
            (is (re-find #"Use an HTTP or HTTPS repository URL"
                         (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                               {:git-sync-url "ftp://example.com/repo.git"
                                                :git-sync-branch branch})))))
        (testing "a branch the repository lacks is refused"
          (is (re-find #"The repository has no branch missing"
                       (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                             {:git-sync-url url :git-sync-branch "missing"}))))
        (testing "a blank URL turns remote sync off and stops syncing collections"
          (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-url ""})
          (is (false? (mt/user-http-request :crowberto :get 200 "setting/git-sync-enabled")))
          (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id collection)))))))))

(deftest read-only-settings-save-pull-test
  (remote-sync.tu/with-repository [url]
    (mt/with-temporary-setting-values [git-sync-url         nil
                                       git-sync-token       nil
                                       git-sync-branch      nil
                                       git-sync-type        :read-write
                                       git-sync-auto-import false]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (testing "setting up read-only instance pulls its branch"
          (let [{:keys [task_id]} (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                                        {:git-sync-url url :git-sync-type "read-only"})]
            (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id)))))
        (testing "saving setting that keeps repository, branch and type does not pull"
          (is (= {:success true}
                 (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                       {:git-sync-auto-import true}))))))))

(deftest mark-official-settings-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-setting-values [git-sync-mark-official nil]
        (let [mark-official #(:git-sync-mark-official (mt/user-http-request :rasta :get 200 "session/properties"))]
          (testing "git-sync-mark-official is on by default"
            (is (true? (mark-official))))
          (testing "saving the git integration settings can turn git-sync-mark-official off"
            (is (= {:success true}
                   (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                         {:git-sync-mark-official false})))
            (is (false? (mark-official))))
          (testing "turning git sync off turns git-sync-mark-official back on"
            (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-url ""})
            (is (true? (mark-official)))))))))

(deftest mark-official-setting-requires-admin-test
  (mt/with-additional-premium-features #{:advanced-permissions}
    (mt/with-user-in-groups [group   {:name "Settings managers"}
                             manager [group]]
      (perms/grant-application-permissions! group :setting)
      (testing "a settings manager can change site-name"
        (mt/with-temporary-setting-values [site-name "Metabase"]
          (mt/user-http-request manager :put 204 "setting/site-name" {:value "Test Site"})))
      (testing "a settings manager who isn't an admin can't change whether synced content is marked as official"
        (mt/with-temporary-setting-values [git-sync-mark-official true]
          (mt/user-http-request manager :put 403 "setting/git-sync-mark-official" {:value false})
          (is (true? (remote-sync.settings/git-sync-mark-official)))))
      (testing "an admin can change whether synced content is marked as official"
        (mt/with-temporary-setting-values [git-sync-mark-official true]
          (mt/user-http-request :crowberto :put 204 "setting/git-sync-mark-official" {:value false})
          (is (false? (remote-sync.settings/git-sync-mark-official))))))))

(defn- do-with-mark-official-content
  "Calls `f` with a map from Card id to name of four Cards, in a read-write git sync setup with a search index: one in
  an Official collection, one in a synced collection, one verified, and one with no curation signal."
  [f]
  (mt/with-additional-premium-features #{:official-collections :content-verification}
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (search.tu/with-temp-index-table-if-supported
          (mt/with-temp [:model/Collection official      {:name "Official" :location "/" :authority_level "official"}
                         :model/Collection synced        {:name "Synced" :location "/" :is_remote_synced true}
                         :model/Collection plain         {:name "Plain" :location "/"}
                         :model/Card       official-card {:name          "markofficial official card"
                                                          :collection_id (:id official)}
                         :model/Card       synced-card   {:name "markofficial synced card" :collection_id (:id synced)}
                         :model/Card       verified-card {:name "markofficial verified card" :collection_id (:id plain)}
                         :model/Card       plain-card    {:name "markofficial plain card" :collection_id (:id plain)}]
            (mt/user-http-request :crowberto :post 200 "moderation-review" {:moderated_item_id   (:id verified-card)
                                                                            :moderated_item_type "card"
                                                                            :status              "verified"})
            (f (into {} (map (juxt :id :name)) [official-card synced-card verified-card plain-card]))))))))

(deftest metabot-curation-follows-mark-official-test
  (do-with-mark-official-content
   (fn [card-names]
     (let [metabot-names #(into #{}
                                (map (comp card-names second))
                                (metabot.curation/curated-ids (for [id (keys card-names)] ["card" id])))]
       (testing "while synced content isn't official, Metabot curates Official collections and verified items"
         (mt/with-temporary-setting-values [git-sync-mark-official false]
           (is (= #{"markofficial official card" "markofficial verified card"} (metabot-names)))))
       (testing "while synced content is official, Metabot curates only synced content"
         (mt/with-temporary-setting-values [git-sync-mark-official true]
           (is (= #{"markofficial synced card"} (metabot-names)))))))))

(deftest search-curated-filter-follows-mark-official-test
  (do-with-mark-official-content
   (fn [_card-names]
     (search.tu/with-appdb-search-and-legacy-search
       (let [search-curated #(mt/user-http-request :crowberto :get 200 "search"
                                                   :q "markofficial" :models "card" :curated true)
             curated-names  #(set (map :name (:data (search-curated))))]
         (testing (:engine (search-curated))
           (testing "while synced content isn't official, Official collections and verified items are curated"
             (mt/with-temporary-setting-values [git-sync-mark-official false]
               (is (= #{"markofficial official card" "markofficial verified card"} (curated-names)))))
           (testing "while synced content is official, only synced content is curated"
             (mt/with-temporary-setting-values [git-sync-mark-official true]
               (is (= #{"markofficial synced card"} (curated-names)))))))))))

(deftest search-curated-flag-follows-mark-official-test
  (do-with-mark-official-content
   (fn [_]
     (search.tu/with-appdb-search-if-available-without-fallback
       (are [mark-official? expected]
            (= expected
               (mt/with-temporary-setting-values [git-sync-mark-official mark-official?]
                 (u/index-by :name :curated
                             (:data (mt/user-http-request :crowberto :get 200 "search"
                                                          :q "markofficial" :models "card")))))
         true  {"markofficial synced card"   true
                "markofficial official card" false
                "markofficial verified card" false
                "markofficial plain card"    false}
         false {"markofficial synced card"   false
                "markofficial official card" true
                "markofficial verified card" true
                "markofficial plain card"    false})))))

(deftest settings-failed-repository-check-leaves-nothing-configured-test
  (mt/with-temporary-setting-values [git-sync-url    nil
                                     git-sync-token  nil
                                     git-sync-branch nil
                                     git-sync-type   :read-write]
    (mt/with-temp [:model/Collection collection {:name "To sync" :location "/"}]
      (testing "a repository that can't be reached is refused and leaves remote sync not configured"
        (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                              {:git-sync-url  "file:///does/not/exist"
                               :git-sync-type "read-only"
                               :collections      {(:id collection) true}})
        (is (false? (mt/user-http-request :crowberto :get 200 "setting/git-sync-enabled")))
        (is (nil? (mt/user-http-request :crowberto :get 204 "setting/git-sync-url")))
        (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id collection))))))))

(deftest settings-default-branch-lookup-outside-transaction-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (let [lookups (atom [])
            real    (mt/original-fn #'remote-sync.util/default-branch)]
        (mt/with-dynamic-fn-redefs [remote-sync.util/default-branch (fn [settings]
                                                                      (swap! lookups conj (mdb/in-transaction?))
                                                                      (real settings))]
          (testing "blank branch is resolved to repository's default branch before settings transaction"
            (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-branch ""})
            (is (= "main" (remote-sync.settings/git-sync-branch)))
            (is (= [false] @lookups))))))))

(deftest read-only-setup-replaces-library-with-branch-test
  (testing "read-only setup from branch without Library removes the synced Library and its content"
    (remote-sync.tu/with-repository [url]
      (mt/with-model-cleanup [:model/Card :model/Collection :model/RemoteSyncTask]
        (mt/with-additional-premium-features #{:remote-sync :library}
          (mt/with-temporary-setting-values [git-sync-url nil git-sync-branch nil git-sync-type nil]
            (let [library (collection/create-library-collection!)
                  metrics (t2/select-one :model/Collection :type collection/library-metrics-collection-type)
                  mp      (mt/metadata-provider)]
              (mt/with-temp [:model/Card card {:name          "Revenue metric"
                                               :type          :metric
                                               :collection_id (:id metrics)
                                               :dataset_query (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                             (lib/count))}]
                (let [{:keys [task_id]} (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                                              {:git-sync-url    url
                                                               :git-sync-branch "main"
                                                               :git-sync-type   "read-only"
                                                               :collections        nil})]
                  (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
                (is (not (t2/exists? :model/Collection :id (:id library))))
                (is (not (t2/exists? :model/Card :id (:id card))))))))))))

(deftest settings-null-url-turns-off-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection collection {:name "Synced" :location "/" :is_remote_synced true}]
        (is (true? (mt/user-http-request :crowberto :get 200 "setting/git-sync-enabled")))
        (testing "a null URL, which the Turn off button sends, turns remote sync off and stops syncing collections"
          (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-url nil})
          (is (false? (mt/user-http-request :crowberto :get 200 "setting/git-sync-enabled")))
          (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id collection)))))))))

(deftest test-connection-test
  (remote-sync.tu/with-repository [url]
    (testing "a reachable repository passes"
      (is (= {:status "success"}
             (mt/user-http-request :crowberto :post 200 "ee/remote-sync/test-connection" {:git-sync-url url}))))
    (testing "a repository that can't be reached fails"
      (mt/user-http-request :crowberto :post 400 "ee/remote-sync/test-connection"
                            {:git-sync-url (str url "-missing")}))))

(deftest settings-accept-remote-sync-keys-test
  (remote-sync.tu/with-repository [url]
    (mt/with-temporary-setting-values [git-sync-url    nil
                                       git-sync-token  nil
                                       git-sync-branch nil
                                       git-sync-type   :read-write]
      (testing "settings sent under their remote-sync-* names are saved"
        (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                              {:remote-sync-url url :remote-sync-type "read-write" :remote-sync-branch "main"})
        (is (= [url "main" :read-write]
               [(remote-sync.settings/git-sync-url)
                (remote-sync.settings/git-sync-branch)
                (remote-sync.settings/git-sync-type)])))
      (testing "a remote-sync-* key alone is checked like its git-sync-* key"
        (is (re-find #"The repository has no branch missing"
                     (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                           {:remote-sync-url url :remote-sync-branch "missing"}))))
      (testing "a git-sync-* key wins over its remote-sync-* name in the same body"
        (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                              {:git-sync-url url :git-sync-branch "main" :remote-sync-branch "missing"})
        (is (= "main" (remote-sync.settings/git-sync-branch)))))))

(deftest test-connection-accepts-remote-sync-keys-test
  (remote-sync.tu/with-repository [url]
    (testing "a remote-sync-url alone is the repository checked"
      (is (re-find #"Couldn't find the repository"
                   (mt/user-http-request :crowberto :post 400 "ee/remote-sync/test-connection"
                                         {:remote-sync-url (str url "-missing")}))))
    (testing "a git-sync-url wins over a remote-sync-url in the same body"
      (is (= {:status "success"}
             (mt/user-http-request :crowberto :post 200 "ee/remote-sync/test-connection"
                                   {:git-sync-url url :remote-sync-url (str url "-missing")}))))))

(deftest push-and-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (testing "the synced content not pushed yet is dirty"
            (is (= {:is_dirty true} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty")))
            (is (=? {:dirty [{:id (:id card) :name "Synced card" :model "card" :sync_status "create"
                              :data {:collection {:id (:id synced) :name "Synced"}}}]}
                    (update (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")
                            :dirty #(filterv (comp #{"card"} :model) %)))))
          (testing "a push commits it, after which nothing is dirty and the remote has no changes"
            (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export"
                                                          {:message "Push synced content"})]
              (is (=? {:id task_id :status "successful" :outcome {:kind "pushed"}}
                      (remote-sync.tu/wait-for-task! task_id))))
            (is (some? (remote-sync.tu/entity-path! url "main" card)))
            (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty")))
            (is (=? {:has_changes false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/has-remote-changes"))))
          (testing "a pull loads the changes of the remote"
            (let [path (remote-sync.tu/entity-path! url "main" card)]
              (remote-sync.tu/commit! url "main" {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                    "name: Synced card" "name: Renamed remotely")}))
            (is (=? {:has_changes true} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/has-remote-changes")))
            (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" {})]
              (is (=? {:id task_id :status "successful" :outcome {:kind "pulled"}}
                      (remote-sync.tu/wait-for-task! task_id))))
            (is (= "Renamed remotely" (t2/select-one-fn :name :model/Card :id (:id card))))))))))

(deftest dirty-parents-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection        synced  {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Table             table   {:db_id         (mt/id)
                                                       :name          "synced_table"}
                     :model/Field             field   {:table_id (:id table) :name "id" :base_type :type/Integer}
                     :model/TableUserSettings _       {:table_id (:id table) :is_published true :collection_id (:id synced)}
                     :model/FieldUserSettings fs      {:field_id (:id field) :description "Synced"}
                     :model/Segment           segment {:name       "Synced segment"
                                                       :definition (let [mp (mt/metadata-provider)]
                                                                     (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                                         (lib/filter (lib/= (lib.metadata/field mp (:id field)) 1))))}]
        (testing "the changes of a table's segments and fields carry their table and its collection in their data"
          (is (=? [{:model "fieldusersettings"
                    :id    (:id fs)
                    :data  {:field {:table {:id (:id table) :name "synced_table" :collection {:id (:id synced)}}}}}
                   {:model "segment"
                    :id    (:id segment)
                    :data  {:table {:id (:id table) :name "synced_table" :collection {:id (:id synced)}}}}]
                  (->> (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))
                       (filter (comp #{["fieldusersettings" (:id fs)] ["segment" (:id segment)]} (juxt :model :id)))
                       (filter (comp #{"fieldusersettings" "segment"} :model))
                       (sort-by :model)))))))))

(deftest dirty-lists-library-sub-collections-test
  (mt/with-empty-h2-app-db!
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (let [library (collection/create-library-collection!)]
          (collection/update-collections! [{:id (:id library) :is_remote_synced true}] nil)
          (testing "the sub-collections of the Library are listed with the Library among their ancestors"
            (is (=? {:data {:effective_ancestors [{:id "root"}
                                                  {:id (:id library) :is_library_root true :is_remote_synced true}]}}
                    (some #(when (= "library-data" (get-in % [:data :type])) %)
                          (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))))))))))

(deftest dirty-lists-trashed-sub-collection-by-name-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Collection folder {:name "Deleted folder" :is_remote_synced true :location (str "/" (:id synced) "/")}
                     :model/Card       _      {:name "Card in folder" :collection_id (:id folder)}]
        (push!)
        (mt/user-http-request :crowberto :put 200 (str "collection/" (:id folder)) {:archived true})
        (let [dirty (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))]
          (testing "the trashed sub-collection is listed under its own name, not as the root"
            (is (=? [{:id (:id folder) :model "collection" :name "Deleted folder" :sync_status "removed"
                      :data {:id (:id folder) :name "Deleted folder"}}]
                    (filter #(= "collection" (:model %)) dirty)))))))))

(deftest dirty-lists-snippet-in-snippets-root-test
  (collections.tu/with-library-synced
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (let [dirty (fn [model id]
                      (filterv (comp #{[model id]} (juxt :model :id))
                               (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))]
          (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                         :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
            (testing "the local changes list a new card in a synced collection"
              (is (=? [{:name "Synced card" :sync_status "create"}] (dirty "card" (:id card)))))
            (mt/with-temp [:model/NativeQuerySnippet snippet {:name "Root snippet"}]
              (testing "the local changes list a new snippet in the root of the snippets namespace"
                (is (=? [{:name "Root snippet" :sync_status "create"}] (dirty "nativequerysnippet" (:id snippet))))))))))))

(deftest trash-question-used-by-synced-dashboard-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection    synced    {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card          card      {:name "Synced question" :collection_id (:id synced)}
                       :model/Dashboard     dashboard {:name "Synced dashboard" :collection_id (:id synced)}
                       :model/DashboardCard _         {:dashboard_id (:id dashboard) :card_id (:id card)}]
          (is (=? {:status "successful"} (push!)))
          (testing "trashing a synced question that a synced dashboard uses is accepted (#73831)"
            (is (=? {:archived true}
                    (mt/user-http-request :crowberto :put 200 (str "card/" (:id card)) {:archived true}))))
          (testing "the next push is refused, naming the dashboard that uses the trashed question"
            (is (=? {:status        "errored"
                     :error_message #"Synced dashboard uses Card .+, which isn't synced\. Sync it too, or remove the reference\."}
                    (push!)))))))))

(deftest dimension-push-and-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection        synced    {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Table             table     {:db_id         (mt/id)
                                                           :name          "synced_table"}
                       :model/Field             field     {:table_id (:id table) :name "user_id" :base_type :type/Integer}
                       :model/Field             target    {:table_id (:id table) :name "user_name" :base_type :type/Text}
                       :model/TableUserSettings _         {:table_id (:id table) :is_published true :collection_id (:id synced)}
                       :model/Dimension         dimension {:field_id                (:id field)
                                                           :name                    "User"
                                                           :type                    :external
                                                           :human_readable_field_id (:id target)}]
          (testing "a remapping of a synced table's field is dirty, with its field, table and collection in its data"
            (is (=? [{:model       "dimension"
                      :id          (:id dimension)
                      :name        "User"
                      :sync_status "create"
                      :data        {:field {:id    (:id field)
                                            :table {:id (:id table) :collection {:id (:id synced)}}}}}]
                    (filter (comp #{"dimension"} :model)
                            (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))))
          (testing "a push commits the remapping with its human-readable field by name, after which nothing is dirty"
            (is (=? {:status "successful" :outcome {:kind "pushed"}} (push!)))
            (let [yaml (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" dimension))]
              (is (re-find #"(?s)human_readable_field_id:.*synced_table.*user_name" yaml))
              (is (not (re-find (re-pattern (str "human_readable_field_id: " (:id target) "\\b")) yaml))))
            (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty"))))
          (testing "a pull loads the remapping changed remotely, with its human-readable field by its local id"
            (rename-remotely! url dimension "Renamed remotely")
            (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" {})]
              (is (=? {:status "successful" :outcome {:kind "pulled"}}
                      (remote-sync.tu/wait-for-task! task_id))))
            (is (=? {:name "Renamed remotely" :type :external :human_readable_field_id (:id target)}
                    (t2/select-one :model/Dimension :id (:id dimension)))))
          (testing "a remapping removed locally is dirty, and a push removes its file"
            (let [path (remote-sync.tu/entity-path! url "main" dimension)]
              (t2/delete! :model/Dimension :id (:id dimension))
              (is (=? [{:model "dimension" :sync_status "delete"}]
                      (filter (comp #{"dimension"} :model)
                              (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))))
              (is (=? {:status "successful" :outcome {:kind "pushed"}} (push!)))
              (is (not (contains? (set (remote-sync.tu/files! url "main")) path))))))))))

(deftest dimension-removed-remotely-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection        synced    {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Table             table     {:db_id         (mt/id)
                                                           :name          "synced_table"}
                       :model/Field             field     {:table_id (:id table) :name "id" :base_type :type/Integer}
                       :model/TableUserSettings _         {:table_id (:id table) :is_published true :collection_id (:id synced)}
                       :model/Dimension         dimension {:field_id (:id field) :name "Remapped id" :type :internal}]
          (is (=? {:status "successful" :outcome {:kind "pushed"}} (push!)))
          (testing "a remapping whose file is removed remotely is deleted by a pull"
            (remote-sync.tu/commit! url "main" {(remote-sync.tu/entity-path! url "main" dimension) nil})
            (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" {})]
              (is (=? {:status "successful" :outcome {:kind "pulled"}}
                      (remote-sync.tu/wait-for-task! task_id))))
            (is (not (t2/exists? :model/Dimension :id (:id dimension))))))))))

(deftest dimension-of-unsynced-table-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection        _synced     {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Collection        unsynced    {:name "Unsynced" :location "/"}
                     :model/Table             unpublished {:db_id (mt/id) :name "unpublished_table"}
                     :model/Table             elsewhere   {:db_id         (mt/id)
                                                           :name          "elsewhere_table"}
                     :model/Field             field-1     {:table_id (:id unpublished) :name "id" :base_type :type/Integer}
                     :model/Field             field-2     {:table_id (:id elsewhere) :name "id" :base_type :type/Integer}
                     :model/TableUserSettings _           {:table_id      (:id unpublished)
                                                           :is_published  false}
                     :model/TableUserSettings _           {:table_id      (:id elsewhere)
                                                           :is_published  true
                                                           :collection_id (:id unsynced)}
                     :model/Dimension         _           {:field_id (:id field-1) :name "Unpublished" :type :internal}
                     :model/Dimension         _           {:field_id (:id field-2) :name "Elsewhere" :type :internal}]
        (testing "remappings of unpublished tables and of tables published in unsynced collections are not dirty"
          (is (empty? (filter (comp #{"dimension"} :model)
                              (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))))))))

(deftest data-app-bundle-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-additional-premium-features #{:data-apps}
        (mt/with-model-cleanup [:model/RemoteSyncTask]
          (mt/with-temp [:model/DataApp _ {:slug        "bundled-app"
                                           :bundle_path "dist/index.js"
                                           :bundle      (.getBytes "console.log(1);" "UTF-8")}]
            (testing "a changed data app is named by its slug, which its Data Studio URL takes"
              (is (=? [{:model "dataapp" :name "bundled-app"}]
                      (filter (comp #{"dataapp"} :model)
                              (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))))
            (testing "a push writes the bundle of a data app, after which the app isn't changed"
              (push!)
              (is (= "console.log(1);"
                     (remote-sync.tu/read-file! url "main" "data_apps/bundled-app/dist/index.js")))
              (is (not-any? (comp #{"dataapp"} :model)
                            (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")))))))))))

(deftest read-only-instance-refuses-push-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-setting-values [git-sync-type :read-only]
        (mt/user-http-request :crowberto :post 400 "ee/remote-sync/export" {})))))

(deftest pull-keeps-synced-branch-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
        (testing "a pull naming another branch succeeds and keeps the synced branch"
          (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import"
                                                        {:branch "feature" :force true})]
            (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
          (is (= "main" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch"))))))))

(deftest branches-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (testing "the branches of the repository are listed"
        (is (= {:items ["main"]} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/branches")))))))

(deftest stash-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (testing "stashing pushes the synced content to a new branch and keeps syncing the synced branch"
            (let [version           (tasks/base-version)
                  {:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/stash"
                                                          {:new_branch "stashed" :message "Stash"})]
              (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id)))
              (is (some? (remote-sync.tu/entity-path! url "stashed" card)))
              (is (nil? (remote-sync.tu/entity-path! url "main" card)))
              (is (= "main" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch")))
              (is (= version (tasks/base-version)))
              (is (= {:is_dirty true} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty"))))))))))

(deftest stash-refuses-branch-created-elsewhere-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       _card  {:name "Synced card" :collection_id (:id synced)}]
          (let [initial (remote-sync.tu/tip! url "main")]
            (is (=? {:status "successful"} (push!)))
            (testing "another instance creates the branch on the remote, from a clone of its own"
              (mt/with-temporary-setting-values [git-sync-token "another-instance"]
                (with-open [elsewhere (git/repository)]
                  (protocol/create-branch! elsewhere "taken" initial))))
            (testing "stashing to that name fails its task and leaves the branch where it was"
              (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/stash"
                                                            {:new_branch "taken" :message "Stash"})]
                (is (=? {:status "errored" :error_message "The branch taken already exists. Choose another name."}
                        (remote-sync.tu/wait-for-task! task_id))))
              (is (= initial (remote-sync.tu/tip! url "taken"))))))))))

(deftest cancel-without-task-test
  (testing "there is nothing to cancel when no task runs"
    (mt/with-model-cleanup [:model/RemoteSyncTask]
      (t2/delete! :model/RemoteSyncTask)
      (mt/user-http-request :crowberto :post 400 "ee/remote-sync/current-task/cancel"))))

(deftest dirty-statement-count-test
  (testing "GET /api/ee/remote-sync/dirty costs as many statements for 10 cards as for 40, each in its own synced collection"
    (let [statements (fn [n]
                       (remote-sync.tu/with-repository [url]
                         (remote-sync.tu/with-remote-sync [url :read-write]
                           (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}]
                             (mt/with-model-cleanup [:model/Card :model/Collection]
                               (let [mp             (mt/metadata-provider)
                                     collection-ids (t2/insert-returning-pks! :model/Collection
                                                                              (for [i (range n)]
                                                                                {:name             (str "Synced " i)
                                                                                 :is_remote_synced true
                                                                                 :location         (str "/" (:id synced) "/")}))]
                                 (t2/insert! :model/Card (map-indexed (fn [i collection-id]
                                                                        (assoc (mt/with-temp-defaults :model/Card)
                                                                               :name          (str "Synced card " i)
                                                                               :collection_id collection-id
                                                                               :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))))
                                                                      collection-ids))
                                 (is (= n (count (filter (comp #{"card"} :model)
                                                         (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))))
                                 (t2/with-call-count [call-count]
                                   (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")
                                   (call-count))))))))]
      (is (= (statements 10) (statements 40))))))

(deftest dirty-with-unknown-base-version-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       _      {:name "Synced card" :collection_id (:id synced)}
                       :model/RemoteSyncTask _  {:sync_task_type "export" :version "0000000000000000000000000000000000000000"
                                                 :started_at [:now] :ended_at [:now]}]
          (testing "all synced content is dirty when the repository lacks the version of the last sync"
            (is (= {:is_dirty true} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty")))
            (is (=? {:dirty [{:name "Synced card" :sync_status "create"}]}
                    (update (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty")
                            :dirty #(filterv (comp #{"card"} :model) %))))))))))

(deftest settings-refuse-nested-collections-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection parent {:name "Parent" :location "/"}
                     :model/Collection child  {:name "Child" :location (format "/%d/" (:id parent))}]
        (testing "only top-level collections can be synced"
          (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings" {:collections {(:id child) true}})
          (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id child))))
          (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:collections {(:id parent) true}})
          (is (true? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id parent)))))))))

(deftest settings-sync-keeps-authority-level-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection official {:name "Official" :location "/" :authority_level "official"}
                     :model/Collection child    {:name            "Official child"
                                                 :location        (format "/%d/" (:id official))
                                                 :authority_level "official"}]
        (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:collections {(:id official) true}})
        (testing "a synced collection and its sub-collections stay official"
          (is (= {(:id official) {:is_remote_synced true :authority_level :official}
                  (:id child)    {:is_remote_synced true :authority_level :official}}
                 (t2/select-pk->fn #(select-keys % [:is_remote_synced :authority_level])
                                   :model/Collection :id [:in [(:id official) (:id child)]]))))))))

(deftest settings-collections-statement-count-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Collection]
        (let [top-level  (fn [n prefix]
                           (let [ids (t2/insert-returning-pks! :model/Collection
                                                               (for [i (range n)] {:name (str prefix " " i) :location "/"}))]
                             {:ids      ids
                              :children (t2/insert-returning-pks! :model/Collection
                                                                  (for [id ids] {:name     (str prefix " child " id)
                                                                                 :location (str "/" id "/")}))}))
              synced     (fn [{:keys [ids children]}]
                           (t2/select-pks-set :model/Collection :id [:in (concat ids children)] :is_remote_synced true))
              statements (fn [n synced?]
                           (let [{:keys [ids] :as collections} (top-level n (str "Settings " n " " synced?))]
                             (when-not synced?
                               (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                                     {:collections (zipmap ids (repeat true))}))
                             (t2/with-call-count [call-count]
                               (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                                     {:collections (zipmap ids (repeat synced?))})
                               (u/prog1 (call-count)
                                 (is (= (if synced? (* 2 n) 0) (count (synced collections))))))))]
          (statements 2 true)
          (testing "PUT /api/ee/remote-sync/settings costs as many statements for 10 top-level collections as for 40"
            (is (= (statements 10 true) (statements 40 true))))
          (testing "and as many to stop syncing them"
            (is (= (statements 10 false) (statements 40 false))))
          (testing "a request naming one nested collection among top-level ones is refused and syncs none of them"
            (let [{:keys [ids children] :as collections} (top-level 3 "Refused")]
              (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                    {:collections (assoc (zipmap ids (repeat true)) (first children) true)})
              (is (empty? (synced collections))))))))))

(deftest settings-choose-whether-library-and-transforms-sync-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-setting-values [git-sync-transforms true]
        (mt/with-temp [:model/Collection library {:name "Library" :location "/" :type "library" :is_remote_synced true}]
          (doseq [[transforms-key synced?] [[:git-sync-transforms false] [:remote-sync-transforms true]]]
            (testing (str "the Library and transforms, under " transforms-key ", are set to " synced?)
              (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                    {transforms-key synced? :collections {(:id library) synced?}})
              (is (= [synced? synced?] [(remote-sync/library-synced?) (remote-sync/transforms-synced?)])))))))))

(deftest settings-switch-to-read-only-keeps-worktrees-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "main"}]
        (testing "read-write instance with worktree switches to read-only and keeps it"
          (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-type :read-only})
          (is (= "read-only" (:git-sync-type (mt/user-http-request :crowberto :get 200 "session/properties"))))
          (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id)))))))

(deftest turning-off-with-worktrees-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "main"}]
        (testing "admin working in worktree can't turn git integration off"
          (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
          (is (= "Git integration settings can only be changed in the default worktree."
                 (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings" {:git-sync-url nil})))
          (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
          (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id nil}))
        (testing "turning off in main app is refused while a worktree exists"
          (is (= "Delete the worktrees first, then turn the git integration off."
                 (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                       {:git-sync-url nil :git-sync-type :read-only})))
          (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
          (is (true? (mt/user-http-request :crowberto :get 200 "setting/git-sync-enabled"))))
        (testing "turning off in main app works once the worktrees are deleted"
          (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" worktree-id))
          (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                {:git-sync-url nil :git-sync-type :read-only})
          (is (false? (mt/user-http-request :crowberto :get 200 "setting/git-sync-enabled")))
          (is (t2/exists? :model/RemoteSyncWorktree :is_default true)))))))

(deftest settings-allow-read-only-setup-while-off-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temporary-setting-values [git-sync-url nil]
          (mt/with-temp [:model/RemoteSyncWorktree _ {:branch "main"}]
            (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                  {:git-sync-url url :git-sync-type :read-only})
            (is (= "read-only" (:git-sync-type (mt/user-http-request :crowberto :get 200 "session/properties"))))))))))

(deftest settings-forget-unpushed-changes-of-turned-off-setup-test
  (testing "changes a setup didn't push before it was turned off don't count as changes of the next setup (#81729)"
    (remote-sync.tu/with-repository [url]
      (mt/with-temporary-setting-values [git-sync-url              nil
                                         git-sync-token            nil
                                         git-sync-branch           nil
                                         git-sync-type             :read-write
                                         git-sync-branch-read-only false
                                         git-sync-auto-import      false]
        (mt/with-model-cleanup [:model/RemoteSyncTask]
          (mt/with-temp [:model/Collection collection {:name "Synced before turning off" :location "/"}
                         :model/Card       card       {:name "Never pushed" :collection_id (:id collection)}]
            (let [dirty-card? (fn []
                                (some #(= ["card" (:id card)] [(:model %) (:id %)])
                                      (:dirty (mt/user-http-request :crowberto :get 200 "ee/remote-sync/dirty"))))
                  turn-off!   #(mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                                     {:git-sync-url nil})]
              (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                    {:git-sync-url  url
                                     :git-sync-type "read-write"
                                     :collections   {(:id collection) true}})
              (is (dirty-card?))
              (turn-off!)
              (testing "nothing is dirty while git integration is off"
                (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty"))))
              (testing "publishing from git can be set up, and keeps the content of the earlier setup"
                (let [{:keys [task_id]} (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                                              {:git-sync-url url :git-sync-type "read-only"})]
                  (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
                (is (t2/exists? :model/Card :id (:id card))))
              (testing "git-backed version control set up again doesn't list the content of the earlier setup"
                (turn-off!)
                (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                      {:git-sync-url url :git-sync-type "read-write"})
                (is (not (dirty-card?)))))))))))

(deftest settings-refuse-unsynced-dependencies-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection    synced    {:name "Synced" :location "/"}
                     :model/Collection    unsynced  {:name "Unsynced" :location "/"}
                     :model/Card          card      {:name "Card in Unsynced" :collection_id (:id unsynced)}
                     :model/Dashboard     dashboard {:name "Dashboard in Synced" :collection_id (:id synced)}
                     :model/DashboardCard _         {:dashboard_id (:id dashboard) :card_id (:id card)}]
        (let [synced? #(t2/select-one-fn :is_remote_synced :model/Collection :id (:id %))
              listed  (fn [response]
                        (update response :unsynced_dependencies #(filterv (comp #{(:id card)} :id) %)))]
          (testing "syncing a collection whose content uses content that isn't synced is refused, naming it"
            (is (=? {:error-code            "unsynced-dependencies"
                     :unsynced_dependencies [{:id      (:id card)
                                              :model   "card"
                                              :data    {:name       "Card in Unsynced"
                                                        :collection {:id (:id unsynced) :name "Unsynced"}}
                                              :used_by [{:id    (:id dashboard)
                                                         :model "dashboard"
                                                         :data  {:name "Dashboard in Synced"}}]}]}
                    (listed (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                                  {:collections {(:id synced) true}}))))
            (is (false? (synced? synced))))
          (testing "syncing it together with the collection it depends on is saved"
            (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                  {:collections {(:id synced) true (:id unsynced) true}})
            (is (true? (synced? synced)))
            (is (true? (synced? unsynced))))
          (testing "no longer syncing the collection synced content depends on is refused"
            (is (=? {:unsynced_dependencies [{:id (:id card)}]}
                    (listed (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                                  {:collections {(:id unsynced) false}}))))
            (is (true? (synced? unsynced)))))))))

(deftest export-preflight-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (let [preflight #(mt/user-http-request :crowberto :get 200 "ee/remote-sync/export-preflight")]
            (push!)
            (testing "after a push the remote has no changes, and a push merges cleanly"
              (is (= {:has_changes           false
                      :clean                 true
                      :conflicts             []
                      :summary               {:added 0 :updated 0 :removed 0}
                      :force_push_casualties {:deleted [] :overwritten []}
                      :reason                nil}
                     (preflight))))
            (rename-remotely! url card "Renamed remotely")
            (testing "a remote change merges in, and a force push would overwrite it"
              (is (= {:has_changes           true
                      :clean                 true
                      :conflicts             []
                      :summary               {:added 0 :updated 1 :removed 0}
                      :force_push_casualties {:deleted [] :overwritten ["Renamed remotely"]}
                      :reason                nil}
                     (preflight))))
            (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
            (testing "a local change to the entity the remote changed conflicts"
              (is (=? {:has_changes true :clean false :conflicts ["Renamed locally"]}
                      (preflight))))
            (testing "a remote whose history lacks the version of the last sync was rewritten"
              (mt/with-temp [:model/RemoteSyncTask _ {:sync_task_type "export"
                                                      :version        "0000000000000000000000000000000000000000"
                                                      :started_at     (t/plus (t/offset-date-time) (t/hours 1))
                                                      :ended_at       (t/plus (t/offset-date-time) (t/hours 1))}]
                (is (=? {:has_changes true :reason "history-rewritten"}
                        (preflight)))))))))))

(defn- checked-out-worktree-id
  "The id of the worktree the user `user` works in, as the `:worktree` hydration of the user reads it."
  [user]
  (:id (:worktree (t2/hydrate (t2/select-one :model/User :id (mt/user->id user)) :worktree))))

(deftest worktree-endpoints-require-superuser-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {}]
    (doseq [[method path body] [[:get "ee/remote-sync/worktree" nil]
                                [:get (str "ee/remote-sync/worktree/" worktree-id) nil]
                                [:post "ee/remote-sync/worktree" {:branch "main"}]
                                [:delete (str "ee/remote-sync/worktree/" worktree-id) nil]
                                [:put "ee/remote-sync/checkout" {:worktree_id worktree-id}]]]
      (testing (str method " " path)
        (apply mt/user-http-request :rasta method 403 path (when body [body]))))
    (testing "refused requests change nothing"
      (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
      (is (= mdb/default-worktree-id (checked-out-worktree-id :rasta))))))

(deftest worktree-list-and-get-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id, branch :branch} {}]
    (testing "list has default worktree first, then worktree"
      (let [worktrees (mt/user-http-request :crowberto :get 200 "ee/remote-sync/worktree")]
        (is (=? {:id mdb/default-worktree-id :is_default true} (first worktrees)))
        (is (=? [{:id worktree-id :branch branch :is_default false}]
                (filter (comp #{worktree-id} :id) worktrees)))))
    (testing "worktree is read by id"
      (is (=? {:id worktree-id :branch branch :users []}
              (mt/user-http-request :crowberto :get 200 (str "ee/remote-sync/worktree/" worktree-id)))))
    (testing "unknown worktree is not found"
      (mt/user-http-request :crowberto :get 404 (str "ee/remote-sync/worktree/" (+ worktree-id 1000))))))

(deftest create-worktree-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncWorktree]
        (testing "branch repository lacks is refused"
          (mt/user-http-request :crowberto :post 400 "ee/remote-sync/worktree" {:branch "missing"}))
        (testing "text that git reads as a commit of a branch, or can't read, is refused"
          (doseq [branch ["main^0" "main "]]
            (is (= (format "The branch %s doesn't exist in the repository." branch)
                   (mt/user-http-request :crowberto :post 400 "ee/remote-sync/worktree" {:branch branch})))
            (is (not (t2/exists? :model/RemoteSyncWorktree :branch branch)))))
        (testing "the branch that the main app syncs is refused"
          (is (= "The main app syncs the branch main."
                 (mt/user-http-request :crowberto :post 400 "ee/remote-sync/worktree" {:branch "main"})))
          (is (not (t2/exists? :model/RemoteSyncWorktree :branch "main"))))
        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
        (testing "the branch that an environment variable makes the main app sync is refused"
          (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "tasks"})
          (mt/with-temp-env-var-value! [mb-git-sync-branch "tasks"]
            (is (= "The main app syncs the branch tasks."
                   (mt/user-http-request :crowberto :post 400 "ee/remote-sync/worktree" {:branch "tasks"}))))
          (is (not (t2/exists? :model/RemoteSyncWorktree :branch "tasks"))))
        (let [worktree (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree" {:branch "feature"})]
          (testing "created worktree checks out branch"
            (is (=? {:branch "feature" :creator {:id (mt/user->id :crowberto)} :users []} worktree)))
          (testing "the branch that the main app syncs is refused to a request that works in a worktree"
            (is (= "The main app syncs the branch main."
                   (mt/user-http-request :crowberto :post 400 "ee/remote-sync/worktree"
                                         (worktree.tu/worktree-request-options (:id worktree)) {:branch "main"})))
            (is (not (t2/exists? :model/RemoteSyncWorktree :branch "main"))))
          (testing "a second worktree for the branch is refused"
            (is (= "The branch feature already has a worktree."
                   (mt/user-http-request :crowberto :post 400 "ee/remote-sync/worktree" {:branch "feature"})))
            (is (= 1 (t2/count :model/RemoteSyncWorktree :branch "feature"))))
          (testing "created worktree has built-in rows"
            (mdb/with-worktree-scope (:id worktree)
              (is (t2/exists? :model/Collection :entity_id "trashtrashtrashtrasht"))
              (is (= (mdb/with-default-worktree-scope
                       (t2/select-fn-set :entity_id :model/TransformTag :built_in_type [:not= nil]))
                     (t2/select-fn-set :entity_id :model/TransformTag :built_in_type [:not= nil]))))))))))

(deftest settings-refuse-the-branch-of-a-worktree-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncWorktree]
        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
        (mt/with-temp [:model/RemoteSyncWorktree _ {:branch "main"}]
          (testing "a save that repeats the synced branch is accepted while a worktree has that branch"
            (mt/with-temporary-setting-values [git-sync-auto-import false]
              (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                    {:git-sync-branch "main" :git-sync-auto-import true})
              (is (true? (mt/user-http-request :crowberto :get 200 "setting/git-sync-auto-import")))))
          (testing "a save with a blank branch is accepted while an environment variable sets the synced branch"
            (mt/with-temp-env-var-value! [mb-git-sync-branch "feature"]
              (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-branch ""}))
            (is (= "main" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch")))))
        (let [worktree (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree" {:branch "feature"})]
          (testing "the main app can't switch to the branch of a worktree"
            (is (= "The branch feature has a worktree. Delete the worktree first."
                   (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings" {:git-sync-branch "feature"})))
            (is (= "main" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch"))))
          (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" (:id worktree))))
        (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-branch "feature"})
        (let [worktree (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree" {:branch "main"})]
          (testing "a save that leaves the branch blank is refused while the repository's default branch has a worktree"
            (is (= "The branch main has a worktree. Delete the worktree first."
                   (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings" {:git-sync-branch ""})))
            (is (= "feature" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch"))))
          (testing "a save is accepted while an environment variable sets the branch of a worktree"
            (mt/with-temp-env-var-value! [mb-git-sync-branch "main"]
              (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-branch "main"})))
          (testing "the same save syncs the default branch once the worktree is deleted"
            (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" (:id worktree)))
            (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-branch ""})
            (is (= "main" (mt/user-http-request :crowberto :get 200 "setting/git-sync-branch")))))))))

(deftest settings-refuse-a-branch-that-gets-a-worktree-during-the-save-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncWorktree]
        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
        (let [check-repository (mt/original-fn #'remote-sync.util/check-repository)]
          (mt/with-dynamic-fn-redefs [remote-sync.util/check-repository
                                      (fn [settings]
                                        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree"
                                                              {:branch "feature"})
                                        (check-repository settings))]
            (testing "the main app keeps its branch when a worktree gets the new one while the repository is checked"
              (is (= "The branch feature has a worktree. Delete the worktree first."
                     (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                           {:git-sync-branch "feature"})))
              (is (= "main" (remote-sync.settings/git-sync-branch))))))))))

(deftest checkout-worktree-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {}]
    (testing "checkout makes user work in worktree"
      (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
      (is (= worktree-id (checked-out-worktree-id :crowberto)))
      (is (=? {:users [{:id (mt/user->id :crowberto)}]}
              (mt/user-http-request :crowberto :get 200 (str "ee/remote-sync/worktree/" worktree-id)))))
    (testing "checkout of nothing moves user to default worktree"
      (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id nil})
      (is (= mdb/default-worktree-id (checked-out-worktree-id :crowberto))))
    (testing "checkout of default worktree moves user to it"
      (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
      (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id mdb/default-worktree-id})
      (is (= mdb/default-worktree-id (checked-out-worktree-id :crowberto)))
      (is (=? {:users []} (mt/user-http-request :crowberto :get 200 (str "ee/remote-sync/worktree/" worktree-id)))))
    (testing "unknown worktree cannot be checked out"
      (mt/user-http-request :crowberto :put 404 "ee/remote-sync/checkout" {:worktree_id (+ worktree-id 1000)})
      (is (= mdb/default-worktree-id (checked-out-worktree-id :crowberto))))))

(deftest worktree-snowplow-events-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncWorktree]
        (snowplow-test/with-fake-snowplow-collector
          (let [tracked     (fn []
                              (into []
                                    (comp (map :data) (filter #(str/starts-with? (get % "event") "remote_sync_worktree")))
                                    (snowplow-test/pop-event-data-and-user-id!)))
                _           (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
                worktree-id (:id (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree"
                                                       {:branch "feature"}))]
            (testing "creating worktree tracks its id and instance sync type"
              (is (=? [{"event" "remote_sync_worktree_created" "target_id" worktree-id "event_detail" "read-write"}]
                      (tracked))))
            (testing "checking out worktree tracks its id"
              (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
              (is (=? [{"event" "remote_sync_worktree_checked_out" "target_id" worktree-id}] (tracked))))
            (testing "checking out main app tracks main"
              (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id nil})
              (is (=? [{"event" "remote_sync_worktree_checked_out" "event_detail" "main"}] (tracked))))
            (testing "deleting worktree tracks its id"
              (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" worktree-id))
              (is (=? [{"event" "remote_sync_worktree_deleted" "target_id" worktree-id}] (tracked))))))))))

(deftest delete-worktree-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}        {}
                 :model/Collection         {main-collection-id :id} {}
                 :model/Card               {main-card-id :id}       {:collection_id main-collection-id}]
    (mdb/with-worktree-scope worktree-id
      (mt/with-temp [:model/Collection {collection-id :id} {}
                     :model/Card       {card-id :id}       {:collection_id collection-id}]
        (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
        (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" worktree-id))
        (mdb/with-all-worktrees-scope
          (testing "deleted worktree is gone with its content and checkouts"
            (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id)))
            (is (not (t2/exists? :model/Card :id card-id)))
            (is (not (t2/exists? :model/Collection :id collection-id)))
            (is (= mdb/default-worktree-id (checked-out-worktree-id :crowberto))))
          (testing "default worktree content is untouched"
            (is (t2/exists? :model/Card :id main-card-id))
            (is (t2/exists? :model/Collection :id main-collection-id))))))))

(deftest create-branch-refuses-names-git-cannot-use-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask]
        (let [create! #(mt/user-http-request :crowberto :post %1 "ee/remote-sync/create-branch" {:name %2})
              ascii   (apply str (repeat 250 "l"))]
          (testing "names git accepts are created"
            (doseq [branch ["dfx/y" "CaseTest" "a./b" "café" ascii "feature/origin-x" "feature/tags/v1" "origins/x"]]
              (is (=? {:status "success"} (create! 200 branch))))
            (is (= (sort ["main" "dfx/y" "CaseTest" "a./b" "café" ascii
                          "feature/origin-x" "feature/tags/v1" "origins/x"])
                   (:items (mt/user-http-request :crowberto :get 200 "ee/remote-sync/branches")))))
          (testing "names git refuses are refused before anything is created"
            (doseq [branch ["-asd" "HEAD" "a~b" "a:b" "main~0" "main^{commit}" "a b" "a..b" "x.lock" "a.lock/b" "a@{b"]]
              (is (= (str branch " isn't a valid branch name in git.") (create! 400 branch)))))
          (testing "names git reads as HEAD or a commit are refused"
            (doseq [branch ["@" "0123456789abcdef0123456789ABCDEF01234567" (apply str (repeat 16 "beef"))]]
              (is (= (str "Git reads " branch " as a commit rather than a branch. Choose another name.")
                     (create! 400 branch)))))
          (testing "names git reads as another branch or tag are refused"
            (doseq [branch ["origin/main" "refs/heads/x" "heads/x" "remotes/origin/main" "tags/v1" "Origin/main"]]
              (is (= (str "Git reads " branch " as another branch or tag. Choose another name.")
                     (create! 400 branch)))))
          (testing "names with invisible characters are refused"
            (doseq [branch ["main\u200b" "a\u202eb" "a\u00a0b"]]
              (is (= "Branch names can't have invisible characters like zero-width spaces or direction marks."
                     (create! 400 branch)))))
          (testing "names longer than 250 bytes are refused"
            (doseq [branch [(str ascii "l") (apply str (repeat 126 "é"))]]
              (is (= "Branch names can be at most 250 bytes long." (create! 400 branch)))))
          (testing "names git can't store beside an existing branch are refused"
            (is (= "The branch dfx conflicts with the existing branch dfx/y. Choose another name." (create! 400 "dfx")))
            (is (= "The branch main/x conflicts with the existing branch main. Choose another name."
                   (create! 400 "main/x")))
            (is (= "The branch DFX conflicts with the existing branch dfx/y. Choose another name." (create! 400 "DFX")))
            (testing "a name that differs only in case is refused, as existing where the file system ignores case"
              (is (contains? #{"The branch casetest conflicts with the existing branch CaseTest. Choose another name."
                               "The branch casetest already exists. Choose another name."}
                             (create! 400 "casetest")))))
          (testing "stashing to a name git refuses fails its task with the cause"
            (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/stash"
                                                          {:new_branch "a b" :message "Stash"})]
              (is (=? {:status "errored" :error_message "a b isn't a valid branch name in git."}
                      (remote-sync.tu/wait-for-task! task_id)))))
          (testing "refused names leave the branches of the repository as they were"
            (is (= (sort ["main" "dfx/y" "CaseTest" "a./b" "café" ascii
                          "feature/origin-x" "feature/tags/v1" "origins/x"])
                   (:items (mt/user-http-request :crowberto :get 200 "ee/remote-sync/branches"))))))))))

(defn- worktree-card
  "The copy of `card` in the worktree with `worktree-id`."
  [worktree-id card]
  (mdb/with-worktree-scope worktree-id
    (t2/select-one :model/Card :entity_id (:entity_id card))))

(defn- entity-file!
  "The YAML file of `entity` at the tip of `branch` of the repository of `url`."
  [url branch entity]
  (remote-sync.tu/read-file! url branch (remote-sync.tu/entity-path! url branch entity)))

(defn- do-with-pulled-worktree!
  "Calls `f` with the id of a worktree of the branch `feature`, created at the tip of `main` after a push of `card`, and
  that worktree's copy of `card` once it pulled `feature`."
  [card f]
  (push!)
  (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
  (let [worktree-id (:id (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree" {:branch "feature"}))
        opts        (worktree.tu/worktree-request-options worktree-id)
        {:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" opts {})]
    (is (=? {:status "successful" :outcome {:kind "pulled" :branch "feature"}}
            (remote-sync.tu/wait-for-task! task_id opts)))
    (f worktree-id (worktree-card worktree-id card))))

(deftest worktree-pushes-its-branch-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (do-with-pulled-worktree!
           card
           (fn [worktree-id wt-card]
             (let [opts (worktree.tu/worktree-request-options worktree-id)]
               (testing "worktree edits its own copy of synced content"
                 (is (=? {:name "Worktree edit"}
                         (mt/user-http-request :crowberto :put 200 (str "card/" (:id wt-card)) opts
                                               {:name "Worktree edit"}))))
               (testing "only worktree is dirty"
                 (is (= {:is_dirty true} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty" opts)))
                 (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty"))))
               (testing "worktree pushes to its branch and leaves main as it was"
                 (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export" opts {})]
                   (is (=? {:status "successful" :outcome {:kind "pushed" :branch "feature"}}
                           (remote-sync.tu/wait-for-task! task_id opts))))
                 (is (str/includes? (entity-file! url "feature" card) "name: Worktree edit"))
                 (is (str/includes? (entity-file! url "main" card) "name: Synced card"))
                 (is (= "Synced card" (t2/select-one-fn :name :model/Card :id (:id card)))))))))))))

(deftest worktree-with-renamed-branch-can-push-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (do-with-pulled-worktree!
           card
           (fn [worktree-id wt-card]
             (let [opts    (worktree.tu/worktree-request-options worktree-id)
                   renamed (str "feature-" (random-uuid))]
               (t2/update! :model/RemoteSyncWorktree :id worktree-id {:branch renamed})
               (testing "a worktree whose branch was renamed keeps its content"
                 (is (=? {:name "Worktree edit"}
                         (mt/user-http-request :crowberto :put 200 (str "card/" (:id wt-card)) opts
                                               {:name "Worktree edit"}))))
               (testing "a stash pushes its content to a new branch"
                 (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/stash" opts
                                                               {:new_branch "saved" :message "Stash"})]
                   (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id opts)))
                   (is (str/includes? (entity-file! url "saved" card) "name: Worktree edit"))))
               (testing "a push works once someone creates the renamed branch"
                 (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name renamed})
                 (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export" opts {})]
                   (is (=? {:status "successful" :outcome {:kind "pushed" :branch renamed}}
                           (remote-sync.tu/wait-for-task! task_id opts)))
                   (is (str/includes? (entity-file! url renamed card) "name: Worktree edit"))))))))))))

(deftest read-only-instance-worktrees-only-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (push!)
          (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
          (mt/with-temporary-setting-values [git-sync-type :read-only]
            (testing "read-only instance can't create branches"
              (is (= "A read-only instance can only pull."
                     (mt/user-http-request :crowberto :post 400 "ee/remote-sync/create-branch" {:name "other"}))))
            (let [worktree-id (:id (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree"
                                                         {:branch "feature"}))
                  opts        (worktree.tu/worktree-request-options worktree-id)]
              (testing "admin checks out worktree and pulls its branch"
                (mt/user-http-request :crowberto :put 204 "ee/remote-sync/checkout" {:worktree_id worktree-id})
                (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" opts {})]
                  (is (=? {:status "successful" :outcome {:kind "pulled" :branch "feature"}}
                          (remote-sync.tu/wait-for-task! task_id opts)))))
              (testing "worktree keeps synced content read-only"
                (mt/user-http-request :crowberto :put 403 (str "card/" (:id (worktree-card worktree-id card))) opts
                                      {:name "Worktree edit"}))
              (testing "worktree cannot push"
                (is (= "A read-only instance can only pull."
                       (mt/user-http-request :crowberto :post 400 "ee/remote-sync/export" opts {})))))))))))

(def ^:private protected-message
  "The message of a refused push to the read-only synced branch `main`."
  "The branch main is read-only. Changes reach it only through a reviewed pull request.")

(defn- branch-read-only-setting
  "The value of `git-sync-branch-read-only` the session properties show."
  []
  (:git-sync-branch-read-only (mt/user-http-request :crowberto :get 200 "session/properties")))

(deftest protected-main-branch-settings-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-setting-values [git-sync-branch-read-only false]
        (mt/with-model-cleanup [:model/RemoteSyncTask]
          (mt/with-temp [:model/Collection         unsynced        {:name "Unsynced" :location "/"}
                         :model/RemoteSyncWorktree {worktree-id :id} {:branch "main"}]
            (testing "worktree cannot change git settings"
              (is (= "Git integration settings can only be changed in the default worktree."
                     (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                           (worktree.tu/worktree-request-options worktree-id)
                                           {:git-sync-branch-read-only true})))
              (is (false? (branch-read-only-setting))))
            (testing "refused settings save stores nothing"
              (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                    {:git-sync-branch-read-only true
                                     :collections                  {(:id unsynced) true}})
              (is (false? (branch-read-only-setting)))
              (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id unsynced)))))
            (testing "protecting the synced branch of a read-write instance pulls nothing"
              (is (= {:success true}
                     (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings"
                                           {:git-sync-branch-read-only true}))))
            (testing "turning git integration off makes synced branch writable again"
              ;; turning off is refused while a worktree exists
              (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" worktree-id))
              (mt/user-http-request :crowberto :put 200 "ee/remote-sync/settings" {:git-sync-url ""})
              (is (false? (branch-read-only-setting))))))))))

(deftest protected-main-branch-main-app-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-setting-values [git-sync-branch-read-only true]
        (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Collection unsynced {:name "Unsynced" :location "/"}
                       :model/Card       card     {:name "Synced card" :collection_id (:id synced)}]
          (testing "main app keeps synced content read-only and cannot push"
            (mt/user-http-request :crowberto :put 403 (str "card/" (:id card)) {:name "Main edit"})
            (is (= protected-message (mt/user-http-request :crowberto :post 400 "ee/remote-sync/export" {})))
            (is (= protected-message (mt/user-http-request :crowberto :post 400 "ee/remote-sync/stash"
                                                           {:new_branch "other" :message "Stash"}))))
          (testing "main app cannot change which collections sync"
            (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings" {:collections {(:id unsynced) true}})
            (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id unsynced))))))))))

(deftest protected-main-branch-worktrees-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (do-with-pulled-worktree!
           card
           (fn [worktree-id wt-card]
             (mt/with-temporary-setting-values [git-sync-branch-read-only true]
               (let [opts (worktree.tu/worktree-request-options worktree-id)]
                 (testing "worktree edits synced content and pushes its branch"
                   (mt/user-http-request :crowberto :put 200 (str "card/" (:id wt-card)) opts {:name "Worktree edit"})
                   (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/export" opts {})]
                     (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id opts)))))
                 (testing (str "worktree of synced branch, which only a row from before the rule can be, "
                               "cannot push anywhere")
                   (mt/with-temp [:model/RemoteSyncWorktree {main-worktree-id :id} {:branch "main"}]
                     (let [main-opts (worktree.tu/worktree-request-options main-worktree-id)]
                       (is (= protected-message (mt/user-http-request :crowberto :post 400 "ee/remote-sync/export"
                                                                      main-opts {})))
                       (is (= protected-message
                              (mt/user-http-request :crowberto :post 400 "ee/remote-sync/stash" main-opts
                                                    {:new_branch "other" :message "Stash"})))))))))))))))

(deftest worktree-pulls-its-branch-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (do-with-pulled-worktree!
           card
           (fn [worktree-id wt-card]
             (let [opts (worktree.tu/worktree-request-options worktree-id)]
               (testing "pulled worktree has its own copy of synced content"
                 (is (not= (:id card) (:id wt-card)))
                 (is (= "Synced card" (:name wt-card))))
               (rename-remotely! url "feature" card "Renamed on feature")
               (testing "only worktree sees changes of its branch"
                 (is (=? {:has_changes true}
                         (mt/user-http-request :crowberto :get 200 "ee/remote-sync/has-remote-changes" opts)))
                 (is (=? {:has_changes false}
                         (mt/user-http-request :crowberto :get 200 "ee/remote-sync/has-remote-changes"))))
               (testing "worktree pull loads its branch and leaves main app as it was"
                 (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" opts {})]
                   (is (=? {:status "successful" :outcome {:kind "pulled" :branch "feature"}}
                           (remote-sync.tu/wait-for-task! task_id opts))))
                 (is (= "Renamed on feature" (:name (worktree-card worktree-id card))))
                 (is (= "Synced card" (t2/select-one-fn :name :model/Card :id (:id card)))))))))))))

(deftest worktree-pull-of-transforms-leaves-main-app-settings-test
  (testing "worktree that pulls a branch with transforms syncs them without turning on transforms for main app"
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
            (mt/with-temp [:model/Transform transform {:name "Main transform"}]
              (with-open [repo (remote-sync.tu/repository!)]
                (protocol/create-branch! repo "feature" (protocol/version repo "main"))
                (sync/push! repo "feature" nil {:force? true :message "Push transforms"}))
              (mt/with-temporary-setting-values [git-sync-transforms false]
                (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" {:force true})]
                  (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
                (is (some? (remote-sync.tu/entity-path! url "feature" transform)))
                (let [worktree-id       (:id (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree"
                                                                   {:branch "feature"}))
                      opts              (worktree.tu/worktree-request-options worktree-id)
                      {:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" opts {})]
                  (is (=? {:status "successful" :outcome {:kind "pulled" :branch "feature"}}
                          (remote-sync.tu/wait-for-task! task_id opts)))
                  (is (false? (remote-sync.settings/git-sync-transforms)))
                  (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty")))
                  (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty" opts)))
                  (is (mdb/with-worktree-scope worktree-id
                        (t2/exists? :model/Transform :name "Main transform"))))))))))))

(defn- main-transform-survives-auto-import!
  "Whether a transform of the main app that only the branch `feature` holds survives the automatic pull of a read-only
  instance that doesn't sync transforms, after a pull of `feature` into a worktree when `worktree-pull?`."
  [worktree-pull?]
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree]
          (mt/with-temp [:model/Transform transform {:name "Main transform"}]
            (with-open [repo (remote-sync.tu/repository!)]
              (protocol/create-branch! repo "feature" (protocol/version repo "main"))
              (sync/push! repo "feature" nil {:force? true :message "Push transforms"}))
            (mt/with-temporary-setting-values [git-sync-transforms false]
              (let [{:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" {:force true})]
                (is (=? {:status "successful"} (remote-sync.tu/wait-for-task! task_id))))
              (is (some? (remote-sync.tu/entity-path! url "feature" transform)))
              (is (nil? (remote-sync.tu/entity-path! url "main" transform)))
              (mt/with-temporary-setting-values [git-sync-type :read-only git-sync-auto-import true]
                (when worktree-pull?
                  (let [worktree-id (:id (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree"
                                                               {:branch "feature"}))
                        opts        (worktree.tu/worktree-request-options worktree-id)
                        {:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" opts {})]
                    (is (=? {:status "successful" :outcome {:kind "pulled" :branch "feature"}}
                            (remote-sync.tu/wait-for-task! task_id opts)))
                    (is (false? (remote-sync.settings/git-sync-transforms)))))
                (remote-sync.tu/commit! url "main" {"other.txt" "Moved on"})
                (#'auto-import/auto-import!)
                (t2/exists? :model/Transform :id (:id transform))))))))))

(deftest read-only-worktree-pull-keeps-main-app-transforms-test
  (testing "main app keeps its unsynced transform through automatic pull"
    (is (true? (main-transform-survives-auto-import! false))))
  (testing "worktree pull of branch with transforms leaves main app's unsynced transform through automatic pull"
    (is (true? (main-transform-survives-auto-import! true)))))

(defn- do-with-read-only-pulled-worktree!
  "Calls `f` with the request options of a worktree of the branch `feature` that pulled a synced Card, on a read-only
  instance."
  [f]
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree :model/Collection :model/Dashboard]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
          (do-with-pulled-worktree!
           card
           (fn [worktree-id _wt-card]
             (mt/with-temporary-setting-values [git-sync-type :read-only]
               (let [opts (worktree.tu/worktree-request-options worktree-id)]
                 (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty" opts)))
                 (f worktree-id opts))))))))))

(defn- synced-collection-names
  "The names of the synced Collections of the worktree with `worktree-id` that are named `coll-name`."
  [worktree-id coll-name]
  (mdb/with-worktree-scope worktree-id
    (t2/select-fn-set :name :model/Collection :name coll-name :is_remote_synced true)))

(deftest read-only-worktree-top-level-collection-is-unsynced-test
  (do-with-read-only-pulled-worktree!
   (fn [worktree-id opts]
     (testing "worktree of read-only instance creates unsynced top-level collection"
       (is (=? {:is_remote_synced false}
               (mt/user-http-request :crowberto :post 200 "collection" opts {:name "Worktree root"})))
       (is (empty? (synced-collection-names worktree-id "Worktree root")))
       (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty" opts))))
     (testing "main app of read-only instance creates unsynced top-level collection"
       (is (=? {:is_remote_synced false}
               (mt/user-http-request :crowberto :post 200 "collection" {:name "Main root"})))
       (is (empty? (synced-collection-names mdb/default-worktree-id "Main root")))))))

(deftest read-only-worktree-x-ray-save-is-unsynced-test
  (do-with-read-only-pulled-worktree!
   (fn [worktree-id opts]
     (testing "x-ray save in worktree of read-only instance creates editable dashboard in unsynced collection"
       (let [dashboard (mt/user-http-request :crowberto :post 200 "dashboard/save" opts {:name "Worktree x-ray"})]
         (is (empty? (synced-collection-names worktree-id "Automatically Generated Dashboards")))
         (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id dashboard)) opts {:name "Worktree x-ray edit"}))
       (is (= {:is_dirty false} (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty" opts))))
     (testing "x-ray save in main app of read-only instance creates editable dashboard in unsynced collection"
       (let [dashboard (mt/user-http-request :crowberto :post 200 "dashboard/save" {:name "Main x-ray"})]
         (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:collection_id dashboard))))
         (mt/user-http-request :crowberto :put 200 (str "dashboard/" (:id dashboard)) {:name "Main x-ray edit"}))))))

(deftest read-only-worktree-x-ray-save-refuses-synced-container-test
  (do-with-read-only-pulled-worktree!
   (fn [worktree-id opts]
     (let [container       (mt/with-temporary-setting-values [git-sync-type :read-write]
                             (mt/user-http-request :crowberto :post 200 "collection" opts
                                                   {:name "Automatically Generated Dashboards"}))
           dashboard-count #(mdb/with-worktree-scope worktree-id
                              (t2/count :model/Dashboard :collection_id (:id container)))]
       (is (true? (:is_remote_synced container)))
       (testing "x-ray save in worktree of read-only instance refuses synced container"
         (mt/user-http-request :crowberto :post 403 "dashboard/save" opts {:name "Worktree x-ray"})
         (is (zero? (dashboard-count))))))))

(deftest read-only-worktree-refuses-stash-test
  (do-with-read-only-pulled-worktree!
   (fn [worktree-id opts]
     (let [task-count #(mdb/with-worktree-scope worktree-id (t2/count :model/RemoteSyncTask))
           before     (task-count)]
       (testing "worktree of read-only instance refuses stash and starts no task"
         (is (= "A read-only instance can only pull."
                (mt/user-http-request :crowberto :post 400 "ee/remote-sync/stash" opts
                                      {:new_branch "stashed" :message "Stash"})))
         (is (= before (task-count)))
         (is (not-any? #{"stashed"} (:items (mt/user-http-request :crowberto :get 200 "ee/remote-sync/branches")))))))))

(deftest read-only-worktree-keeps-transforms-read-only-test
  (testing "worktree of read-only instance keeps its transforms read-only while main app syncs no transforms"
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (mt/with-additional-premium-features #{:transforms}
            (mt/with-model-cleanup [:model/RemoteSyncTask :model/RemoteSyncWorktree :model/TransformTag]
              (mt/with-temp [:model/Transform {transform-id :id} {:name "Main transform"}]
                (with-open [repo (remote-sync.tu/repository!)]
                  (protocol/create-branch! repo "feature" (protocol/version repo "main"))
                  (sync/push! repo "feature" nil {:force? true :message "Push transforms"}))
                (mt/with-temporary-setting-values [git-sync-transforms false]
                  (let [worktree-id       (:id (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree"
                                                                     {:branch "feature"}))
                        opts              (worktree.tu/worktree-request-options worktree-id)
                        {:keys [task_id]} (mt/user-http-request :crowberto :post 200 "ee/remote-sync/import" opts {})]
                    (remote-sync.tu/wait-for-task! task_id opts)
                    (mt/with-temporary-setting-values [git-sync-type :read-only]
                      (let [worktree-transform-id (mdb/with-worktree-scope worktree-id
                                                    (t2/select-one-pk :model/Transform :name "Main transform"))]
                        (is (some? worktree-transform-id))
                        (mt/user-http-request :crowberto :delete 403 (str "transform/" worktree-transform-id) opts)
                        (mt/user-http-request :crowberto :post 403 "transform-tag" opts {:name "Worktree tag"})
                        (mt/user-http-request :crowberto :post 403 "collection" opts
                                              {:name "Worktree folder" :namespace "transforms"})
                        (is (false? (mdb/with-worktree-scope worktree-id
                                      (mt/with-current-user (mt/user->id :crowberto)
                                        (python-library/current-user-can-write?)))))
                        (is (= {:is_dirty false}
                               (mt/user-http-request :crowberto :get 200 "ee/remote-sync/is-dirty" opts)))))
                    (testing "main app still edits its transforms"
                      (is (true? (mt/with-current-user (mt/user->id :crowberto)
                                   (python-library/current-user-can-write?))))
                      (mt/user-http-request :crowberto :post 200 "transform-tag" {:name "Main tag"})
                      (is (t2/exists? :model/Transform :id transform-id)))))))))))))

(deftest settings-with-the-url-refuse-the-branch-of-a-worktree-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/RemoteSyncWorktree]
        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/create-branch" {:name "feature"})
        (mt/user-http-request :crowberto :post 200 "ee/remote-sync/worktree" {:branch "feature"})
        (testing "a save that repeats the URL, as the settings form sends it, can't switch to the branch of a worktree"
          (is (= "The branch feature has a worktree. Delete the worktree first."
                 (mt/user-http-request :crowberto :put 400 "ee/remote-sync/settings"
                                       {:git-sync-url url :git-sync-branch "feature"})))
          (is (= "main" (remote-sync.settings/git-sync-branch))))))))

(defn- insert-remapping!
  "Inserts a table remapping of the worktree with `worktree-id`, whose replacement is the table
  `mb__isolation`.`feature_tickets` of the Database with `db-id`."
  [worktree-id db-id]
  (mdb/with-worktree-scope worktree-id
    (t2/insert! :model/RemoteSyncTableRemapping {:database_id     db-id
                                                 :from_schema     "public"
                                                 :from_table_name "tickets"
                                                 :to_schema       "mb__isolation"
                                                 :to_table_name   "feature_tickets"})))

(defn- delete-worktree-with-remapping!
  "Deletes a worktree that has one table remapping through the API, with `args` as the query parameters. Returns the
  replacement tables that the call dropped, as `[database-id schema name]`. No warehouse here: the drop is replaced by
  one that records the remappings it gets."
  [& args]
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {}
                 :model/Database           {db-id :id}       {}]
    (insert-remapping! worktree-id db-id)
    (let [dropped (atom [])]
      (mt/with-dynamic-fn-redefs [remote-sync-worktree/delete-replacement-tables! (fn [remappings]
                                                                                    (swap! dropped into remappings)
                                                                                    nil)]
        (apply mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" worktree-id) args))
      (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id)))
      (mapv #(mapv (assoc % :database_id (if (= db-id (:database_id %)) :db (:database_id %)))
                   [:database_id :to_schema :to_table_name])
            @dropped))))

(deftest delete-worktree-drops-replacement-tables-test
  (testing "DELETE /worktree/:id drops the replacement tables of the worktree, without `delete-tables` and with true"
    (doseq [args [[] [:delete-tables true]]]
      (testing (pr-str args)
        (is (= [[:db "mb__isolation" "feature_tickets"]]
               (apply delete-worktree-with-remapping! args)))))))

(deftest delete-worktree-without-replacement-tables-test
  (testing "DELETE /worktree/:id with `delete-tables=false` drops no replacement table"
    (is (= []
           (delete-worktree-with-remapping! :delete-tables false)))))

(deftest delete-worktree-refuses-delete-tables-that-is-not-boolean-test
  (testing "DELETE /worktree/:id with a `delete-tables` that is neither true nor false answers 400 and deletes nothing"
    (doseq [value ["" "TRUE" "1" "yes"]]
      (testing (pr-str value)
        (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {}
                       :model/Database           {db-id :id}       {}]
          (insert-remapping! worktree-id db-id)
          (mt/with-dynamic-fn-redefs [remote-sync-worktree/delete-replacement-tables! (constantly nil)]
            (is (=? {:errors {:delete-tables some?}}
                    (mt/user-http-request :crowberto :delete 400 (str "ee/remote-sync/worktree/" worktree-id)
                                          :delete-tables value))))
          (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
          (is (mdb/with-worktree-scope worktree-id
                (t2/exists? :model/RemoteSyncTableRemapping :worktree_id worktree-id))))))))

(deftest delete-worktree-from-itself-test
  (testing "a request that works in the worktree deletes it, and drops its replacement tables with the write details"
    (mt/with-additional-premium-features #{:writable-connection}
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {}
                     :model/Database           {db-id :id}       {:details            {:host "read"}
                                                                  :write_data_details {:host "write"}}]
        (insert-remapping! worktree-id db-id)
        (let [hosts (atom [])]
          ;; `with-redefs`, since `drop-transform-target!` is a multimethod
          (with-redefs [driver/drop-transform-target! (fn [_driver database _target]
                                                        (swap! hosts conj
                                                               (:host (driver.conn/effective-details database))))]
            (mt/user-http-request :crowberto :delete 204 (str "ee/remote-sync/worktree/" worktree-id)
                                  (worktree.tu/worktree-request-options worktree-id)))
          (is (= ["write"] @hosts))
          (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id))))))))
