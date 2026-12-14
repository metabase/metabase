(ns metabase-enterprise.remote-sync.sync-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.dependencies.task.remote-sync-object :as task.remote-sync-object]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.sync :as sync]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase-enterprise.remote-sync.test-util :as remote-sync.tu]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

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

(defn- with-schema-version
  "The YAML `yaml` of a CardTest with the schema version `version` in its `serdes/meta`."
  [yaml version]
  (str/replace yaml #"(?m)^(- model: CardTest)$" (str "$1\n  schema_version: " version)))

(defn- card-test-yaml
  "The YAML of the CardTest `template` with the entity id `entity-id` and the name `test-name`, and of the card `card`
  when given."
  ([template entity-id test-name]
   (-> template
       (str/replace #"(?m)^entity_id: .*$" (str "entity_id: " entity-id))
       (str/replace #"(?m)^name: .*$" (str "name: " test-name))))
  ([template entity-id test-name card]
   (-> (card-test-yaml template entity-id test-name)
       (str/replace #"(?m)^card_id: .*$" (str "card_id: " (:entity_id card))))))

(defn- paths-holding!
  "The paths of the files at the tip of `main` of the repository of `url` that hold `entity_id: entity-id`."
  [url entity-id]
  (set (filter #(str/includes? (remote-sync.tu/read-file! url "main" %) (str "entity_id: " entity-id))
               (remote-sync.tu/files! url "main"))))

(defn- card-test-template!
  "The YAML file of a CardTest of the card `card`, pushed to the repository of `url` and deleted from the app DB."
  [url card]
  (mt/with-temp [:model/CardTest card-test {:card_id (:id card) :name "Template test"}]
    (remote-sync.tu/push! url nil)
    (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" card-test))))

(deftest pull-and-push-leave-files-too-new-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              newer         {"collections/main/synced/future.yaml"
                             (str "entity_id: futurefuturefuture000\n"
                                  "serdes/meta:\n- model: FutureTest\n  schema_version: 1\n")
                             "collections/main/synced/newer.yaml"
                             (str "entity_id: newernewernewernewer0\nname: Newer\n"
                                  "serdes/meta:\n- model: CardTest\n  schema_version: 1\n")}
              v2            (remote-sync.tu/commit! url "main" newer)]
          (testing "a pull skips the entities newer than this instance reads, with a warning that names each file"
            (mt/with-log-messages-for-level [messages [metabase-enterprise.remote-sync.content :warn]]
              (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
              (is (not (t2/exists? :model/CardTest :entity_id "newernewernewernewer0")))
              (is (= #{"\"collections/main/synced/future.yaml\"" "\"collections/main/synced/newer.yaml\""}
                     (into #{}
                           (keep #(second (re-find #"^Skipping (\S+): it is " (str (:message %)))))
                           (messages))))))
          (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
          (testing "a push leaves their files as they are"
            (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
            (is (= newer (into {} (map (juxt key #(remote-sync.tu/read-file! url "main" (key %)))) newer)))))))))

(deftest pull-and-push-keep-held-entity-whose-file-is-too-new-test
  (doseq [[description rewrite expected-name too-new?]
          [["a pull updates a data test whose file changed at the same schema version"
            #(str/replace % "name: Synced card test" "name: Renamed remotely")
            "Renamed remotely"
            false]
           ["a pull keeps a held data test whose file a newer build rewrote at a higher schema version"
            #(-> % (str/replace "name: Synced card test" "name: Renamed remotely") (with-schema-version 1))
            "Synced card test"
            true]]]
    (testing description
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-temp [:model/Collection  synced    {:name "Synced" :is_remote_synced true :location "/"}
                         :model/Card        card      {:name "Synced card" :collection_id (:id synced)}
                         :model/CardTest    card-test {:card_id (:id card) :name "Synced card test"}
                         :model/DataTestRun run       {:test_type  :card
                                                       :test_id    (:id card-test)
                                                       :start_time (t/offset-date-time)}]
            (let [{v1 :version} (remote-sync.tu/push! url nil)
                  path          (remote-sync.tu/entity-path! url "main" card-test)
                  rewritten     (rewrite (remote-sync.tu/read-file! url "main" path))
                  v2            (remote-sync.tu/commit! url "main" {path rewritten})]
              (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
              (is (= expected-name (t2/select-one-fn :name :model/CardTest :id (:id card-test))))
              (is (= (:id card-test) (t2/select-one-fn :test_id :model/DataTestRun :id (:id run))))
              (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
              (is (=? {:status :success} (remote-sync.tu/push! url v2)))
              (when too-new?
                (testing "and a push leaves its file as it is"
                  (is (= rewritten (remote-sync.tu/read-file! url "main" path))))))))))))

(deftest pull-of-non-numeric-schema-version-names-the-file-test
  (let [malformed "collections/main/synced/malformed.yaml"]
    (doseq [[description schema-version]
            [["a pull of a file without schema_version loads it and the other files" nil]
             ["a pull of a file whose schema_version is a string fails naming that file, and loads nothing" "\"2\""]]]
      (testing description
        (remote-sync.tu/with-repository [url]
          (remote-sync.tu/with-remote-sync [url :read-write]
            (mt/with-model-cleanup [:model/Card]
              (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                             :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
                (let [{v1 :version} (remote-sync.tu/push! url nil)
                      template      (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" card))
                      card-yaml     (fn [entity-id card-name version]
                                      (-> template
                                          (str/replace #"(?m)^entity_id: .*$" (str "entity_id: " entity-id))
                                          (str/replace #"(?m)^name: .*$" (str "name: " card-name))
                                          (str/replace #"(?m)^(- model: Card)$"
                                                       (str "$1" (some->> version (str "\n  schema_version: "))))))]
                  (remote-sync.tu/commit! url "main" {"collections/main/synced/valid.yaml"
                                                      (card-yaml "validvalidvalidvalid0" "Valid" nil)
                                                      malformed
                                                      (card-yaml "malformedmalformedmal" "Malformed" schema-version)})
                  (let [result  (try (remote-sync.tu/pull! url v1)
                                     (catch Throwable e e))
                        message (str (ex-message result) (:message result))]
                    (if schema-version
                      (do (is (str/includes? message malformed))
                          (is (str/includes? message "not a positive integer"))
                          (is (not (t2/exists? :model/Card :entity_id "validvalidvalidvalid0"))))
                      (is (and (t2/exists? :model/Card :entity_id "validvalidvalidvalid0")
                               (t2/exists? :model/Card :entity_id "malformedmalformedmal"))))))))))))))

(deftest push-keeps-too-new-file-at-path-of-local-entity-test
  (let [newer-path "collections/main/synced/newer.yaml"]
    (doseq [[description local-name local-path]
            [["a push keeps a skipped file when a local entity's file has another path"
              "Different" "collections/main/synced/different.yaml"]
             ["a push keeps a skipped file when a local entity's name would give it that file's path"
              "Newer" nil]]]
      (testing description
        (remote-sync.tu/with-repository [url]
          (remote-sync.tu/with-remote-sync [url :read-write]
            (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                           :model/Card       card   {:name "Synced card" :collection_id (:id synced)}]
              (let [newer-yaml    (-> (card-test-template! url card)
                                      (card-test-yaml "newernewernewernewer0" "Newer")
                                      (with-schema-version 1))
                    {v1 :version} (remote-sync.tu/push! url nil)
                    v2            (remote-sync.tu/commit! url "main" {newer-path newer-yaml})]
                (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
                (mt/with-temp [:model/Card local {:name local-name :collection_id (:id synced)}]
                  (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
                  (when local-path
                    (is (= local-path (remote-sync.tu/entity-path! url "main" local))))
                  (is (= newer-yaml (remote-sync.tu/read-file! url "main" newer-path))))))))))))

(deftest push-deletes-too-new-file-whose-dependency-is-deleted-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       tested {:name "Tested card" :collection_id (:id synced)}
                     :model/Card       other  {:name "Other card" :collection_id (:id synced)}]
        (let [template      (card-test-template! url other)
              {v1 :version} (remote-sync.tu/push! url nil)
              test-yaml     (fn [entity-id card]
                              (-> template (card-test-yaml entity-id "Newer" card) (with-schema-version 1)))
              stranded      "collections/main/synced/stranded.yaml"
              kept          "collections/main/synced/kept.yaml"
              v2            (remote-sync.tu/commit! url "main" {stranded (test-yaml "strandedstrandedstran" tested)
                                                                kept     (test-yaml "keptkeptkeptkeptkept0" other)})]
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (card/delete-cards! [(:id tested)])
          (testing "a push deletes a skipped test file whose card was deleted, and keeps one whose card is still synced"
            (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
            (is (nil? (remote-sync.tu/read-file! url "main" stranded)))
            (is (= (test-yaml "keptkeptkeptkeptkept0" other) (remote-sync.tu/read-file! url "main" kept)))))))))

(deftest push-keeps-local-entity-that-depends-on-held-entity-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                     :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card)
              v2            (remote-sync.tu/commit! url "main"
                                                    {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                       #"(?m)^(- model: Card)$"
                                                                       "$1\n  schema_version: 1")})]
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (data-testing.models.card-test/update-card-tests! [{:id (:id card-test) :name "Renamed locally"}])
          (testing "a push of a data test whose card is held succeeds, and writes the test"
            (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
            (is (str/includes? (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" card-test))
                               "name: Renamed locally"))))))))

(defn- do-with-card-test-at-version-1
  "Calls `thunk` while the spec of CardTest is at schema version 1, with `version-0-schema` as its version 0 schema."
  [version-0-schema thunk]
  (let [original (get-method serialization/spec :model/CardTest)]
    (.addMethod ^clojure.lang.MultiFn serialization/spec :model/CardTest
                (fn [model] (assoc (original model) :schema-version 1 :version-schemas {0 version-0-schema})))
    (try
      (thunk)
      (finally
        (.addMethod ^clojure.lang.MultiFn serialization/spec :model/CardTest original)))))

(deftest push-writes-lowest-schema-version-that-reads-entity-test
  (doseq [[description version-0-schema expected-meta]
          [["a push writes no schema version for a data test that version 0 reads"
            :any
            "serdes/meta:\n- model: CardTest\n"]
           ["a push writes version 1 for a data test that version 0 does not read"
            [:fn (constantly false)]
            "serdes/meta:\n- model: CardTest\n  schema_version: 1\n"]]]
    (testing description
      (do-with-card-test-at-version-1
       version-0-schema
       (fn []
         (remote-sync.tu/with-repository [url]
           (remote-sync.tu/with-remote-sync [url :read-write]
             (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                            :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                            :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
               (remote-sync.tu/push! url nil)
               (is (str/ends-with? (remote-sync.tu/read-file! url "main"
                                                              (remote-sync.tu/entity-path! url "main" card-test))
                                   expected-meta))))))))))

(deftest pull-loads-held-entity-whose-file-becomes-readable-test
  (doseq [[description base-version]
          [["a pull loads a held data test whose file was readable in the base tree" nil]
           ["a pull loads a held data test whose file was too new in the base tree and is readable at the tip" 1]]]
    (testing description
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                         :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                         :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
            (let [{v1 :version} (remote-sync.tu/push! url nil)
                  path          (remote-sync.tu/entity-path! url "main" card-test)
                  original      (remote-sync.tu/read-file! url "main" path)
                  v2            (remote-sync.tu/commit! url "main"
                                                        {path (cond-> (str/replace original "name: Synced card test"
                                                                                   "name: Renamed in base")
                                                                base-version (with-schema-version base-version))})
                  _             (remote-sync.tu/pull! url v1)
                  readable      (str/replace original "name: Synced card test" "name: Renamed at tip")
                  v3            (remote-sync.tu/commit! url "main" {path readable})]
              (is (=? {:status :success} (remote-sync.tu/pull! url v2)))
              (is (= "Renamed at tip" (t2/select-one-fn :name :model/CardTest :id (:id card-test))))
              (testing "and a push leaves the tip's file as it is"
                (is (=? {:status :success} (remote-sync.tu/push! url v3)))
                (is (= [readable] (map #(remote-sync.tu/read-file! url "main" %)
                                       (paths-holding! url (:entity_id card-test)))))))))))))

(deftest push-keeps-file-of-unheld-entity-that-becomes-readable-test
  (doseq [[description base-version]
          [["a push keeps the file of a data test that was readable in the base tree" nil]
           ["a push keeps the file of a data test that was too new in the base tree and is readable at the tip" 1]]]
    (testing description
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-model-cleanup [:model/CardTest]
            (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                           :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                           :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
              (let [{v1 :version} (remote-sync.tu/push! url nil)
                    template      (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" card-test))
                    path          (str/replace (remote-sync.tu/entity-path! url "main" card-test) #"[^/]+$" "remote_test.yaml")
                    v2            (remote-sync.tu/commit! url "main"
                                                          {path (cond-> (card-test-yaml template "remotetestremotetest0" "Remote test")
                                                                  base-version (with-schema-version base-version))})
                    _             (remote-sync.tu/pull! url v1)
                    readable      (card-test-yaml template "remotetestremotetest0" "Remote test at tip")
                    v3            (remote-sync.tu/commit! url "main" {path readable})]
                (is (=? {:status :success} (remote-sync.tu/pull! url v2)))
                (is (=? {:status :success} (remote-sync.tu/push! url v3)))
                (is (= [readable] (map #(remote-sync.tu/read-file! url "main" %)
                                       (paths-holding! url "remotetestremotetest0"))))))))))))

(deftest push-keeps-too-new-test-whose-card-was-too-new-in-base-tree-test
  (doseq [[description card-version]
          [["a push keeps a too-new test file whose card was readable in the base tree" nil]
           ["a push keeps a too-new test file whose card was too new in the base tree and is readable at the tip" 1]]]
    (testing description
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                         :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                         :model/Card       other     {:name "Other card" :collection_id (:id synced)}
                         :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
            (let [{v1 :version} (remote-sync.tu/push! url nil)
                  card-path     (remote-sync.tu/entity-path! url "main" card)
                  card-yaml     (remote-sync.tu/read-file! url "main" card-path)
                  test-path     (str/replace (remote-sync.tu/entity-path! url "main" card-test) #"[^/]+$" "remote_test.yaml")
                  test-yaml     (-> (remote-sync.tu/read-file! url "main" (remote-sync.tu/entity-path! url "main" card-test))
                                    (card-test-yaml "remotetestremotetest0" "Remote test")
                                    (with-schema-version 1))
                  v2            (remote-sync.tu/commit! url "main"
                                                        {"NOTES.md" "Changed elsewhere\n"
                                                         card-path  (cond-> card-yaml
                                                                      card-version (str/replace #"(?m)^(- model: Card)$"
                                                                                                (str "$1\n  schema_version: " card-version)))})]
              (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
              (remote-sync.tu/commit! url "main" {card-path card-yaml test-path test-yaml})
              (card/update-cards! [{:id (:id other) :name "Renamed locally"}])
              (is (=? {:status :success} (remote-sync.tu/push! url v2)))
              (is (= card-yaml (remote-sync.tu/read-file! url "main" card-path)))
              (is (= test-yaml (remote-sync.tu/read-file! url "main" test-path))))))))))

(deftest push-keeps-too-new-test-whose-card-reference-has-newer-shape-test
  (doseq [[description reshape]
          [["a push keeps a too-new test file whose card_id has this instance's shape" identity]
           ["a push keeps a too-new test file whose card_id has a newer shape" #(str/replace % #"(?m)^card_id: (.*)$" "card_id:\n  entity_id: $1")]]]
    (testing description
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                         :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                         :model/Card       other     {:name "Other card" :collection_id (:id synced)}
                         :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
            (let [{v1 :version} (remote-sync.tu/push! url nil)
                  card-test-path (remote-sync.tu/entity-path! url "main" card-test)
                  test-path      (str/replace card-test-path #"[^/]+$" "remote_test.yaml")
                  test-yaml      (-> (remote-sync.tu/read-file! url "main" card-test-path)
                                     (card-test-yaml "remotetestremotetest0" "Remote test")
                                     reshape
                                     (with-schema-version 1))
                  v2             (remote-sync.tu/commit! url "main" {test-path test-yaml})]
              (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
              (card/update-cards! [{:id (:id other) :name "Renamed locally"}])
              (is (=? {:status :success} (remote-sync.tu/push! url v2)))
              (is (= test-yaml (remote-sync.tu/read-file! url "main" test-path))))))))))

(deftest push-of-instance-that-skips-file-keeps-paths-of-same-named-files-test
  (let [entity-ids ["aaaaaaaaaaaaaaaaaaaaa" "bbbbbbbbbbbbbbbbbbbbb" "ccccccccccccccccccccc"]
        too-new-id (second entity-ids)]
    (remote-sync.tu/with-repository [url]
      (remote-sync.tu/with-remote-sync [url :read-write]
        (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                       :model/Card       card   {:name "Synced card" :collection_id (:id synced)}
                       :model/CardTest   _      {:card_id (:id card) :name "Foo" :entity_id (first entity-ids)}
                       :model/CardTest   _      {:card_id (:id card) :name "Foo" :entity_id too-new-id}
                       :model/CardTest   _      {:card_id (:id card) :name "Foo" :entity_id (last entity-ids)}]
          (let [paths         #(mapv (fn [entity-id] (remote-sync.tu/entity-path! url "main" {:entity_id entity-id}))
                                     entity-ids)
                {v1 :version} (do-with-card-test-at-version-1
                               [:fn #(not= too-new-id (:entity_id %))]
                               #(remote-sync.tu/push! url nil))
                written       (paths)]
            (is (str/includes? (remote-sync.tu/read-file! url "main" (second written)) "schema_version: 1"))
            (t2/delete! :model/CardTest :entity_id too-new-id)
            (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
            (testing "a push of an instance that skips one of three same-named files keeps the paths of all three"
              (is (=? {:status :success} (remote-sync.tu/push! url v1)))
              (is (= written (paths))))))))))

(deftest push-deletes-resource-files-of-stranded-file-test
  (doseq [[description delete-collection? expected]
          [["a push keeps a too-new data app and its bundle whose collection is synced"
            false #{"data_apps/remote-app/data_app.yaml" "data_apps/remote-app/dist/index.js"}]
           ["a push deletes a too-new data app and its bundle whose collection it deleted"
            true #{}]]]
    (testing description
      (remote-sync.tu/with-repository [url]
        (remote-sync.tu/with-remote-sync [url :read-write]
          (mt/with-additional-premium-features #{:data-apps}
            (mt/with-temp [:model/Collection collection {:name "App collection" :is_remote_synced true :location "/"}
                           :model/Collection other      {:name "Other" :is_remote_synced true :location "/"}]
              (let [{v1 :version} (remote-sync.tu/push! url nil)
                    v2            (remote-sync.tu/commit!
                                   url "main"
                                   {"data_apps/remote-app/data_app.yaml"
                                    (str "allowed_hosts: []\ncollection: " (:entity_id collection)
                                         "\nentity_id: remoteappremoteapp000\nname: Remote app\npath: ./dist/index.js\n"
                                         "slug: remote-app\nversion: 1\nserdes/meta:\n- model: DataApp\n  schema_version: 1\n")
                                    "data_apps/remote-app/dist/index.js" "console.log(1);"})]
                (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
                (if delete-collection?
                  (t2/delete! :model/Collection :id (:id collection))
                  (t2/update! :model/Collection :id (:id other) {:name "Other renamed"}))
                (is (=? {:status :success} (remote-sync.tu/push! url v2)))
                (is (= expected (into #{} (filter #(str/starts-with? % "data_apps/")) (remote-sync.tu/files! url "main"))))))))))))

(deftest push-writes-held-entity-to-no-second-file-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                     :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card-test)
              v2            (remote-sync.tu/commit! url "main"
                                                    {path (-> (remote-sync.tu/read-file! url "main" path)
                                                              (str/replace "name: Synced card test" "name: Renamed remotely")
                                                              (with-schema-version 1))})]
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (card/update-cards! [{:id (:id card) :name "Renamed locally"}])
          (testing "a push that moves a held data test's card writes the held data test to no other file"
            (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
            (is (= #{path} (paths-holding! url (:entity_id card-test))))))))))

(deftest push-decides-stranding-per-file-of-shared-entity-id-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       tested {:name "Tested card" :collection_id (:id synced)}
                     :model/Card       other  {:name "Other card" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              test-yaml     (fn [card]
                              (str "card_id: " (:entity_id card) "\nentity_id: sharedsharedsharedsha\nname: Newer\n"
                                   "serdes/meta:\n- model: CardTest\n  schema_version: 1\n"))
              stranded      "collections/main/synced/stranded.yaml"
              kept          "collections/main/synced/sub/kept.yaml"
              v2            (remote-sync.tu/commit! url "main" {stranded (test-yaml tested)
                                                                kept     (test-yaml other)})]
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (card/delete-cards! [(:id tested)])
          (testing "a push deletes the skipped file of a deleted card, and keeps one with the same entity id whose card is synced"
            (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
            (is (nil? (remote-sync.tu/read-file! url "main" stranded)))
            (is (= (test-yaml other) (remote-sync.tu/read-file! url "main" kept)))))))))

(deftest push-keeps-files-of-held-collection-in-its-folder-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       one    {:name "One" :collection_id (:id synced)}
                     :model/Card       _      {:name "Two" :collection_id (:id synced)}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" synced)
              v2            (remote-sync.tu/commit! url "main"
                                                    {path (str/replace (remote-sync.tu/read-file! url "main" path)
                                                                       #"(?m)^(- model: Collection)$"
                                                                       "$1\n  schema_version: 1")})]
          (is (= "collections/main/synced.yaml" path))
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (card/update-cards! [{:id (:id one) :name "One renamed"}])
          (testing "a push keeps the files of a held collection in the collection's folder"
            (is (=? {:status :success :outcome {:kind "pushed"}} (remote-sync.tu/push! url v2)))
            (is (= #{"collections/main/synced.yaml"
                     "collections/main/synced/one_renamed.yaml"
                     "collections/main/synced/two.yaml"}
                   (into #{} (filter #(str/starts-with? % "collections/")) (remote-sync.tu/files! url "main"))))))))))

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

(deftest local-changes-leave-out-held-entity-test
  (remote-sync.tu/with-repository [url]
    (remote-sync.tu/with-remote-sync [url :read-write]
      (mt/with-temp [:model/Collection synced    {:name "Synced" :is_remote_synced true :location "/"}
                     :model/Card       card      {:name "Synced card" :collection_id (:id synced)}
                     :model/CardTest   card-test {:card_id (:id card) :name "Synced card test"}]
        (let [{v1 :version} (remote-sync.tu/push! url nil)
              path          (remote-sync.tu/entity-path! url "main" card-test)
              v2            (remote-sync.tu/commit! url "main"
                                                    {path (-> (remote-sync.tu/read-file! url "main" path)
                                                              (str/replace "name: Synced card test" "name: Newer test")
                                                              (with-schema-version 1))})]
          (is (=? {:status :success} (remote-sync.tu/pull! url v1)))
          (testing "a data test held because its file is too new is not a local change"
            (is (= [] (remote-sync.tu/local-changes! url v2)))))))))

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
