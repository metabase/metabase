(ns metabase-enterprise.remote-sync.custom-viz-plugins-test
  "Custom viz plugins are serdes entities: remote sync pulls and pushes them like data apps, with each plugin's
   bundle unpacked beside its `custom_viz_plugin.yaml` under `custom_viz_plugins/<slug>/`."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.custom-viz-plugin.cache :as cache]
   [metabase-enterprise.custom-viz-plugin.models.custom-viz-plugin :as custom-viz-plugin]
   [metabase-enterprise.custom-viz-plugin.settings :as custom-viz.settings]
   [metabase-enterprise.custom-viz-plugin.test-util :as cv.tu]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- plugin-files [identifier js]
  {"metabase-plugin.json" (json/encode {:name identifier :icon "icon.svg" :metabase {:version ">=1.60"}})
   "dist/index.js"        js
   "dist/assets/icon.svg" "<svg xmlns=\"http://www.w3.org/2000/svg\"/>"})

(defn- repo-paths
  "The paths plugin `identifier`'s files have in a repository."
  [identifier]
  (into #{(str "custom_viz_plugins/" identifier "/custom_viz_plugin.yaml")}
        (map #(str "custom_viz_plugins/" identifier "/" %))
        (keys (plugin-files identifier ""))))

(defn- plugin-tree
  "Repository files for plugin `identifier`: its YAML, as an export writes it so that a pulled plugin counts as
  unchanged, and the files of its bundle."
  [identifier js]
  (let [dir   (str "custom_viz_plugins/" identifier "/")
        files (plugin-files identifier js)]
    (into {(str dir "custom_viz_plugin.yaml")
           (serialization/entity-yaml {:serdes/meta [{:model "CustomVizPlugin"}]
                                       :identifier  identifier
                                       :files       (vec (sort (keys files)))})}
          (map (fn [[path content]] [(str dir path) content]))
          files)))

(defn- removed
  "The commit removing the files of `tree`."
  [tree]
  (update-vals tree (constantly nil)))

(defn- plugin-id [identifier]
  (t2/select-one-pk :model/CustomVizPlugin :identifier identifier))

(defn- stored-js [identifier]
  (-> (t2/select-one-fn :bundle [:model/CustomVizPlugin :bundle] :identifier identifier)
      cache/bundle->files
      (get "dist/index.js")
      (String. "UTF-8")))

(defn- pull-ok! [url base-version]
  (let [result (remote-sync.tu/pull! url base-version)]
    (is (=? {:status :success} result))
    (:version result)))

(defn- push-ok! [url base-version]
  (let [result (remote-sync.tu/push! url base-version)]
    (is (=? {:status :success} result))
    (:version result)))

(defn- upload! [status files]
  (mt/user-http-request :crowberto :post status "ee/custom-viz-plugin/"
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        {:file (cv.tu/make-tgz-bytes files)}))

(defn- replace-bundle! [status id files]
  (mt/user-http-request :crowberto :put status (str "ee/custom-viz-plugin/" id "/bundle")
                        {:request-options {:headers {"content-type" "multipart/form-data"}}}
                        {:file (cv.tu/make-tgz-bytes files)}))

(defn- delete-plugin! [status id]
  (mt/user-http-request :crowberto :delete status (str "ee/custom-viz-plugin/" id)))

(defn- register-dev-plugin!
  "Register a dev-only plugin `identifier` through the API, with the dev server stubbed out."
  [identifier]
  (mt/with-dynamic-fn-redefs [custom-viz.settings/custom-viz-plugin-dev-mode-enabled (constantly true)
                              cache/fetch-dev-manifest                                (constantly {:name identifier})
                              custom-viz-plugin/set-or-clear-dev-bundle!              (constantly nil)]
    (mt/user-http-request :crowberto :post 200 "ee/custom-viz-plugin/dev"
                          {:identifier identifier :dev_bundle_url "http://localhost:5173"})))

(defn- do-with-plugin-sync!
  "Calls `f` with the `file://` URL of a new repository, with custom visualizations on and remote sync syncing them
  with its `main` in `sync-type` mode."
  [sync-type f]
  (mt/with-premium-features #{:custom-viz}
    (mt/with-temporary-setting-values [csp-img-enabled true custom-viz-enabled true]
      (mt/with-model-cleanup [:model/CustomVizPlugin]
        (remote-sync.tu/with-repository [url]
          (remote-sync.tu/with-remote-sync [url sync-type]
            (mt/with-temporary-setting-values [git-sync-custom-viz true]
              (f url))))))))

(defmacro ^:private with-plugin-sync
  "Runs `body` with `url` bound to the repository remote sync syncs with (see [[do-with-plugin-sync!]])."
  [[url sync-type] & body]
  `(do-with-plugin-sync! ~sync-type (fn [~url] ~@body)))

(deftest pull-imports-updates-and-removes-plugins-test
  (with-plugin-sync [url :read-write]
    (let [v0 (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))]
      (testing "a pull registers the plugin"
        (pull-ok! url nil)
        (is (=? {:status :active :enabled true}
                (t2/select-one :model/CustomVizPlugin :identifier "thumbs"))))
      (let [id (plugin-id "thumbs")]
        (testing "a changed bundle updates the plugin in place, leaving `enabled` to the instance"
          (mt/user-http-request :crowberto :put 200 (str "ee/custom-viz-plugin/" id) {:enabled false})
          (let [v1 (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v2();"))]
            (pull-ok! url v0)
            (is (=? {:id id :enabled false} (t2/select-one :model/CustomVizPlugin :identifier "thumbs")))
            (is (= "v2();" (stored-js "thumbs")))
            (testing "a plugin whose directory is gone is deleted, and one under a new identifier is another plugin"
              (remote-sync.tu/commit! url "main" (merge (removed (plugin-tree "thumbs" "v2();"))
                                                        (plugin-tree "Thumbs2" "v2();")))
              (pull-ok! url v1)
              (is (not (t2/exists? :model/CustomVizPlugin :id id)))
              (is (= "v2();" (stored-js "Thumbs2"))))))))))

(deftest pull-refuses-a-plugin-whose-identifier-changes-case-test
  (testing "cards save a plugin's identifier exactly, so a pull refuses to replace a plugin with one under another case"
    (with-plugin-sync [url :read-write]
      (let [v0 (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))
            _  (pull-ok! url nil)
            id (plugin-id "thumbs")]
        (remote-sync.tu/commit! url "main" (merge (removed (plugin-tree "thumbs" "v1();"))
                                                  (plugin-tree "Thumbs" "v2();")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to load"
                              (remote-sync.tu/pull! url v0)))
        (is (= [id] (t2/select-pks-vec :model/CustomVizPlugin {:where [:= [:lower :identifier] "thumbs"]})))
        (is (= "v1();" (stored-js "thumbs")))
        (testing "once the local plugin is deleted, the pull lands the repository's"
          (delete-plugin! 204 id)
          (pull-ok! url v0)
          (is (= "v2();" (stored-js "Thumbs"))))))))

(deftest pull-updates-a-plugin-registered-here-test
  (testing "a plugin uploaded here is the repository's plugin of that identifier, so a pull updates it in place"
    (with-plugin-sync [url :read-write]
      (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))
      (upload! 200 (plugin-files "thumbs" "local();"))
      (let [id (plugin-id "thumbs")]
        (remote-sync.tu/pull! url nil {:force? true})
        (is (= id (plugin-id "thumbs")))
        (is (= "v1();" (stored-js "thumbs")))))))

(deftest forced-pull-keeps-plugins-uploaded-before-they-synced-test
  (testing "an instance upgraded to a release that can sync plugins keeps those it has when a forced pull brings none"
    (doseq [sync-type [:read-write :read-only]]
      (testing sync-type
        (with-plugin-sync [url sync-type]
          (mt/with-temporary-setting-values [git-sync-custom-viz false]
            (upload! 200 (plugin-files "thumbs" "v1();"))
            (remote-sync.tu/commit! url "main" {"README.md" "# Unrelated change\n"})
            ;; "Pull changes now" in the admin settings and auto-import on a read-only instance always force
            (is (=? {:status :success} (remote-sync.tu/pull! url nil {:force? true})))
            (is (true? (t2/exists? :model/CustomVizPlugin :identifier "thumbs")))))))))

(deftest pull-starts-syncing-custom-viz-test
  (with-plugin-sync [url :read-write]
    (upload! 200 (plugin-files "thumbs" "v1();"))
    (let [v1 (push-ok! url nil)]
      (testing "a pull doesn't start syncing plugins when it brings none that changed"
        (setting/set! :git-sync-custom-viz false)
        (pull-ok! url v1)
        (is (false? (setting/get :git-sync-custom-viz))))
      (testing "a forced pull that would delete plugins which didn't sync stops, and they stay unsynced"
        (let [{local-id :id} (upload! 200 (plugin-files "ops" "ops();"))]
          (is (=? {:status :error :message #"Pulling would delete content that is only on this instance and doesn't sync yet\..*turn on \"Sync custom visualizations\".*"}
                  (remote-sync.tu/pull! url v1 {:force? true})))
          (is (false? (setting/get :git-sync-custom-viz)))
          (is (true? (t2/exists? :model/CustomVizPlugin :id local-id)))
          (delete-plugin! 204 local-id)))
      (testing "a pull doesn't change plugin sync that an environment variable sets"
        (mt/with-temp-env-var-value! [mb-git-sync-custom-viz false]
          (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true}))))
        (is (false? (setting/get :git-sync-custom-viz))))
      (testing "a forced pull that deletes no plugin only here starts syncing plugins"
        (is (=? {:status :success} (remote-sync.tu/pull! url v1 {:force? true})))
        (is (true? (setting/get :git-sync-custom-viz)))
        (is (true? (t2/exists? :model/CustomVizPlugin :identifier "thumbs")))))))

(deftest forced-pull-refusal-says-how-to-keep-plugins-test
  (doseq [[sync-type protected? remedy] [[:read-only  false #"switch to read-write, turn on \"Sync custom visualizations\""]
                                         [:read-write true  #"unprotect the main branch if needed, turn on \"Sync custom visualizations\""]]]
    (testing (str sync-type (when protected? ", main branch protected"))
      (with-plugin-sync [url sync-type]
        (mt/with-temporary-setting-values [git-sync-custom-viz       false
                                           git-sync-branch-read-only protected?]
          (upload! 200 (plugin-files "ops" "ops();"))
          (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))
          (let [{:keys [status message]} (remote-sync.tu/pull! url nil {:force? true})]
            (is (= :error status))
            (is (re-find remedy (str message)))))))))

(deftest forced-pull-keeps-plugins-only-here-when-env-syncs-them-test
  (testing "with MB_GIT_SYNC_CUSTOM_VIZ=true, a forced pull into a read-only worktree refuses to delete plugins only on this instance"
    (doseq [[sync-type protected? remedy] [[:read-only  false #"Switch to read-write and push it first"]
                                           [:read-write true  #"Unprotect the main branch"]]]
      (testing (str sync-type (when protected? ", main branch protected"))
        (with-plugin-sync [url sync-type]
          (mt/with-temporary-setting-values [git-sync-custom-viz       false
                                             git-sync-branch-read-only protected?]
            (upload! 200 (plugin-files "ops" "ops();"))
            (remote-sync.tu/commit! url "main" {"README.md" "# Content without plugins\n"})
            (mt/with-temp-env-var-value! [mb-git-sync-custom-viz true]
              (let [{:keys [status message]} (remote-sync.tu/pull! url nil {:force? true})]
                (is (= :error status))
                (is (re-find remedy (str message))))
              (is (true? (t2/exists? :model/CustomVizPlugin :identifier "ops"))))))))))

(deftest pushing-plugins-only-here-lets-a-forced-pull-keep-them-test
  (testing "unprotecting main, pushing and protecting it again is how a refused forced pull goes through"
    (with-plugin-sync [url :read-write]
      (upload! 200 (plugin-files "ops" "ops();"))
      (mt/with-temporary-setting-values [git-sync-branch-read-only true]
        (is (=? {:status :error} (remote-sync.tu/pull! url nil {:force? true})))
        (setting/set! :git-sync-branch-read-only false)
        (let [version (push-ok! url nil)]
          (setting/set! :git-sync-branch-read-only true)
          (is (=? {:status :success} (remote-sync.tu/pull! url version {:force? true})))
          (is (true? (t2/exists? :model/CustomVizPlugin :identifier "ops"))))))))

(deftest read-only-instance-refuses-a-bundle-for-a-dev-only-plugin-test
  (testing "once plugins sync, a read-only instance refuses a bundle for any plugin, dev-only ones included"
    (with-plugin-sync [url :read-only]
      (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))
      (pull-ok! url nil)
      (let [dev-id (t2/insert-returning-pk! :model/CustomVizPlugin {:identifier     "dev-only"
                                                                    :display_name   "dev-only"
                                                                    :status         :active
                                                                    :dev_bundle_url "http://localhost:5173"})]
        (testing "control: a pulled plugin"
          (replace-bundle! 403 (plugin-id "thumbs") (plugin-files "thumbs" "v2();")))
        (replace-bundle! 403 dev-id (plugin-files "dev-only" "local();"))
        (is (nil? (t2/select-one-fn :bundle_hash :model/CustomVizPlugin :id dev-id)))))))

(deftest read-only-instance-without-plugin-sync-accepts-plugin-changes-test
  (testing "plugins that don't sync are this instance's, so a read-only instance uploads, replaces and deletes them"
    (with-plugin-sync [_url :read-only]
      (mt/with-temporary-setting-values [git-sync-custom-viz false]
        (let [{id :id} (upload! 200 (plugin-files "ops" "ops();"))]
          (replace-bundle! 200 id (plugin-files "ops" "v2();"))
          (delete-plugin! 204 id))))))

(deftest push-writes-and-removes-only-plugin-files-test
  (with-plugin-sync [url :read-write]
    (let [unowned {"custom_viz_plugins/thumbs/src/index.tsx" "export default null;"
                   "custom_viz_plugins/README.md"            "# plugins"}
          v0      (remote-sync.tu/commit! url "main" unowned)
          paths   #(set (filter (partial re-find #"^custom_viz_plugins/") (remote-sync.tu/files! url "main")))]
      (upload! 200 (plugin-files "thumbs" "v1();"))
      (testing "an uploaded plugin is a change to push, named by its identifier"
        (is (=? [{:key [:model/CustomVizPlugin "thumbs"]
                  :status "create"}]
                (remote-sync.tu/local-changes! url v0))))
      (testing "a push writes the plugin's YAML and bundle files, beside the files it does not own"
        (let [v1 (push-ok! url v0)]
          (is (= (into (repo-paths "thumbs") (keys unowned)) (paths)))
          (testing "a replaced bundle is pushed"
            (replace-bundle! 200 (plugin-id "thumbs") (plugin-files "thumbs" "v2();"))
            (let [v2 (push-ok! url v1)]
              (is (= "v2();" (remote-sync.tu/read-file! url "main" "custom_viz_plugins/thumbs/dist/index.js")))
              (testing "a deleted plugin's files are removed; other plugins' and unowned files stay"
                (upload! 200 (plugin-files "ops" "ops();"))
                (delete-plugin! 204 (plugin-id "thumbs"))
                (push-ok! url v2)
                (is (= (into (repo-paths "ops") (keys unowned)) (paths)))))))))))

(deftest dev-only-plugins-are-not-synced-test
  (with-plugin-sync [url :read-write]
    (let [v0 (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))]
      (pull-ok! url nil)
      (let [{dev-id :id} (register-dev-plugin! "dev-only")]
        (is (empty? (remote-sync.tu/local-changes! url v0)))
        (push-ok! url v0)
        (is (not-any? #(re-find #"dev_only" %) (remote-sync.tu/files! url "main")))
        (pull-ok! url v0)
        (is (t2/exists? :model/CustomVizPlugin :id dev-id))))))

(deftest pull-replaces-a-dev-only-plugin-test
  (with-plugin-sync [url :read-write]
    (let [{id :id} (register-dev-plugin! "thumbs")
          v0       (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))]
      (testing "a dev-only plugin of a pulled identifier becomes the repository's plugin, no longer served from its dev URL"
        (remote-sync.tu/pull! url nil {:force? true})
        (is (=? {:id id :status :active :bundle_hash some? :dev_bundle_url nil}
                (t2/select-one :model/CustomVizPlugin :identifier "thumbs")))
        (is (= "v1();" (stored-js "thumbs"))))
      (testing "a dev URL an admin then sets over the bundle survives the next pull"
        (t2/update! :model/CustomVizPlugin :id id {:dev_bundle_url "http://localhost:5173"})
        (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v2();"))
        (pull-ok! url v0)
        (is (=? {:id id :dev_bundle_url "http://localhost:5173"}
                (t2/select-one :model/CustomVizPlugin :identifier "thumbs")))
        (is (= "v2();" (stored-js "thumbs")))))))

(deftest read-only-instance-refuses-plugin-changes-test
  (with-plugin-sync [url :read-only]
    (remote-sync.tu/commit! url "main" (plugin-tree "thumbs" "v1();"))
    (pull-ok! url nil)
    (let [id (plugin-id "thumbs")]
      (upload! 403 (plugin-files "ops" "ops();"))
      (testing "an invalid bundle is refused before it is validated"
        (upload! 403 (dissoc (plugin-files "ops" "ops();") "dist/index.js")))
      (replace-bundle! 403 id (plugin-files "thumbs" "v2();"))
      (delete-plugin! 403 id)
      (testing "dev-only plugins can't be registered"
        (mt/with-dynamic-fn-redefs [custom-viz.settings/custom-viz-plugin-dev-mode-enabled (constantly true)]
          (mt/user-http-request :crowberto :post 403 "ee/custom-viz-plugin/dev"
                                {:identifier "dev-only" :dev_bundle_url "http://localhost:5173"})))
      (testing "a pulled plugin can't be pointed at a dev server, only taken off one"
        (mt/with-dynamic-fn-redefs [custom-viz.settings/custom-viz-plugin-dev-mode-enabled (constantly true)]
          (mt/user-http-request :crowberto :put 403 (str "ee/custom-viz-plugin/" id "/dev-url")
                                {:dev_bundle_url "http://localhost:5173"})
          (is (= {:dev_bundle_url nil}
                 (mt/user-http-request :crowberto :put 200 (str "ee/custom-viz-plugin/" id "/dev-url")
                                       {:dev_bundle_url nil})))))
      (testing "`enabled` and existing dev-only plugins stay this instance's"
        (is (false? (:enabled (mt/user-http-request :crowberto :put 200 (str "ee/custom-viz-plugin/" id) {:enabled false}))))
        (let [dev-id (t2/insert-returning-pk! :model/CustomVizPlugin
                                              {:identifier     "dev-only"
                                               :display_name   "dev-only"
                                               :status         :active
                                               :dev_bundle_url "http://localhost:5173"})]
          (testing "but can't be pointed at another dev server"
            (mt/with-dynamic-fn-redefs [custom-viz.settings/custom-viz-plugin-dev-mode-enabled (constantly true)]
              (mt/user-http-request :crowberto :put 403 (str "ee/custom-viz-plugin/" dev-id "/dev-url")
                                    {:dev_bundle_url "http://localhost:5174"})
              (is (= "http://localhost:5173" (t2/select-one-fn :dev_bundle_url :model/CustomVizPlugin :id dev-id)))))
          (delete-plugin! 204 dev-id))))))
