(ns metabase-enterprise.remote-sync.sync-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.sync :as sync]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.collections.core :as collections]
   [metabase.collections.models.collection :as collection]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest has-synced-content-filter-test
  (mt/with-dynamic-fn-redefs [remote-sync/synced-models (constantly [:model/Card])]
    (mt/with-temp [:model/Collection collection {:is_remote_synced false}
                   :model/Card       card       {:collection_id (:id collection)}]
      (testing "content outside the synced scope does not count"
        (is (false? (sync/has-synced-content?))))
      (t2/update! :model/Collection :id (:id collection) {:is_remote_synced true})
      (testing "content in the synced scope counts, even before Git sync is enabled"
        (is (true? (sync/has-synced-content?))))
      (t2/update! :model/Card :id (:id card) {:archived true})
      (testing "archived content outside the synced filter does not count"
        (is (false? (sync/has-synced-content?)))))))

(deftest has-synced-content-default-filter-test
  (mt/with-dynamic-fn-redefs [remote-sync/synced-models (constantly [:model/TransformTag :model/Glossary])]
    (mt/with-temp [:model/Glossary _ {:term "Birds" :definition "Feathered friends"}]
      (testing "models that sync every row count, including those after an empty model"
        (is (true? (sync/has-synced-content?)))))))

(deftest has-synced-content-built-ins-test
  (mt/with-dynamic-fn-redefs [remote-sync/synced-models (constantly [:model/TransformTag])]
    (testing "built-in tags do not count"
      (is (false? (sync/has-synced-content?))))
    (mt/with-temp [:model/TransformTag _ {:name "Birds"}]
      (testing "custom tags count"
        (is (true? (sync/has-synced-content?)))))))

(deftest push-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Collection unsynced {:name "Unsynced" :location "/"}
                     :model/Card       card     {:name "Synced card" :collection_id (:id synced)}
                     :model/Card       other    {:name "Unsynced card" :collection_id (:id unsynced)}]
        (let [result (remote-sync.tu/push! url nil)]
          (testing "a push commits the synced content, and only it"
            (is (=? {:status :success :outcome {:kind "pushed"}} result))
            (is (= (:version result) (remote-sync.tu/tip! url "main")))
            (is (some? (remote-sync.tu/entity-path! url "main" card)))
            (is (nil? (remote-sync.tu/entity-path! url "main" other))))
          (testing "a push with no change commits nothing"
            (is (=? {:status :success :version (:version result) :outcome {:kind "push-skipped"}}
                    (remote-sync.tu/push! url (:version result))))))))))

(deftest push-stops-when-remote-changed-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}
                     :model/Card       other  {:name "Other card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card)]
          (remote-sync.tu/commit! url "main" {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                "name: Synced card" "name: Renamed remotely")})
          (card/update-cards! [{:id (:id other) :name "Renamed locally"}])
          (testing "a push stops when the remote changed since the last sync"
            (is (=? {:status :conflict :outcome {:kind "remote-changed"}} (remote-sync.tu/push! url v1))))
          (testing "a merging push takes both changes, in git and in the app DB"
            (is (=? {:status :success} (remote-sync.tu/push! url v1 {:merge? true})))
            (is (str/includes? (remote-sync.tu/read-file! url "main" path) "Renamed remotely"))
            (is (str/includes? (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" other)) "Renamed locally"))
            (is (= "Renamed remotely" (t2/select-one-fn :name :model/Card :id (:id card))))))))))

(deftest push-refuses-unsynced-dependencies-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Collection unsynced {:name "Unsynced" :location "/"}
                     :model/Card       source   {:name "Unsynced source" :collection_id (:id unsynced)}]
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card _ {:name          "Synced card"
                                        :collection_id (:id synced)
                                        :dataset_query (lib/query mp (lib.metadata/card mp (:id source)))}]
            (testing "a push fails, naming the dependency, when synced content uses unsynced content"
              (is (=? {:status :error :message #"Synced card uses Card .+, which isn't synced\. Sync it too, or remove the reference\."} (remote-sync.tu/push! url nil)))
              (is (= #{"README.md"} (remote-sync.tu/files! url "main"))))))))))

(deftest push-transform-with-built-in-tag-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (let [daily (t2/select-one :model/TransformTag :built_in_type "daily")]
        (mt/with-temp [:model/Transform             transform {:name "Tagged transform"}
                       :model/TransformTransformTag _         {:transform_id (:id transform)
                                                               :tag_id       (:id daily)
                                                               :position     0}]
          (testing "a push of a transform with a built-in tag succeeds without syncing the tag"
            (is (=? {:status :success} (remote-sync.tu/push! url nil)))
            (is (nil? (remote-sync.tu/entity-path! url "main" daily)))))))))

(deftest push-after-transforms-folder-delete-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-temp [:model/Collection folder    {:name "Folder" :namespace "transforms" :location "/"}
                       :model/Collection subfolder {:name      "Subfolder"
                                                    :namespace "transforms"
                                                    :location  (str "/" (:id folder) "/")}
                       :model/Transform  outer     {:name "Outer transform" :collection_id (:id folder)}
                       :model/Transform  inner     {:name "Inner transform" :collection_id (:id subfolder)}]
          (let [deleted       [folder subfolder outer inner]
                {v1 :version} (remote-sync.tu/push! url nil)]
            (testing "a push commits the transforms folder, its subfolder and the transforms in them"
              (is (every? #(some? (remote-sync.tu/entity-path! url "main" %)) deleted)))
            (mt/user-http-request :crowberto :delete 204 (str "transform/collection/" (:id folder)))
            (testing "the push after the folder delete removes them from the remote"
              (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v1)))
              (is (every? #(nil? (remote-sync.tu/entity-path! url "main" %)) deleted)))))))))

(deftest pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}
                     :model/Card       gone   {:name "Removed card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card)]
          (remote-sync.tu/commit! url "main" {path                 (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                                "name: Synced card" "name: Renamed remotely")
                                              (remote-sync.tu/entity-path! url "main" gone) nil})
          (testing "a pull loads the changes of the remote and deletes the synced rows it removed"
            (is (=? {:status :success :version (remote-sync.tu/tip! url "main") :outcome {:kind "pulled" :count 2}}
                    (remote-sync.tu/pull! url v1)))
            (is (= "Renamed remotely" (t2/select-one-fn :name :model/Card :id (:id card))))
            (is (not (t2/exists? :model/Card :id (:id gone))))))))))

(deftest forced-pull-without-changes-reports-no-changes-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-only]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       _      {:name "First card" :collection_id (:id synced)}
                     :model/Card       _      {:name "Second card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)]
          (testing "a forced pull of a branch that changed nothing reports no pulled changes, not the number of items"
            (is (=? {:status :success :version v1 :outcome {:kind "pull-skipped"}}
                    (remote-sync.tu/pull! url v1 {:force? true})))))))))

(deftest pinned-positions-survive-push-and-pull-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card      {:name "Pinned card" :collection_id (:id synced) :collection_position 1}
                     :model/Card       model     {:name "Pinned model" :type :model :collection_id (:id synced) :collection_position 2}
                     :model/Dashboard  dashboard {:name "Pinned dashboard" :collection_id (:id synced) :collection_position 3}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)]
          (card/update-cards! [{:id (:id card) :collection_position nil} {:id (:id model) :collection_position nil}])
          (dashboard/update-dashboards! [{:id (:id dashboard) :collection_position nil}])
          (testing "a forced pull pins again what a push had pinned"
            (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true})))
            (is (= [1 2] (mapv #(t2/select-one-fn :collection_position :model/Card :id (:id %)) [card model])))
            (is (= 3 (t2/select-one-fn :collection_position :model/Dashboard :id (:id dashboard))))))))))

(defn- bundle-text
  "The text of the bundle of the DataApp `app`."
  [app]
  (String. ^bytes (t2/select-one-fn :bundle [:model/DataApp :bundle] :id (:id app)) "UTF-8"))

(deftest pull-reads-changed-data-app-bundle-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-additional-premium-features #{:data-apps}
        (mt/with-temp [:model/DataApp app {:slug        "bundled-app"
                                           :bundle_path "./dist/index.js"
                                           :bundle      (.getBytes "console.log(1);" "UTF-8")}]
          (let [{v1 :version} (remote-sync.tu/push! url nil)]
            (testing "a push writes the bundle of a bundle path starting with ./ inside the app's directory"
              (is (= "console.log(1);"
                     (remote-sync.tu/read-file! url "main" "data_apps/bundled-app/dist/index.js"))))
            (remote-sync.tu/commit! url "main" {"data_apps/bundled-app/dist/index.js" "console.log(2);"})
            (testing "a pull loads the bundle the remote changed while leaving the app's data_app.yaml unchanged"
              (is (=? {:status :success :outcome {:kind "pulled" :count 1}}
                      (remote-sync.tu/pull! url v1)))
              (is (= "console.log(2);" (bundle-text app))))
            (let [without (remote-sync.tu/commit! url "main" {"data_apps/bundled-app/dist/index.js" nil})
                  _       (remote-sync.tu/commit! url "main" {"data_apps/bundled-app/dist/index.js" "console.log(3);"})
                  theirs  (:theirs (remote-sync.tu/state! url without))]
              (testing "a tip that adds the bundle the base tree lacks gives the app that bundle"
                (is (= {"./dist/index.js" "console.log(3);"}
                       (some (fn [[k doc]] (when (= :model/DataApp (first k)) (:resources doc))) theirs)))))))))))

(deftest pull-reads-bundle-remote-adds-to-app-without-one-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-additional-premium-features #{:data-apps}
        (mt/with-temp [:model/DataApp app {:slug "unbundled-app" :bundle_path "./dist/index.js"}]
          (let [{v1 :version} (remote-sync.tu/push! url nil)]
            (remote-sync.tu/commit! url "main" {"data_apps/unbundled-app/dist/index.js" "console.log(1);"})
            (testing "pull loads bundle that remote adds to app that has none"
              (is (=? {:status :success :outcome {:kind "pulled" :count 1}} (remote-sync.tu/pull! url v1)))
              (is (= "console.log(1);" (bundle-text app))))))))))

(deftest state-reads-last-file-of-duplicate-key-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
        (remote-sync.tu/push! url nil)
        (let [path   (remote-sync.tu/entity-path! url "main" card)
              yaml   (remote-sync.tu/read-file! url "main" path)
              copies (into {} (for [i (range 12)]
                                [(str/replace path #"[^/]+$" (format "copy_%02d.yaml" i))
                                 (str/replace yaml "name: Synced card" (str "name: Copy " i))]))
              base   (remote-sync.tu/commit! url "main" copies)
              _      (remote-sync.tu/commit! url "main" {"NOTES.md" "Changed elsewhere\n"})
              state  (remote-sync.tu/state! url base)
              k      (some #(when (= :model/Card (first %)) %) (keys (:base state)))]
          (testing "files with one entity's key give the document of the last of them in both trees"
            (is (= [path path] [(get-in state [:base k :path]) (get-in state [:theirs k :path])]))
            (is (false? (:remote-changed? state)))))))))

(defn- instrumented-repository!
  "`repo`, adding the ids of the files it reads to the atom `read` when given, and calling `before-file-ids` before it
  lists the files of a version the first time, when given."
  [repo {:keys [read before-file-ids]}]
  (let [listed? (atom false)]
    (reify protocol/Repository
      (has-version? [_ version] (protocol/has-version? repo version))
      (file-ids [_ version]
        (when (and before-file-ids (compare-and-set! listed? false true))
          (before-file-ids))
        (protocol/file-ids repo version))
      (read-blobs [_ ids] (some-> read (swap! into ids)) (protocol/read-blobs repo ids))
      (fetch! [_] (protocol/fetch! repo))
      (branches [_] (protocol/branches repo))
      (default-branch [_] (protocol/default-branch repo))
      (default-branch [_ settings] (protocol/default-branch repo settings))
      (version [_ branch] (protocol/version repo branch))
      (commit! [_ branch parent changes message] (protocol/commit! repo branch parent changes message))
      (create-branch! [_ branch version] (protocol/create-branch! repo branch version))
      (check-connection [_] (protocol/check-connection repo))
      (check-connection [_ settings] (protocol/check-connection repo settings))
      (writable? [_] (protocol/writable? repo))
      (keeps-history? [_] (protocol/keeps-history? repo)))))

(deftest state-reads-only-files-app-db-lacks-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}
                     :model/Card       other  {:name "Other card" :collection_id (:id synced)}
                     :model/Card       _      {:name "Unchanged card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              card-yaml     (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" card))
              other-path    (remote-sync.tu/entity-path! url "main" other)
              _             (remote-sync.tu/commit! url "main" {other-path (str/replace (remote-sync.tu/read-file! url "main" other-path)
                                                                                        "name: Other card" "name: Renamed remotely")})
              other-yaml    (remote-sync.tu/read-file! url "main" other-path)
              _             (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
              read          (atom [])
              state         (remote-sync.tu/with-repository-settings [url]
                              (with-open [repo (remote-sync.tu/repository!)]
                                (sync/state (instrumented-repository! repo {:read read}) "main" v1)))]
          (testing "only files app DB lacks are read: base file of locally changed card and remotely changed file"
            (is (= #{(serialization/blob-id card-yaml) (serialization/blob-id other-yaml)} (set @read))))
          (testing "no YAML of app DB is read"
            (is (not-any? #(some % [:yaml :resources :entity]) (vals (:ours state))))))))))

(deftest push-retries-when-synced-row-changes-during-push-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       renamed {:name "Renamed card" :collection_id (:id synced)}
                     :model/Card       deleted {:name "Deleted card" :collection_id (:id synced)}
                     :model/Card       changed {:name "Changed card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              push!         (fn [write!]
                              (remote-sync.tu/with-repository-settings [url]
                                (with-open [repo (remote-sync.tu/repository!)]
                                  (sync/push! (instrumented-repository! repo {:before-file-ids #(do (write!) (task.remote-sync-object/drain!))})
                                              "main" v1 {:message "Push" :force? true}))))]
          (card/update-cards! [{:id (:id changed) :name "Changed locally"}])
          (testing "row exported again between reading blob ids and content"
            (is (=? {:status :success} (push! #(card/update-cards! [{:id (:id renamed) :name "Renamed meanwhile"}])))))
          (testing "row deleted between reading blob ids and content"
            (is (=? {:status :success} (push! #(card/delete-cards! [(:id deleted)]))))))))))

(deftest push-names-same-named-files-by-entity-id-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       older  {:name "Dup Name" :collection_id (:id synced) :entity_id "bbbbbbbbbbbbbbbbbbbbb"}
                     :model/Card       newer  {:name "Dup Name" :collection_id (:id synced) :entity_id "aaaaaaaaaaaaaaaaaaaaa"}]
        (remote-sync.tu/push! url nil)
        (testing "same-named entities of one folder get their file names by entity id, whatever order they were created in"
          (is (str/ends-with? (remote-sync.tu/entity-path! url "main" newer) "/dup_name.yaml"))
          (is (str/ends-with? (remote-sync.tu/entity-path! url "main" older) "/dup_name_2.yaml")))))))

(deftest pull-keeps-local-changes-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}
                     :model/Card       other  {:name "Other card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" other)]
          (remote-sync.tu/commit! url "main" {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                "name: Other card" "name: Renamed remotely")})
          (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
          (testing "a pull keeps the local changes to other entities"
            (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
            (is (= "Renamed locally" (t2/select-one-fn :name :model/Card :id (:id card))))
            (is (= "Renamed remotely" (t2/select-one-fn :name :model/Card :id (:id other)))))
          (testing "a forced pull discards them"
            (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true})))
            (is (= "Synced card" (t2/select-one-fn :name :model/Card :id (:id card))))))))))

(deftest pull-skips-unmoved-tip-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)]
          (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
          (testing "pull of unmoved tip reads no local documents and keeps local changes"
            (mt/with-dynamic-fn-redefs [content/local-documents (fn [] (throw (ex-info "read local documents" {})))]
              (is (=? {:status :success :version v1 :outcome {:kind "pull-skipped"}}
                      (remote-sync.tu/pull! url v1))))
            (is (= "Renamed locally" (t2/select-one-fn :name :model/Card :id (:id card)))))
          (testing "forced pull of unmoved tip still discards local changes"
            (is (=? {:status :success :version v1 :outcome {:kind "pulled" :count 1}}
                    (remote-sync.tu/pull! url v1 {:force? true})))
            (is (= "Synced card" (t2/select-one-fn :name :model/Card :id (:id card))))))))))

(deftest pull-refuses-to-remove-what-local-changes-depend-on-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-model-cleanup [:model/Card :model/Collection]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Collection child  {:name             "Child"
                                                 :is_remote_synced true
                                                 :location         (format "/%d/" (:id synced))}]
          (let [{v1 :version} (remote-sync.tu/push! url nil)
                child-path    (remote-sync.tu/entity-path! url "main" child)]
            (remote-sync.tu/commit! url "main" {child-path nil})
            (mt/with-temp [:model/Card card {:name "New card" :collection_id (:id child)}]
              (testing "a pull stops when it would remove what local changes depend on"
                (let [result (remote-sync.tu/pull! url v1)]
                  (is (= :error (:status result)))
                  (is (str/starts-with? (:message result) "New card uses Collection")))
                (is (t2/exists? :model/Card :id (:id card)))
                (is (t2/exists? :model/Collection :id (:id child)))))))))))

(deftest pull-conflict-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card)]
          (remote-sync.tu/commit! url "main" {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                "name: Synced card" "name: Renamed remotely")})
          (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
          (testing "a pull stops when both sides changed the same entity"
            (is (=? {:status :conflict :conflicts ["Renamed locally"]} (remote-sync.tu/pull! url v1)))
            (is (= "Renamed locally" (t2/select-one-fn :name :model/Card :id (:id card))))))))))

(deftest local-changes-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              changes       #(set (map (juxt :status (comp :name content/entity :doc))
                                       (remote-sync.tu/local-changes! url v1)))]
          (testing "nothing changed since the last sync"
            (is (= #{} (changes))))
          (mt/with-temp [:model/Card _ {:name "New card" :collection_id (:id synced)}]
            (card/update-cards! [{:id (:id card) :name "Renamed card"}])
            (testing "a new entity is created and a changed one updated"
              (is (= #{["create" "New card"] ["update" "Renamed card"]} (changes))))))))))

(deftest pull-of-normalized-action-leaves-no-local-changes-test
  (testing "a pull of a file that normalization completed leaves nothing to push"
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temp [:model/Collection synced {:name             "Synced"
                                                 :namespace        collection/data-actions-ns
                                                 :is_remote_synced true
                                                 :location         "/"}]
          (mt/with-model-cleanup [:model/Action]
            (let [{v1 :version} (remote-sync.tu/push! url nil)
                  entity        {:name          "Create venue"
                                 :entity_id     (u/generate-nano-id)
                                 :collection_id (:entity_id synced)
                                 :type          "implicit"
                                 :implicit      [{:kind     "row/create"
                                                  :table_id [(:name (mt/db)) "PUBLIC" "VENUES"]}]
                                 :serdes/meta   [{:model "Action"}]}
                  [[_ action]]  (vec (serialization/normalize-all [(serialization/key-of entity)] (constantly [entity])))
                  v2            (remote-sync.tu/commit! url "main" {"collections/synced/create_venue.yaml"
                                                                    (serialization/entity-yaml action)})]
              (is (=? {:status :success :version v2} (remote-sync.tu/pull! url v1)))
              (is (t2/exists? :model/Action :entity_id (:entity_id entity)))
              (is (= [] (remote-sync.tu/local-changes! url v2))))))))))

(deftest pull-of-collection-without-synced-flag-test
  (testing "a Collection in the repository syncs, whether its file says so or not"
    (doseq [[what line] {"no line" "", "false" "is_remote_synced: false\n"}]
      (testing what
        (remote-sync.tu/with-repository [url]
          (remote-sync.tu/with-remote-sync [url :read-write]
            (mt/with-model-cleanup [:model/Collection]
              (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                             :model/Collection child  {:name "Child" :is_remote_synced true
                                                       :location (collection/children-location synced)}
                             :model/Card       card   {:name "Synced card" :collection_id (:id child)}]
                (let [{v1 :version} (remote-sync.tu/push! url nil)
                      collections   [synced child]
                      path          #(remote-sync.tu/entity-path! url "main" %)
                      paths         (mapv path collections)
                      without-line  #(str/replace (remote-sync.tu/read-file! url "main" %) "is_remote_synced: true\n" line)
                      files         (into {} (map (juxt identity without-line)) paths)
                      v2            (remote-sync.tu/commit! url "main" files)
                      flags         #(t2/select-fn-set :is_remote_synced :model/Collection :id [:in (mapv :id collections)])]
                  (is (every? #(not (str/includes? % "is_remote_synced: true")) (vals files)))
                  (collection/set-remote-synced! [synced] false)
                  (is (=? {:status :success :version v2} (remote-sync.tu/pull! url v1 {:force? true})))
                  (testing "a pull makes the Collections synced and leaves nothing to push"
                    (is (= #{true} (flags)))
                    (is (= [] (remote-sync.tu/local-changes! url v2)))
                    (is (=? {:status :success :outcome {:kind "push-skipped"}} (remote-sync.tu/push! url v2))))
                  (testing "a push of another change keeps their files as they are"
                    (card/update-cards! [{:id (:id card) :name "Renamed card"}])
                    (is (=? {:status :success :outcome {:kind "pushed" :count 1}} (remote-sync.tu/push! url v2)))
                    (is (= files (into {} (map (juxt identity #(remote-sync.tu/read-file! url "main" %))) paths)))))))))))))

(deftest pull-of-snippet-folder-test
  (testing "a Collection of a namespace that syncs as a whole keeps the flag of its file"
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temp [:model/Collection _      {:name "Library" :type "library" :location "/" :is_remote_synced true
                                                 :entity_id collections/library-entity-id}
                       :model/Collection folder {:name "Folder" :namespace "snippets" :location "/"}]
          (let [{v1 :version} (remote-sync.tu/push! url nil)]
            (is (some? (remote-sync.tu/entity-path! url "main" folder)))
            (is (= [] (remote-sync.tu/local-changes! url v1)))
            (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true})))
            (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id folder))))))))))

(deftest push-refuses-unsynced-goal-sources-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced   {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Collection unsynced {:name "Unsynced" :location "/"}
                     :model/Card       source   {:name "Unsynced goal source" :collection_id (:id unsynced)}
                     :model/Card       _        {:name                   "Synced chart"
                                                 :collection_id          (:id synced)
                                                 :display                :line
                                                 :visualization_settings {:graph.show_goal  true
                                                                          :graph.goal_value {:id     (:id source)
                                                                                             :type   "card"
                                                                                             :column "total"}}}]
        (testing "a push fails, naming the goal source, when a synced chart's goal reads unsynced content"
          (is (=? {:status :error :message #"Synced chart uses Card .+, which isn't synced\..*"}
                  (remote-sync.tu/push! url nil))))))))

(deftest push-refuses-unsynced-measure-goal-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced  {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Measure    measure {:name "Unsynced measure"}
                     :model/Card       _       {:name                   "Synced chart"
                                                :collection_id          (:id synced)
                                                :display                :progress
                                                :visualization_settings {:progress.goal {:id     (:id measure)
                                                                                         :type   "measure"
                                                                                         :column "count"}}}]
        (testing "a push names a goal's measure that isn't synced"
          (is (=? {:status :error :message #"Synced chart uses Measure .+, which isn't synced\..*"}
                  (remote-sync.tu/push! url nil))))))))

(deftest pull-of-query-this-instance-rejects-names-no-import-option-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name          "Synced card"
                                               :collection_id (:id synced)
                                               :dataset_query (lib/native-query (mt/metadata-provider)
                                                                                "SELECT {{x}}")}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card)]
          (remote-sync.tu/commit! url "main" {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                "type: text" "type: tag-type-from-the-future")})
          (testing "a pull refuses a query this instance cannot represent without naming SerDes import options"
            (let [message (try
                            (:message (remote-sync.tu/pull! url v1))
                            (catch Exception e
                              (tasks/error-message e)))]
              (is (re-find #"does not match this Metabase's query schema" message))
              (is (not (re-find #"continue_on_error|MB_SERIALIZATION_SKIP_SCHEMA_VALIDATION" message))))))))))

(deftest pull-starts-syncing-transforms-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temporary-setting-values [git-sync-transforms true]
        (mt/with-temp [:model/TransformTag tag {:name "Birds"}]
          (let [{v1 :version} (remote-sync.tu/push! url nil)]
            (testing "a push after transforms stop syncing deletes them from the repository, and no pull brings them back"
              (setting/set! :git-sync-transforms false)
              (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
              (is (false? (setting/get :git-sync-transforms))))
            (testing "a forced pull that would delete transforms which didn't sync stops, and they stay unsynced"
              (mt/with-temp [:model/TransformTag local {:name "Only here"}]
                (is (=? {:status :error :message #"The repository has a Library or transforms.*"}
                        (remote-sync.tu/pull! url v1 {:force? true})))
                (is (false? (setting/get :git-sync-transforms)))
                (is (t2/exists? :model/TransformTag :id (:id local)))))
            (testing "a forced pull that deletes none of them starts syncing transforms"
              (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true})))
              (is (true? (setting/get :git-sync-transforms)))
              (is (t2/exists? :model/TransformTag :id (:id tag))))))))))

(deftest pull-starts-syncing-library-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection         library {:name "Library" :type "library" :location "/" :is_remote_synced true
                                                        :entity_id collections/library-entity-id}
                     :model/NativeQuerySnippet _       {:name "Shared"}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)]
          (t2/update! :model/Collection :id (:id library) {:is_remote_synced false})
          (testing "a forced pull that would delete snippets which didn't sync stops, and the Library stays unsynced"
            (mt/with-temp [:model/NativeQuerySnippet local {:name "Only here"}]
              (is (=? {:status :error :message #"The repository has a Library or transforms.*"}
                      (remote-sync.tu/pull! url v1 {:force? true})))
              (is (false? (remote-sync/library-synced?)))
              (is (t2/exists? :model/NativeQuerySnippet :id (:id local)))))
          (testing "a forced pull that deletes none of them starts syncing the Library"
            (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true})))
            (is (true? (remote-sync/library-synced?)))))))))
