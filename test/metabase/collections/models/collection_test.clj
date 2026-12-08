(ns metabase.collections.models.collection-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.collections.models.collection-test]}}}}}}
  (:refer-clojure :exclude [descendants])
  (:require
   [clojure.math.combinatorics :as math.combo]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.impl :as audit]
   [metabase.collections.db :as collections.db]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.schema :as collections.schema]
   [metabase.config.core :as config]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as card]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :test-users :test-users-personal-collections))

(defn- lucky-collection-children-location []
  (collection/children-location (collection/user->personal-collection (mt/user->id :lucky))))

(deftest ^:parallel format-personal-collection-name-test
  (testing "test that the Personal collection name formatting outputs correct strings"
    (is (= "Meta Base's Personal Collection"
           (collection/format-personal-collection-name "Meta" "Base" "MetaBase@metabase.com" :site)))
    (is (= "Meta's Personal Collection"
           (collection/format-personal-collection-name "Meta" nil "MetaBase@metabase.com" :site)))
    (is (= "Base's Personal Collection"
           (collection/format-personal-collection-name nil "Base" "MetaBase@metabase.com" :site)))
    (is (= "MetaBase@metabase.com's Personal Collection"
           (collection/format-personal-collection-name nil nil "MetaBase@metabase.com" :site)))))

(deftest format-personal-collection-name-length-test
  (testing "test that an unrealistically long collection name with unicode letters is still less than the max length for a slug (metabase#33917)"
    (mt/with-temporary-setting-values [site-locale "ru"]
      (is (<= (count (#'collection/slugify (collection/format-personal-collection-name (apply str (repeat 256 "Б"))
                                                                                       (apply str (repeat 256 "Б"))
                                                                                       "MetaBase@metabase.com"
                                                                                       :site)))
              (var-get #'collection/collection-slug-max-length))))))

(deftest user->personal-collection-name-test
  (testing "test that we can get the name of a user's personal collection as :site"
    (is (= "Lucky Pigeon's Personal Collection"
           (collection/user->personal-collection-name (mt/user->id :lucky) :site))))
  (testing "test that we can get the name of a user's personal collection as :user"
    (is (= "Lucky Pigeon's Personal Collection"
           (collection/user->personal-collection-name (mt/user->id :lucky) :user)))))

(deftest personal-collection-id-follows-recreated-collection-test
  (testing "hydrating `:personal_collection_id` right after a User's Personal Collection is deleted gives a new one"
    (binding [collection/*allow-deleting-personal-collections* true]
      (mt/with-temp [:model/User user]
        (let [old-id (:personal_collection_id (t2/hydrate user :personal_collection_id))]
          (t2/delete! :model/Collection :id old-id)
          (let [new-id (:personal_collection_id (t2/hydrate user :personal_collection_id))]
            (is (not= old-id new-id))
            (is (t2/exists? :model/Collection :id new-id :personal_owner_id (:id user)))))))))

(deftest user->personal-collection-skips-api-key-users-test
  (testing "API key users get no Personal Collection, whether given by id or by row, and others get theirs"
    (mt/with-temp [:model/User {api-key-user-id :id :as api-key-user} {:type :api-key}
                   :model/User {user-id :id}                          {}]
      (is (nil? (collection/user->personal-collection api-key-user-id)))
      (is (nil? (collection/user->personal-collection api-key-user)))
      (is (= user-id (:personal_owner_id (collection/user->personal-collection user-id))))))
  (testing "the `:type` of a given row decides without the query an id needs"
    (mt/with-temp [:model/User {user-id :id :as user} {}]
      (let [counted #(t2/with-call-count [call-count]
                       (is (some? (collection/user->personal-collection %)))
                       (call-count))]
        (counted user-id)
        (is (< (counted (assoc user :type :personal)) (counted user-id)))))))

(deftest user->personal-collection-names-test
  (is (= {(mt/user->id :rasta) "Rasta Toucan's Personal Collection"
          (mt/user->id :lucky) "Lucky Pigeon's Personal Collection"}
         (collection/user->personal-collection-names [(mt/user->id :lucky) (mt/user->id :rasta)] :site))))

(deftest ^:parallel trash-collection-name-is-localized-test
  (let [trash (collection/trash-collection)]
    (is (-> trash :name i18n/localized-string?)
        "Trash name must be a localized string")))

(deftest ^:parallel library-collection-names-localized-test
  (testing "maybe-localize-system-collection-name overrides names for system library collections"
    (testing "Library root gets canonical name regardless of DB value"
      (let [result (collection/maybe-localize-system-collection-name
                    {:name "Wrong Name" :type collection/library-collection-type
                     :entity_id @#'collection/library-entity-id})]
        (is (= "Library" (str (:name result))))))
    (testing "Data gets canonical name"
      (let [result (collection/maybe-localize-system-collection-name
                    {:name "Wrong Name" :type collection/library-data-collection-type
                     :entity_id @#'collection/library-data-entity-id})]
        (is (= "Data" (str (:name result))))))
    (testing "Metrics gets canonical name"
      (let [result (collection/maybe-localize-system-collection-name
                    {:name "Wrong Name" :type collection/library-metrics-collection-type
                     :entity_id @#'collection/library-metrics-entity-id})]
        (is (= "Metrics" (str (:name result)))))))
  (testing "User-created subcollections keep their custom names"
    (let [result (collection/maybe-localize-system-collection-name
                  {:name "My Custom Folder" :type collection/library-data-collection-type
                   :entity_id "some-random-entity-id"})]
      (is (= "My Custom Folder" (:name result))))))

(deftest personal-collection-with-ui-details-test
  (testing "With personal_owner"
    (is (= {:personal_owner_id (mt/user->id :lucky)
            :name              "Lucky Pigeon's Personal Collection"
            :slug              "lucky_pigeon_s_personal_collection"}
           (collection/personal-collection-with-ui-details {:personal_owner_id (mt/user->id :lucky)})))
    (testing "Without personal_owner"
      (is (= {:other             "value"
              :personal_owner_id nil}
             (collection/personal-collection-with-ui-details {:other "value" :personal_owner_id nil}))))))

(deftest personal-collections-with-ui-details-test
  (is (= [{:personal_owner_id (mt/user->id :lucky)
           :name              "Lucky Pigeon's Personal Collection"
           :slug              "lucky_pigeon_s_personal_collection"}
          {:personal_owner_id (mt/user->id :rasta)
           :name              "Rasta Toucan's Personal Collection"
           :slug              "rasta_toucan_s_personal_collection"}
          {:personal_owner_id nil
           :other             "No personal Id"}]
         (collection/personal-collections-with-ui-details [{:personal_owner_id (mt/user->id :lucky)}
                                                           {:personal_owner_id (mt/user->id :rasta)}
                                                           {:personal_owner_id nil :other "No personal Id"}]))))

(deftest ^:parallel create-collection-test
  (testing "test that we can create a new Collection with valid inputs"
    (mt/with-temp [:model/Collection collection {:name "My Favorite Cards"}]
      (is (partial= (merge
                     (mt/object-defaults :model/Collection)
                     {:name              "My Favorite Cards"
                      :slug              "my_favorite_cards"
                      :description       nil
                      :archived          false
                      :location          "/"
                      :personal_owner_id nil})
                    collection)))))

(deftest ^:parallel with-temp-defaults-test
  (testing "double-check that `with-temp-defaults` are working correctly for Collection"
    (mt/with-temp [:model/Collection collection]
      (is (some? collection)))))

(deftest ^:parallel duplicate-names-test
  (testing "test that duplicate names ARE allowed"
    (mt/with-temp [:model/Collection c1 {:name "My Favorite Cards"}
                   :model/Collection c2 {:name "My Favorite Cards"}]
      (is (some? c1))
      (is (some? c2))
      (testing "Duplicate names should result in duplicate slugs..."
        (testing "Collection 1"
          (is (= "my_favorite_cards"
                 (:slug c1))))
        (testing "Collection 2"
          (is (= "my_favorite_cards"
                 (:slug c2))))))))

(deftest ^:parallel duplicate-names-test-2
  (testing "things with different names that would cause the same slug SHOULD be allowed"
    (mt/with-temp [:model/Collection c1 {:name "My Favorite Cards"}
                   :model/Collection c2 {:name "my_favorite Cards"}]
      (is (some? c1))
      (is (some? c2))
      (is (= (:slug c1) (:slug c2))))))

(deftest entity-ids-test
  (testing "entity IDs are generated"
    (mt/with-temp [:model/Collection collection]
      (is (some? (:entity_id collection)))))
  (testing "entity IDs are unique"
    (mt/with-temp [:model/Collection c1 {:name "My Favorite Cards"}
                   :model/Collection c2 {:name "my_favorite Cards"}]
      (is (not= (:entity_id c1) (:entity_id c2))))))

(defn- archive-collection! [col]
  (collection/update-collections! [{:id (u/the-id col) :archived true}] nil))

(defn- unarchive-collection! [col]
  (collection/update-collections! [{:id (u/the-id col) :archived false}] nil))

(deftest archive-cards-test
  (testing "check that archiving a Collection archives its Cards as well"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card       card       {:collection_id (u/the-id collection)}]
      (archive-collection! collection)
      (is (true? (t2/select-one-fn :archived :model/Card :id (u/the-id card))))))
  (testing "check that unarchiving a Collection unarchives its Cards as well"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card       card       {:collection_id (u/the-id collection)}]
      (archive-collection! collection)
      (is (t2/select-one-fn :archived :model/Card :id (u/the-id card)))
      (unarchive-collection! (t2/select-one :model/Collection :id (u/the-id collection)))
      (is (false? (t2/select-one-fn :archived :model/Card :id (u/the-id card)))))))

(deftest archive-default-collection-deletes-actions-test
  (testing "archiving a Collection in the default namespace deletes the Actions of its models and their dashboard buttons"
    (mt/with-temp [:model/Collection    collection {}
                   :model/Card          model      {:type :model :collection_id (u/the-id collection)}
                   :model/Action        action     {:type :query :name "Rename" :model_id (u/the-id model)}
                   :model/Dashboard     dashboard  {}
                   :model/DashboardCard dashcard   {:dashboard_id (u/the-id dashboard) :action_id (u/the-id action)}]
      (archive-collection! collection)
      (is (not (t2/exists? :model/Action :id (u/the-id action))))
      (is (not (t2/exists? :model/DashboardCard :id (u/the-id dashcard)))))))

(deftest archive-data-actions-collection-archives-actions-test
  (testing "archiving a data actions Collection archives its Actions and keeps their dashboard buttons, and unarchiving
            restores only the Actions archived along with it"
    (mt/with-temp [:model/Collection    collection {:namespace "data-actions"}
                   :model/Action        action     {:type :query :name "Rename" :model_id nil
                                                    :collection_id (u/the-id collection)}
                   :model/Action        old-action {:type :query :name "Old" :model_id nil
                                                    :collection_id (u/the-id collection)
                                                    :archived true :archived_directly true}
                   :model/Dashboard     dashboard  {}
                   :model/DashboardCard dashcard   {:dashboard_id (u/the-id dashboard) :action_id (u/the-id action)}]
      (archive-collection! collection)
      (is (true? (t2/select-one-fn :archived :model/Action :id (u/the-id action))))
      (is (t2/exists? :model/DashboardCard :id (u/the-id dashcard)))
      (unarchive-collection! (t2/select-one :model/Collection :id (u/the-id collection)))
      (is (false? (t2/select-one-fn :archived :model/Action :id (u/the-id action))))
      (is (true? (t2/select-one-fn :archived :model/Action :id (u/the-id old-action)))))))

(deftest delete-collection-deletes-actions-test
  (testing "deleting a Collection deletes the Actions in it, including the ones without a model"
    (mt/with-temp [:model/Collection collection {:namespace "data-actions"}
                   :model/Action     action     {:type :query :name "No model" :model_id nil
                                                 :collection_id (u/the-id collection)}]
      (collection/delete-collections! [(u/the-id collection)])
      (is (not (t2/exists? :model/Action :id (u/the-id action)))))))

(deftest validate-name-test
  (testing "check that collections' names cannot be blank"
    (is (thrown?
         Exception
         (mt/with-temp [:model/Collection collection {:name ""}]
           collection))))
  (testing "check we can't change the name of a Collection to a blank string"
    (mt/with-temp [:model/Collection collection]
      (is (thrown?
           Exception
           (collection/update-collections! [{:id (u/the-id collection) :name ""}] nil))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Nested Collections Helper Fns & Macros                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn do-with-collection-hierarchy! [options a-fn]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection a (merge options {:name "A"})
                   :model/Collection b (merge options {:name "B", :location (collection/location-path a)})
                   :model/Collection c (merge options {:name "C", :location (collection/location-path a)})
                   :model/Collection d (merge options {:name "D", :location (collection/location-path a c)})
                   :model/Collection e (merge options {:name "E", :location (collection/location-path a c d)})
                   :model/Collection f (merge options {:name "F", :location (collection/location-path a c)})
                   :model/Collection g (merge options {:name "G", :location (collection/location-path a c f)})]
      (a-fn {:a a, :b b, :c c, :d d, :e e, :f f, :g g}))))

(defmacro with-collection-hierarchy!
  "Run `body` with a hierarchy of Collections that looks like:

        +-> B
        |
     A -+-> C -+-> D -> E
               |
               +-> F -> G

     Bind only the collections you need by using `:keys`:

     (with-collection-hierarchy [{:keys [a b c]}]
       ...)"
  {:style/indent 1}
  [[collections-binding options] & body]
  `(do-with-collection-hierarchy! ~options (fn [~collections-binding] ~@body)))

(defn- do-with-current-user-perms-for-collections*!
  [collections-or-ids collections-or-ids-to-discard body-fn]
  (if (seq collections-or-ids-to-discard)
    (mt/with-discarded-collections-perms-changes (first collections-or-ids-to-discard)
      (do-with-current-user-perms-for-collections*! collections-or-ids (next collections-or-ids-to-discard) body-fn))
    (let [read-paths (map perms/collection-read-path collections-or-ids)
          write-paths (map perms/collection-readwrite-path collections-or-ids)]
      (t2/delete! :model/Permissions :object [:in (concat read-paths write-paths)])
      (t2/insert! :model/Permissions (map (fn [c-or-id]
                                            {:group_id (u/the-id (perms/all-users-group))
                                             :object (perms/collection-read-path c-or-id)})
                                          collections-or-ids))
      (mt/with-test-user :rasta
        (body-fn)))))

(defn- do-with-current-user-perms-for-collections!
  [collections-or-ids body-fn]
  (do-with-current-user-perms-for-collections*! collections-or-ids collections-or-ids body-fn))

(defmacro ^:private with-current-user-perms-for-collections!
  "Run `body` with the current User permissions for `collections-or-ids`.

     (with-current-user-perms-for-collections [a b c]
       ...)"
  {:style/indent 1}
  [collections-or-ids & body]
  `(do-with-current-user-perms-for-collections! ~collections-or-ids (fn [] ~@body)))

(defn location-path-ids->names
  "Given a Collection location `path` replace all the IDs with the names of the Collections they represent. Done to make
  it possible to compare Collection location paths in tests without having to know the randomly-generated IDs."
  [path]
  ;; split the path into IDs and then fetch a map of ID -> Name for each ID
  (when (seq path)
    (let [ids      (collection/location-path->ids path)
          id->name (when (seq ids)
                     (t2/select-fn->fn :id :name :model/Collection :id [:in ids]))]
      ;; now loop through each ID and replace the ID part like (ex. /10/) with a name (ex. /A/)
      (loop [path path, [id & more] ids]
        (if-not id
          path
          (recur
           (str/replace path (re-pattern (str "/" id "/")) (str "/" (id->name id) "/"))
           more))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Nested Collections: Location Paths                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

;;
(deftest ^:parallel location-path-test
  (testing "Does our handy utility function for working with `location` paths work as expected?"
    (testing "valid input"
      (doseq [[args expected] {[1 2 3]                   "/1/2/3/"
                               nil                       "/"
                               [{:id 1}]                 "/1/"
                               [{:id 1} {:id 2} {:id 3}] "/1/2/3/"
                               [1 {:id 337}]             "/1/337/"}]
        (testing (pr-str (cons 'location-path args))
          (is (= expected
                 (apply collection/location-path args))))))
    (testing "invalid input"
      (doseq [args [["1"]
                    [nil]
                    [-1]
                    ;; shouldn't allow duplicates
                    [1 2 1]]]
        (testing (pr-str (cons 'location-path args))
          (is (thrown?
               Exception
               (apply collection/location-path args))))))))

(deftest ^:parallel location-path-ids-test
  (testing "valid input"
    (doseq [[path expected] {"/1/2/3/" [1 2 3]
                             "/"       []
                             "/1/"     [1]
                             "/1/337/" [1 337]}]
      (testing (pr-str (list 'location-path->ids path))
        (is (= expected
               (collection/location-path->ids path))))
      (testing (pr-str (list 'location-path->parent-id path))
        (is (= (last expected)
               (collection/location-path->parent-id path))))))
  (testing "invalid input"
    (doseq [path ["/a/"
                  nil
                  "/-1/"
                  "/1/2/1/"]]
      (testing (pr-str (list 'location-path->ids path))
        (is (thrown?
             Exception
             (collection/location-path->ids path))))
      (testing (pr-str (list 'location-path->parent-id path))
        (is (thrown?
             Exception
             (collection/location-path->parent-id path)))))))

(deftest ^:parallel children-location-test
  (testing "valid input"
    (doseq [[collection expected] {{:id 1000, :location "/1/2/3/"} "/1/2/3/1000/"
                                   {:id 1000, :location "/"}       "/1000/"
                                   {:id 1000, :location "/1/"}     "/1/1000/"
                                   {:id 1000, :location "/1/337/"} "/1/337/1000/"}]
      (testing (pr-str (list 'children-location collection))
        (is (= expected
               (collection/children-location collection))))))
  (testing "invalid input"
    (doseq [collection [{:id 1000, :location "/a/"}
                        {:id 1000, :location nil}
                        {:id 1000, :location "/-1/"}
                        {:id nil, :location "/1/"}
                        {:id "a", :location "/1/"}
                        {:id 1, :location "/1/2/"}]]
      (testing (pr-str (list 'children-location collection))
        (is (thrown?
             Exception
             (collection/children-location collection)))))))

(defn- visible-collection-ids
  "Every Collection ID the current user can see under `visibility-config`."
  ([] (visible-collection-ids {}))
  ([visibility-config]
   (let [user-info {:user-id api/*current-user-id*, :is-superuser? (boolean api/*is-superuser?*)
                    :is-data-analyst? (boolean api/*is-data-analyst?*)}
         options   (merge {:root-namespace nil} visibility-config)]
     (cond-> (t2/select-pks-set :model/Collection
                                {:where (perms/visible-collections-filter-clause (u/qualified-key (t2/table-name :model/Collection) :id) user-info options)})
       (seq (t2/query {:select [[[:inline 1] :one]]
                       :from   [[^:allow-subquery {:select [[[:case [:= [:inline 1] [:inline 0]] [:inline 1]] :collection_id]]} :row]]
                       :where  (perms/visible-collections-filter-clause :row.collection_id user-info options)}))
       (conj "root")))))

(deftest visible-collection-ids-test
  (with-collection-hierarchy! [{:keys [a b c d e f g]}]
    (let [->names (fn [id-set]
                    (let [root (when (contains? id-set "root") #{"root"})
                          others (when-let [non-root-ids (seq (disj id-set "root"))]
                                   (t2/select-fn-set :name :model/Collection :id [:in non-root-ids]))]
                      (set/union root others)))
          visible-names (fn []
                          (->names
                           (set/intersection (set (visible-collection-ids))
                                             (set (conj (map :id [a b c d e f g]) "root")))))]
      (testing "All permissions => all the collections!"
        (with-current-user-perms-for-collections! [a b c d e f g]
          (is (= #{"A" "B" "C" "D" "E" "F" "G"} (visible-names)))))
      (testing "Some permissions => some of the collections!"
        (with-current-user-perms-for-collections! [a b c]
          (is (= #{"A" "B" "C"}
                 (visible-names)))))
      (testing "Some other permissions => some other collections"
        (with-current-user-perms-for-collections! [d e f]
          (is (= #{"D" "E" "F"}
                 (visible-names)))))
      (testing "If the current user is an admin, it should return *all* collections"
        (mt/with-test-user :crowberto
          (is (= #{"A" "B" "C" "D" "E" "F" "G" "root"}
                 (visible-names))))))))

(deftest permissions-set->visible-collection-ids-test-with-config
  (mt/with-temp [:model/Collection {c1 :id} {:archived false :archive_operation_id nil}
                 :model/Collection {c2 :id} {:archived true :archive_operation_id "1234"}
                 :model/Collection {c3 :id} {:archived true :archive_operation_id "1234"}
                 :model/Collection {c4 :id} {:archived true :archive_operation_id "5678"}]
    (letfn [(visible-collection-ids [config]
              (into #{}
                    (keep {c1 'c1, c2 'c2, c3 'c3, c4 'c4, (collection/trash-collection-id) 'trash, "root" 'root})
                    (#'visible-collection-ids config)))]
      (with-current-user-perms-for-collections! [c1 c2 c3 c4]
        (testing "Archived"
          (testing "Default"
            (is (= '#{root c1}
                   (visible-collection-ids {}))))
          (testing "Only"
            (is (= '#{c2 c3 c4} (visible-collection-ids {:include-archived-items :only}))))
          (testing "Exclude"
            (is (= '#{root c1} (visible-collection-ids {:include-archived-items :exclude}))))
          (testing "All"
            (is (= '#{c1 c2 c3 c4 root}
                   (visible-collection-ids {:include-archived-items :all})))))
        (testing "Include trash?"
          (testing "true"
            (is (= '#{c1 root trash}
                   (visible-collection-ids {:include-trash-collection? true}))))
          (testing "false"
            (is (= '#{c1 root}
                   (visible-collection-ids {:include-trash-collection? false})
                   ;; default
                   (visible-collection-ids {})))))
        (testing "archive operation id"
          (testing "can filter down to a particular archive operation id"
            (is (= '#{c2 c3}
                   (visible-collection-ids {:archive-operation-id "1234"
                                            :include-archived-items :all})))
            (is (= '#{c4}
                   (visible-collection-ids {:archive-operation-id "5678"
                                            :include-archived-items :all}))))
          (testing "can get the trash in the same call"
            (is (= '#{c2 c3 trash}
                   (visible-collection-ids {:archive-operation-id "1234"
                                            :include-archived-items :all
                                            :include-trash-collection? true})))))))))

(deftest visible-collection-ids-root-namespace-test
  (mt/with-temp [:model/Collection {default-id :id} {}
                 :model/Collection {data-actions-id :id} {:namespace "data-actions"}]
    (letfn [(visible-collection-ids* [config]
              (into #{}
                    (keep {default-id 'default, data-actions-id 'data-actions, "root" 'root})
                    (visible-collection-ids (merge {:permission-level :read} config))))]
      (with-current-user-perms-for-collections! [default-id data-actions-id]
        (mt/with-non-admin-groups-no-root-collection-for-namespace-perms :data-actions
          (testing "the default root needs the default root's permission"
            (is (= '#{root default data-actions} (visible-collection-ids* {}))))
          (testing "another namespace's root needs that root's permission"
            (is (= '#{default data-actions} (visible-collection-ids* {:root-namespace :data-actions}))))
          (mt/with-non-admin-groups-no-root-collection-perms
            (mt/with-all-users-permission "/collection/namespace/data-actions/root/read/"
              (is (= '#{root default data-actions} (visible-collection-ids* {:root-namespace :data-actions})))
              (is (= '#{default data-actions} (visible-collection-ids* {}))))))))))

(deftest effective-location-path-test
  (mt/with-dynamic-fn-redefs [audit/is-collection-id-audit? (constantly false)]
    (testing "valid input"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {a :id} {}
                       :model/Collection {b :id} {:location (format "/%d/" a)}
                       :model/Collection {c :id} {:location (format "/%d/%d/" a b)}]
          (let [path (format "/%d/%d/%d/" a b c)]
            (doseq [[visible-ids expected] {[a b]   (format "/%d/%d/" a b)
                                            [a c]   (format "/%d/%d/" a c)
                                            []      "/"
                                            [a b c] path}]
              (testing (format "path '%s' with visible ids '%s'" path (pr-str visible-ids))
                (t2/delete! :model/Permissions :collection_id [:in [a b c]])
                (with-current-user-perms-for-collections! visible-ids
                  (is (= expected
                         (:effective_location (t2/hydrate {:location path} :effective_location)))))))))))
    (testing "invalid input"
      (doseq [path [nil [10 20]]]
        (testing (format "path '%s'" path)
          (is (thrown?
               Exception
               (:effective_location (t2/hydrate {:location path} :effective_location)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                Nested Collections: CRUD Constraints & Behavior                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmacro ^:private with-collection-in-location [[collection-binding location] & body]
  `(let [name# (mt/random-name)]
     (try
       (let [~collection-binding (first (collection/create-collections! [{:name name#, :location ~location}]))]
         ~@body)
       (finally
         (t2/delete! :model/Collection :name name#)))))

(defn- nonexistent-collection-id []
  (inc (or (:max (t2/select-one [:model/Collection [[:max :id] :max]]))
           0)))

(deftest crud-validate-path-test
  (testing "Make sure we can't INSERT a Collection with an invalid location"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid input"
         (with-collection-in-location [_ "/a/"] nil))))
  (testing "We should be able to INSERT a Collection with a *valid* location"
    (mt/with-temp [:model/Collection parent]
      (with-collection-in-location [collection (collection/location-path parent)]
        (is (= (collection/location-path parent)
               (:location collection))))))
  (testing "Make sure we can't UPDATE a Collection to give it an invalid location"
    (mt/with-temp [:model/Collection collection]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid input"
           (collection/update-collections! [{:id (u/the-id collection) :location "/a/"}] nil)))))
  (testing "We should be able to UPDATE a Collection and give it a new, *valid* location"
    (mt/with-temp [:model/Collection collection-1 {}
                   :model/Collection collection-2 {}]
      (collection/update-collections! [{:id (u/the-id collection-1) :location (collection/location-path collection-2)}] nil)
      (is (= (collection/location-path collection-2) (t2/select-one-fn :location :model/Collection :id (u/the-id collection-1)))))))

(deftest crud-validate-ancestors-test
  (testing "Make sure we can't INSERT a Collection with an non-existent ancestors"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Invalid Collection location: some or all ancestors do not exist"
         (with-collection-in-location [_ (collection/location-path (nonexistent-collection-id))] nil))))
  (testing "Make sure we can't UPDATE a Collection to give it a non-existent ancestors"
    (mt/with-temp [:model/Collection collection]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Invalid Collection location: some or all ancestors do not exist"
           (collection/update-collections! [{:id (u/the-id collection) :location (collection/location-path (nonexistent-collection-id))}] nil))))))

(deftest delete-descendant-collections-test
  (testing "When we delete a Collection do its descendants get deleted as well?"
    ;;    +-> B
    ;;    |
    ;; x -+-> C -+-> D -> E     ===>     x
    ;;           |
    ;;           +-> F -> G
    (with-collection-hierarchy! [{:keys [a b c d e f g]}]
      (collection/delete-collections! [(u/the-id a)])
      (is (= 0
             (t2/count :model/Collection :id [:in (map u/the-id [a b c d e f g])])))))
  (testing "parents & siblings should be untouched"
    ;; ...put
    ;;
    ;;    +-> B                             +-> B
    ;;    |                                 |
    ;; A -+-> x -+-> D -> E     ===>     A -+
    ;;           |
    ;;           +-> F -> G
    (with-collection-hierarchy! [{:keys [a b c d e f g]}]
      (collection/delete-collections! [(u/the-id c)])
      (is (= 2
             (t2/count :model/Collection :id [:in (map u/the-id [a b c d e f g])]))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                              Nested Collections: Ancestors & Effective Ancestors                               |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; ---------------------------------------------- Effective Ancestors -----------------------------------------------

(defn- effective-ancestors [collection]
  (map :name (:effective_ancestors (t2/hydrate collection :effective_ancestors))))

(deftest effective-ancestors-test
  (with-collection-hierarchy! [{:keys [a c d]}]
    (testing "For D: if we don't have permissions for C, we should only see A"
      (with-current-user-perms-for-collections! [a d]
        (is (= ["A"]
               (effective-ancestors d)))))
    (testing "For D: if we don't have permissions for A, we should only see C"
      (with-current-user-perms-for-collections! [c d]
        (is (= ["C"]
               (effective-ancestors d)))))
    (testing "For D: if we have perms for all ancestors we should see them all"
      (with-current-user-perms-for-collections! [a c d]
        (is (= ["A" "C"]
               (effective-ancestors d)))))
    (testing "For D: if we have permissions for no ancestors, we should see nothing"
      (with-current-user-perms-for-collections! [d]
        (is (= []
               (effective-ancestors d)))))))

(deftest effective-ancestors-root-collection-test
  ;; happens if we do, e.g. `(t2/hydrate a-card-in-the-root-collection [:collection :effective_ancestors])`
  (mt/with-test-user :rasta
    (testing "`nil` and the root collection should get `[]` as their effective_ancestors"
      (is (= [[] []]
             (map :effective_ancestors (t2/hydrate [nil collection/root-collection] :effective_ancestors)))))))

(deftest effective-ancestors-batch-matches-single-test
  (testing "hydrating a mix of collections together gives each one the ancestors it gets alone"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection a  {:name "A"}
                     :model/Collection b  {:name "B" :location (collection/location-path a)}
                     :model/Collection c  {:name "C" :location (collection/location-path a b)}
                     :model/Collection d  {:name "D" :location (collection/location-path a b c)}
                     :model/Collection sa {:name "SA" :namespace "snippets"}
                     :model/Collection sb {:name "SB" :namespace "snippets" :location (collection/location-path sa)}
                     :model/Collection sc {:name "SC" :namespace "snippets" :location (collection/location-path sa sb)}]
        (perms/grant-collection-read-permissions! (perms/all-users-group) a)
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) c)
        (perms/grant-collection-read-permissions! (perms/all-users-group) sb)
        (let [collections [d c b a sc sb nil collection/root-collection]
              ancestors   (fn [hydrated]
                            (for [collection hydrated]
                              (for [ancestor (:effective_ancestors collection)]
                                [(:name ancestor) (:can_write ancestor) (mi/can-read? ancestor)])))]
          (doseq [user [:rasta :crowberto]]
            (testing user
              (mt/with-test-user user
                (is (= (ancestors (map #(when % (t2/hydrate % :effective_ancestors)) collections))
                       (ancestors (t2/hydrate collections :effective_ancestors))))))))
        (testing "a non-superuser sees only the ancestors it can read, each with its own write access"
          (mt/with-test-user :rasta
            (is (= [["A" false] ["C" true]]
                   (map (juxt :name :can_write) (:effective_ancestors (t2/hydrate d :effective_ancestors)))))))))))

(deftest effective-ancestors-statement-count-test
  (testing "hydrating ancestors costs as many statements for 10 collections as for 40, each in its own parent"
    (mt/with-non-admin-groups-no-root-collection-perms
      (doseq [collection-namespace [nil "snippets"]
              user                 [:crowberto :rasta]]
        (testing [collection-namespace user]
          (let [statements (fn [n]
                             (mt/with-model-cleanup [:model/Collection]
                               (let [parent-ids (t2/insert-returning-pks! :model/Collection
                                                                          (for [i (range n)]
                                                                            {:name      (str "Parent " i)
                                                                             :namespace collection-namespace}))
                                     child-ids  (t2/insert-returning-pks! :model/Collection
                                                                          (for [[i parent-id] (map-indexed vector parent-ids)]
                                                                            {:name      (str "Child " i)
                                                                             :namespace collection-namespace
                                                                             :location  (collection/location-path parent-id)}))
                                     hydrate!   #(mt/with-test-user user
                                                   (doall (t2/hydrate (t2/select :model/Collection :id [:in child-ids])
                                                                      :effective_ancestors)))]
                                 (doseq [parent-id (take-nth 2 parent-ids)]
                                   (perms/grant-collection-read-permissions! (perms/all-users-group) parent-id))
                                 (hydrate!)
                                 (t2/with-call-count [call-count]
                                   (hydrate!)
                                   (call-count)))))]
            (is (= (statements 10) (statements 40)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                              Nested Collections: Descendants & Effective Children                              |
;;; +----------------------------------------------------------------------------------------------------------------+

;;; -------------------------------------------------- Descendants ---------------------------------------------------

(defn- format-collections
  "Put the results of `collection/descendants` (etc.) in a nice format that makes it easy to write our tests."
  [collections]
  (set (for [collection collections]
         (-> (into {} collection)
             (update :id integer?)
             (update :location location-path-ids->names)
             (update :children (comp set format-collections))))))

(defn- descendants [collection]
  (-> (#'collection/descendants collection)
      format-collections))

(deftest descendants-test
  (with-collection-hierarchy! [{:keys [a b c d]}]
    (testing "make sure we can fetch the descendants of a Collection in the hierarchy we'd expect"
      (is (= #{{:name "B", :id true, :location "/A/", :children #{}, :description nil}
               {:name        "C"
                :id          true
                :description nil
                :location    "/A/"
                :children    #{{:name        "D"
                                :id          true
                                :description nil
                                :location    "/A/C/"
                                :children    #{{:name "E", :id true, :description nil, :location "/A/C/D/", :children #{}}}}
                               {:name        "F"
                                :id          true
                                :description nil
                                :location    "/A/C/"
                                :children    #{{:name "G", :id true, :description nil, :location "/A/C/F/", :children #{}}}}}}}
             (descendants a))))
    (testing "try for one of the children, make sure we get just that subtree"
      (is (= #{}
             (descendants b))))
    (testing "try for the other child, we should get just that subtree!"
      (is (= #{{:name        "D"
                :id          true
                :description nil
                :location    "/A/C/"
                :children    #{{:name "E", :id true, :description nil, :location "/A/C/D/", :children #{}}}}
               {:name        "F"
                :id          true
                :description nil
                :location    "/A/C/"
                :children    #{{:name "G", :id true, :description nil, :location "/A/C/F/", :children #{}}}}}
             (descendants c))))
    (testing "try for a grandchild"
      (is (= #{{:name "E", :id true, :description nil, :location "/A/C/D/", :children #{}}}
             (descendants d))))))

(deftest root-collection-descendants-test
  (testing "For the *Root* Collection, can we get top-level Collections?"
    (with-collection-hierarchy! [_]
      (is (contains? (descendants collection/root-collection)
                     {:name        "A"
                      :id          true
                      :description nil
                      :location    "/"
                      :children    #{{:name        "C"
                                      :id          true
                                      :description nil
                                      :location    "/A/"
                                      :children    #{{:name        "D"
                                                      :id          true
                                                      :description nil
                                                      :location    "/A/C/"
                                                      :children    #{{:name        "E"
                                                                      :id          true
                                                                      :description nil
                                                                      :location    "/A/C/D/"
                                                                      :children    #{}}}}
                                                     {:name        "F"
                                                      :id          true
                                                      :description nil
                                                      :location    "/A/C/"
                                                      :children    #{{:name        "G"
                                                                      :id          true
                                                                      :description nil
                                                                      :location    "/A/C/F/"
                                                                      :children    #{}}}}}}
                                     {:name        "B"
                                      :id          true
                                      :description nil
                                      :location    "/A/"
                                      :children    #{}}}})))))

(deftest descendant-ids-test
  (testing "double-check that descendant-ids is working right too"
    (mt/with-temp [:model/Collection a {}
                   :model/Collection b {:location (collection/children-location a)}
                   :model/Collection c {:location (collection/children-location b)}]
      (is (= #{(u/the-id b) (u/the-id c)}
             (#'collection/descendant-ids a))))))

;;; ----------------------------------------------- Effective Children -----------------------------------------------

(deftest effective-children-test
  (with-collection-hierarchy! [{:keys [a b c d e f g]}]
    (let [effective-children (fn [collection]
                               (->> (collection/effective-children collection)
                                    (filter #(contains? (set (map :id [a b c d e f g])) (:id %)))
                                    (map :name)
                                    set))]
      (testing "If we *have* perms for everything we should just see B and C."
        (with-current-user-perms-for-collections! [a b c d e f g]
          (is (= #{"B" "C"}
                 (effective-children a)))))
      (testing "make sure that `effective-children` isn't returning children or location of children! Those should get discarded."
        (with-current-user-perms-for-collections! [a b c d e f g]
          (is (= #{:name :id :description :type}
                 (set (keys (first (collection/effective-children a))))))))
      (testing "If we don't have permissions for C, C's children (D and F) should be moved up one level"
        ;;
        ;;    +-> B                             +-> B
        ;;    |                                 |
        ;; A -+-> x -+-> D -> E     ===>     A -+-> D -> E
        ;;           |                          |
        ;;           +-> F -> G                 +-> F -> G
        (with-current-user-perms-for-collections! [a b d e f g]
          (is (= #{"B" "D" "F"}
                 (effective-children a)))))
      (testing "If we also remove D, its child (F) should get moved up, for a total of 2 levels."
        ;;
        ;;    +-> B                             +-> B
        ;;    |                                 |
        ;; A -+-> x -+-> x -> E     ===>     A -+-> E
        ;;           |                          |
        ;;           +-> F -> G                 +-> F -> G
        (with-current-user-perms-for-collections! [a b e f g]
          (is (= #{"B" "E" "F"}
                 (effective-children a)))))
      (testing "If we remove C and both its children, both grandchildren should get get moved up"
        ;;
        ;;    +-> B                             +-> B
        ;;    |                                 |
        ;; A -+-> x -+-> x -> E     ===>     A -+-> E
        ;;           |                          |
        ;;           +-> x -> G                 +-> G
        (with-current-user-perms-for-collections! [a b e g]
          (is (= #{"B" "E" "G"}
                 (effective-children a)))))
      (testing "Now try with one of the Children. `effective-children` for C should be D & F"
        ;;
        ;; C -+-> D -> E              C -+-> D -> E
        ;;    |              ===>        |
        ;;    +-> F -> G                 +-> F -> G
        (with-current-user-perms-for-collections! [b c d e f g]
          (is (= #{"D" "F"}
                 (effective-children c)))))
      (testing "If we remove perms for D & F their respective children should get moved up"
        ;;
        ;; C -+-> x -> E              C -+-> E
        ;;    |              ===>        |
        ;;    +-> x -> G                 +-> G
        (with-current-user-perms-for-collections! [b c e g]
          (is (= #{"E" "G"}
                 (effective-children c)))))
      (testing "For the Root Collection: can we fetch its effective children?"
        (with-current-user-perms-for-collections! [a b c d e f g]
          (is (= #{"A"}
                 (effective-children collection/root-collection)))))
      (testing "For the Root Collection: if we don't have perms for A, we should get B and C as effective children"
        (with-current-user-perms-for-collections! [b c d e f g]
          (is (= #{"B" "C"}
                 (effective-children collection/root-collection)))))
      (testing "For the Root Collection: if we remove A and C we should get B, D and F"
        (is (= #{"B" "D" "F"}
               (with-current-user-perms-for-collections! [b d e f g]
                 (effective-children collection/root-collection))))))))

(deftest effective-children-skip-descendants-of-visible-collection-below-hidden-one-test
  (testing "Collection below hidden one is effective child only of its nearest visible ancestor (#50598)"
    (with-collection-hierarchy! [{:keys [a b c d e f g]}]
      (let [effective-children (fn [collection]
                                 (->> (collection/effective-children collection)
                                      (filter #(contains? (set (map :id [a b c d e f g])) (:id %)))
                                      (map :name)
                                      set))]
        (with-current-user-perms-for-collections! [a c g]
          (is (= #{"C"}
                 (effective-children a)))
          (is (= #{"G"}
                 (effective-children c)))
          (is (= #{"A"}
                 (effective-children collection/root-collection))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                Nested Collections: Perms for Moving & Archiving                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; The tests in this section continue to use the Collection hierarchy above. The hierarchy doesn't get modified here,
;; so it's the same in each test:
;;
;;    +-> B
;;    |
;; A -+-> C -+-> D -> E
;;           |
;;           +-> F -> G

(defn perms-path-ids->names
  "Given a set of permissions and `collections` (the map returned by the `with-collection-hierarchy` macro above, or a
  sequential collection), replace the numeric IDs in the permissions paths with corresponding Collection names, making
  our tests easier to read."
  [collections perms-set]
  ;; first build a function that will replace any instances of numeric IDs with their respective names
  ;; e.g. /123/ would become something like /A/
  ;; Do this by composing together a series of functions that will handle one string replacement for each ID + name
  ;; pair
  (let [replace-ids-with-names (reduce comp identity (for [{:keys [id name]} (if (sequential? collections)
                                                                               collections
                                                                               (vals collections))]
                                                       #(str/replace % (re-pattern (format "/%d/" id)) (str "/" name "/"))))]
    (set (for [perms-path perms-set]
           (replace-ids-with-names perms-path)))))

(defn- collection-ids->names
  "The names of the Collections of `collections`, a map of test Collections, with `collection-ids`."
  [collections collection-ids]
  (let [id->name (into {} (map (juxt :id :name)) (vals collections))]
    (into #{} (map id->name) collection-ids)))

;;; ---------------------------------------------- Perms for Archiving -----------------------------------------------

(deftest perms-for-archiving-test
  (with-collection-hierarchy! [{:keys [a b c d], :as collections}]
    (testing "To Archive A, you should need *write* perms for A and all of its descendants, but NOT the Root Collection"
      (is (= #{"A"
               "B"
               "C"
               "D"
               "E"
               "F"
               "G"}
             (collection-ids->names collections (collection/collection-ids-for-archiving a)))))
    (testing (str "Now let's move down a level. To archive B, you should need permissions for B only, since B doesn't "
                  "have any descendants and we don't need parent permissions")
      (is (= #{"B"}
             (collection-ids->names collections (collection/collection-ids-for-archiving b)))))
    (testing "but for C, you should need perms for C and D, E, F, and G (descendants) but NOT A (parent)"
      (is (= #{"C"
               "D"
               "E"
               "F"
               "G"}
             (collection-ids->names collections (collection/collection-ids-for-archiving c)))))
    (testing "For D you should need D and E (descendant) but NOT C (parent)"
      (is (= #{"D"
               "E"}
             (collection-ids->names collections (collection/collection-ids-for-archiving d)))))))

(deftest perms-for-archiving-exceptions-test
  (testing "If you try to calculate permissions to archive the Root Collection, throw an Exception!"
    (is (thrown-with-msg?
         Exception
         #"You cannot operate on the Root Collection."
         (collection/collection-ids-for-archiving collection/root-collection))))
  (testing "Let's make sure we get an Exception when we try to archive the Custom Reports Collection"
    (mt/with-temp [:model/Collection cr-collection {}]
      (mt/with-dynamic-fn-redefs [audit/audit-collection-ids (constantly {:custom-reports-collection-id (:id cr-collection)})]
        (is (thrown-with-msg?
             Exception
             #"You cannot operate on the Custom Reports Collection."
             (collection/collection-ids-for-archiving cr-collection))))))
  (testing "Let's make sure we get an Exception when we try to archive a Personal Collection"
    (is (thrown-with-msg?
         Exception
         #"You cannot operate on a Personal Collection."
         (collection/collection-ids-for-archiving (collection/user->personal-collection (mt/fetch-user :lucky))))))
  (testing "invalid input"
    (doseq [input [nil {} 1]]
      (testing (format "input = %s" (pr-str input))
        (is (thrown?
             Exception
             (collection/collection-ids-for-archiving input)))))))

(deftest perms-for-archiving-excludes-archived-descendants-test
  (testing "Archived descendants should be excluded from permission requirements"
    (with-collection-hierarchy! [{:keys [a], :as collections}]
      ;; Archive C and all its descendants (D, E, F, G)
      (t2/update! :model/Collection {:id [:in (map u/the-id [(:c collections) (:d collections) (:e collections)
                                                             (:f collections) (:g collections)])]}
                  {:archived true})
      ;; Now archiving A should only require perms for A and B (not C, D, E, F, G which are archived)
      (is (= #{"A"
               "B"}
             (collection-ids->names collections (collection/collection-ids-for-archiving a)))))))

;;; ------------------------------------------------ Perms for Moving ------------------------------------------------

;; `*` marks the things that require permissions in charts below!

(deftest perms-for-moving-test
  (with-collection-hierarchy! [{:keys [b c], :as collections}]
    (testing "If we want to move B into C, we should need perms for B and C, but NOT for A."
      ;; B because it is being moved; C because we are moving something into it
      ;; We do NOT need permissions for A because we are just moving something out of it
      ;;
      ;;    +-> B                              +-> B*
      ;;    |                                  |
      ;; A -+-> C -+-> D -> E  ===>  A -> C* -+-> D -> E
      ;;           |                           |
      ;;           +-> F -> G                  +-> F -> G

      (is (= #{"B"
               "C"}
             (collection-ids->names collections (collection/collection-ids-for-moving b c)))))
    (testing "Ok, now let's try moving something with descendants."
      ;; If we move C into B, we need perms for C and all its
      ;; descendants, and B, since it's the new parent
      ;; We do NOT need permissions for A, the old parent
      ;;
      ;;    +-> B
      ;;    |
      ;; A -+-> C -+-> D -> E  ===>  A -> B* -> C* -+-> D* -> E*
      ;;           |                                 |
      ;;           +-> F -> G                        +-> F* -> G*
      (is (= #{"B"
               "C"
               "D"
               "E"
               "F"
               "G"}
             (collection-ids->names collections (collection/collection-ids-for-moving c b)))))
    (testing "Ok, now how about moving B into the Root Collection?"
      ;;    +-> B                    B*
      ;;    |
      ;; A -+-> C -+-> D -> E  ===>  A -> C -+-> D -> E
      ;;           |                          |
      ;;           +-> F -> G                 +-> F -> G
      (is (= #{"B"}
             (collection-ids->names collections (collection/collection-ids-for-moving b collection/root-collection)))))
    (testing "How about moving C into the Root Collection?"
      ;;    +-> B                    A -> B
      ;;    |
      ;; A -+-> C -+-> D -> E  ===>  C* -+-> D* -> E*
      ;;           |                     |
      ;;           +-> F -> G            +-> F* -> G*
      (is (= #{"C"
               "D"
               "E"
               "F"
               "G"}
             (collection-ids->names collections (collection/collection-ids-for-moving c collection/root-collection)))))))

(deftest perms-for-moving-exceptions-test
  (with-collection-hierarchy! [{:keys [a], :as _collections}]
    (testing "If you try to calculate permissions to move or archive the Root Collection, throw an Exception!"
      (is (thrown?
           Exception
           (collection/collection-ids-for-moving collection/root-collection a)))))
  (testing "invalid input"
    (doseq [[collection new-parent] [[{:location "/"} nil]
                                     [{:location "/"} {}]
                                     [{:location "/"} 1]
                                     [nil {:location "/"}]
                                     [{}  {:location "/"}]
                                     [1   {:location "/"}]]]
      (testing (pr-str (list 'collection-ids-for-moving collection new-parent))
        (is (thrown?
             Exception
             (collection/collection-ids-for-moving collection new-parent)))))))

(deftest perms-for-moving-excludes-archived-descendants-test
  (testing "Archived descendants should be excluded from permission requirements"
    (with-collection-hierarchy! [{:keys [a b], :as collections}]
      ;; Archive C and all its descendants (D, E, F, G)
      (t2/update! :model/Collection {:id [:in (map u/the-id [(:c collections) (:d collections) (:e collections)
                                                             (:f collections) (:g collections)])]}
                  {:archived true})
      ;; Create a destination collection outside the hierarchy
      (mt/with-temp [:model/Collection destination {:name "Destination"}]
        ;; Now moving A to destination should only require perms for A, B (non-archived descendant), and destination
        ;; Not C, D, E, F, G which are archived
        (is (= #{(u/the-id a) (u/the-id b) (u/the-id destination)}
               (collection/collection-ids-for-moving a destination)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Nested Collections: Moving Collections                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- combine
  "Recursive `merge-with` that works on nested maps."
  [& maps]
  (->>
   ;; recursively call `combine` to merge this map and its nested maps
   (apply merge-with combine maps)
   ;; now sort the map by its keys and put it back in as an array map to keep the order. Nice!
   (sort-by first)
   (into (array-map))))

(defn- collection-locations
  "Print out an amazingly useful map that charts the hierarchy of `collections`."
  [collections & additional-conditions]
  (apply
   merge-with combine
   (for [collection (-> (apply t2/select :model/Collection, :id [:in (map u/the-id collections)], additional-conditions)
                        format-collections)]
     (assoc-in {} (concat (filter seq (str/split (:location collection) #"/"))
                          [(:name collection)])
               {}))))

(deftest move-nested-collections-test
  (testing "Make sure the util functions above actually work correctly"
    ;;
    ;;    +-> B
    ;;    |
    ;; A -+-> C -+-> D -> E
    ;;           |
    ;;           +-> F -> G
    (with-collection-hierarchy! [collections]
      (is (= {"A" {"B" {}
                   "C" {"D" {"E" {}}
                        "F" {"G" {}}}}}
             (collection-locations (vals collections)))))))

(deftest move-nested-collections-test-2
  (testing "Test that we can move a Collection"
    ;;
    ;;    +-> B                        +-> B ---> E
    ;;    |                            |
    ;; A -+-> C -+-> D -> E   ===>  A -+-> C -+-> D
    ;;           |                            |
    ;;           +-> F -> G                   +-> F -> G
    (with-collection-hierarchy! [{:keys [b e], :as collections}]
      (collection/update-collections! [{:id (u/the-id e) :location (collection/children-location b)}] nil)
      (is (= {"A" {"B" {"E" {}}
                   "C" {"D" {}
                        "F" {"G" {}}}}}
             (collection-locations (vals collections)))))))

(deftest move-nested-collections-test-3
  (testing "Test that we can move a Collection and its descendants get moved as well"
    ;;
    ;;    +-> B                       +-> B ---> D -> E
    ;;    |                           |
    ;; A -+-> C -+-> D -> E  ===>  A -+-> C -+
    ;;           |                           |
    ;;           +-> F -> G                  +-> F -> G
    (with-collection-hierarchy! [{:keys [b d], :as collections}]
      (collection/update-collections! [{:id (u/the-id d) :location (collection/children-location b)}] nil)
      (is (= {"A" {"B" {"D" {"E" {}}}
                   "C" {"F" {"G" {}}}}}
             (collection-locations (vals collections)))))))

(deftest move-nested-collections-test-4
  (testing "Test that we can move a Collection into the Root Collection"
    ;;
    ;;    +-> B                        +-> B
    ;;    |                            |
    ;; A -+-> C -+-> D -> E   ===>  A -+-> C -> D -> E
    ;;           |
    ;;           +-> F -> G         F -> G
    (with-collection-hierarchy! [{:keys [f], :as collections}]
      (collection/update-collections! [{:id (u/the-id f) :location (collection/children-location collection/root-collection)}] nil)
      (is (= {"A" {"B" {}
                   "C" {"D" {"E" {}}}}
              "F" {"G" {}}}
             (collection-locations (vals collections)))))))

(deftest move-nested-collections-test-5
  (testing "Test that we can move a Collection out of the Root Collection"
    ;;
    ;;    +-> B                               +-> B
    ;;    |                                   |
    ;; A -+-> C -+-> D -> E   ===>  F -+-> A -+-> C -+-> D -> E
    ;;           |                     |
    ;;           +-> F -> G            +-> G
    (with-collection-hierarchy! [{:keys [a f], :as collections}]
      (collection/update-collections! [{:id (u/the-id f) :location (collection/children-location collection/root-collection)}] nil)
      (collection/update-collections! [{:id (u/the-id a) :location (collection/children-location (t2/select-one :model/Collection :id (u/the-id f)))}] nil)
      (is (= {"F" {"A" {"B" {}
                        "C" {"D" {"E" {}}}}
                   "G" {}}}
             (collection-locations (vals collections)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                   Nested Collections: Archiving/Unarchiving                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest nested-collections-archiving-test
  (testing "Make sure the 'additional-conditions' for collection-locations is working normally"
    (with-collection-hierarchy! [collections]
      (is (= {"A" {"B" {}
                   "C" {"D" {"E" {}}
                        "F" {"G" {}}}}}
             (collection-locations (vals collections) :archived false)))))
  (testing "Test that we can archive a Collection with no descendants!"
    ;;    +-> B                        +-> B
    ;;    |                            |
    ;; A -+-> C -+-> D -> E   ===>  A -+-> C -+-> D
    ;;           |                            |
    ;;           +-> F -> G                   +-> F -> G
    (with-collection-hierarchy! [{:keys [e], :as collections}]
      (collection/update-collections! [{:id (u/the-id e) :archived true}] nil)
      (is (= {"A" {"B" {}
                   "C" {"D" {}
                        "F" {"G" {}}}}}
             (collection-locations (vals collections) :archived false)))))
  (testing "Test that we can archive a Collection *with* descendants"
    ;;    +-> B                        +-> B
    ;;    |                            |
    ;; A -+-> C -+-> D -> E   ===>  A -+
    ;;           |
    ;;           +-> F -> G
    (with-collection-hierarchy! [{:keys [c], :as collections}]
      (archive-collection! c)
      (is (= {"A" {"B" {}}}
             (collection-locations (vals collections) :archived false))))))

(deftest nested-collection-unarchiving-test
  (testing "Test that we can unarchive a Collection with no descendants"
    ;;    +-> B                        +-> B
    ;;    |                            |
    ;; A -+-> C -+-> D        ===>  A -+-> C -+-> D -> E
    ;;           |                            |
    ;;           +-> F -> G                   +-> F -> G
    (with-collection-hierarchy! [{:keys [e], :as collections}]
      (archive-collection! e)
      (unarchive-collection! (t2/select-one :model/Collection :id (u/the-id e)))
      (is (= {"A" {"B" {}
                   "C" {"D" {"E" {}}
                        "F" {"G" {}}}}}
             (collection-locations (vals collections) :archived false)))))
  (testing "Test that we can unarchive a Collection *with* descendants"
    ;;    +-> B                        +-> B
    ;;    |                            |
    ;; A -+                   ===>  A -+-> C -+-> D -> E
    ;;                                        |
    ;;                                        +-> F -> G
    (with-collection-hierarchy! [{:keys [c], :as collections}]
      (archive-collection! c)
      (unarchive-collection! (t2/select-one :model/Collection :id (u/the-id c)))
      (is (= {"A" {"B" {}
                   "C" {"D" {"E" {}}
                        "F" {"G" {}}}}}
             (collection-locations (vals collections) :archived false))))))

(deftest archiving-collection-with-descendant-of-lower-id-than-parent-test
  (testing "a descendant moved under a Collection created after it is archived as part of the archive, not on its own"
    (mt/with-temp [:model/Collection {root-id :id}  {:location "/"}
                   :model/Collection {inner-id :id} {:location (str "/" root-id "/")}
                   :model/Collection {outer-id :id} {:location (str "/" root-id "/")}]
      (collection/update-collections! [{:id inner-id :location (str "/" root-id "/" outer-id "/")}] nil)
      (is (< inner-id outer-id))
      (let [flags (fn []
                    (into {} (map (juxt :id (juxt :archived :archived_directly)))
                          (t2/select [:model/Collection :id :archived :archived_directly]
                                     :id [:in [root-id outer-id inner-id]])))]
        (collection/update-collections! [{:id root-id :archived true}] nil)
        (is (= {root-id [true true], outer-id [true false], inner-id [true false]}
               (flags)))
        (collection/update-collections! [{:id root-id :archived false}] nil)
        (is (= {root-id [false false], outer-id [false false], inner-id [false false]}
               (flags)))))))

(deftest nested-collection-archiving-objects-test
  (doseq [model [:model/Card :model/Dashboard :model/NativeQuerySnippet :model/Pulse]]
    (testing (format "Test that archiving applies to %ss" (name model))
      ;; object is in E; archiving E should cause object to be archived
      (with-collection-hierarchy! [{:keys [e], :as _collections} (when (= model :model/NativeQuerySnippet)
                                                                   {:namespace "snippets"})]
        (mt/with-temp [model object {:collection_id (u/the-id e)}]
          (archive-collection! e)
          (is (true?
               (t2/select-one-fn :archived model :id (u/the-id object)))))))
    (testing (format "Test that archiving applies to %ss belonging to descendant Collections" (name model))
      ;; object is in E, a descendant of C; archiving C should cause object to be archived
      (with-collection-hierarchy! [{:keys [c e], :as _collections} (when (= model :model/NativeQuerySnippet)
                                                                     {:namespace "snippets"})]
        (mt/with-temp [model object {:collection_id (u/the-id e)}]
          (archive-collection! c)
          (is (true?
               (t2/select-one-fn :archived model :id (u/the-id object)))))))))

(deftest nested-collection-unarchiving-objects-test
  (doseq [model [:model/Card :model/Dashboard :model/NativeQuerySnippet :model/Pulse]]
    (testing (format "Test that unarchiving applies to %ss" (name model))
      ;; object is in E; unarchiving E should cause object to be unarchived
      (with-collection-hierarchy! [{:keys [e], :as _collections} (when (= model :model/NativeQuerySnippet)
                                                                   {:namespace "snippets"})]
        (archive-collection! e)
        (mt/with-temp [model object {:collection_id (u/the-id e), :archived true}]
          (unarchive-collection! (t2/select-one :model/Collection :id (u/the-id e)))
          (is (= false
                 (t2/select-one-fn :archived model :id (u/the-id object)))))))
    (testing (format "Test that unarchiving applies to %ss belonging to descendant Collections" (name model))
      ;; object is in E, a descendant of C; unarchiving C should cause object to be unarchived
      (with-collection-hierarchy! [{:keys [c e], :as _collections} (when (= model :model/NativeQuerySnippet)
                                                                     {:namespace "snippets"})]
        (archive-collection! c)
        (mt/with-temp [model object {:collection_id (u/the-id e), :archived true}]
          (unarchive-collection! (t2/select-one :model/Collection :id (u/the-id c)))
          (is (= false
                 (t2/select-one-fn :archived model :id (u/the-id object)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Permissions Inheritance Upon Creation!                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- group->perms
  "Return the perms paths for a `perms-group`, replacing the ID of any `collections` in any entries with their name."
  [collections perms-group]
  ;; we can reuse the `perms-path-ids->names` helper function from above, just need to stick `collection` in a map
  ;; to simulate the output of the `with-collection-hierarchy` macro
  (perms-path-ids->names
   (zipmap (map :name collections)
           collections)
   (t2/select-fn-set :object :model/Permissions
                     {:where [:and
                              [:like :object "/collection/%"]
                              [:= :group_id (u/the-id perms-group)]]})))

(deftest copy-root-collection-perms-test
  (testing (str "Make sure that when creating a new Collection at the Root Level, we copy the group permissions for "
                "the Root Collection\n")
    (doseq [collection-namespace [nil "currency"]
            :let                 [root-collection (assoc collection/root-collection :namespace collection-namespace)
                                  other-namespace (if collection-namespace nil "currency")]]
      (testing (format "Collection namespace = %s\n" (pr-str collection-namespace))
        (mt/with-temp [:model/PermissionsGroup group]
          (testing "no perms beforehand = no perms after"
            (mt/with-model-cleanup [:model/Collection]
              (let [collection (first (collection/create-collections! [{:location "/" :name "{new}", :namespace collection-namespace}]))]
                (is (= #{}
                       (group->perms [collection] group))))))
          (perms/grant-collection-read-permissions! group root-collection)
          (mt/with-model-cleanup [:model/Collection]
            (let [collection (first (collection/create-collections! [{:location "/" :name "{new}", :namespace collection-namespace}]))]
              (testing "copy read perms"
                (is (= #{"/collection/{new}/read/"
                         (perms/collection-read-path root-collection)}
                       (group->perms [collection] group))))
              (testing "revoking root collection perms shouldn't affect perms of existing children"
                (perms/revoke-collection-permissions! group root-collection)
                (is (= #{"/collection/{new}/read/"}
                       (group->perms [collection] group))))
              (testing "granting new root collection perms shouldn't affect perms of existing children"
                (perms/grant-collection-readwrite-permissions! group root-collection)
                (is (= #{(perms/collection-readwrite-path root-collection) "/collection/{new}/read/"}
                       (group->perms [collection] group))))))
          (testing "copy readwrite perms"
            (mt/with-model-cleanup [:model/Collection]
              (let [collection (first (collection/create-collections! [{:location "/" :name "{new}", :namespace collection-namespace}]))]
                (is (= #{"/collection/{new}/"
                         (perms/collection-readwrite-path root-collection)}
                       (group->perms [collection] group))))))
          (testing (format "Perms for Root Collection in %s namespace should not affect Collections in %s namespace"
                           (pr-str collection-namespace) (pr-str other-namespace))
            (mt/with-model-cleanup [:model/Collection]
              (let [collection (first (collection/create-collections! [{:location "/" :name "{new}", :namespace other-namespace}]))]
                (is (= #{(perms/collection-readwrite-path root-collection)}
                       (group->perms [collection] group)))))))))))

(deftest copy-parent-permissions-test
  (testing "Make sure that when creating a new child Collection, we copy the group permissions for its parent"
    (mt/with-temp [:model/PermissionsGroup group]
      (testing "parent has readwrite permissions"
        (mt/with-model-cleanup [:model/Collection]
          (let [parent (first (collection/create-collections! [{:location "/" :name "{parent}"}]))]
            (perms/grant-collection-readwrite-permissions! group parent)
            (mt/with-model-cleanup [:model/Collection]
              (let [child (first (collection/create-collections! [{:name "{child}", :location (collection/children-location parent)}]))]
                (is (= #{"/collection/{parent}/"
                         "/collection/{child}/"}
                       (group->perms [parent child] group))))))))
      (testing "parent has read permissions"
        (mt/with-model-cleanup [:model/Collection]
          (let [parent (first (collection/create-collections! [{:location "/" :name "{parent}"}]))]
            (perms/grant-collection-read-permissions! group parent)
            (mt/with-model-cleanup [:model/Collection]
              (let [child (first (collection/create-collections! [{:name "{child}", :location (collection/children-location parent)}]))]
                (is (= #{"/collection/{parent}/read/"
                         "/collection/{child}/read/"}
                       (group->perms [parent child] group))))))))
      (testing "parent has no permissions"
        (mt/with-model-cleanup [:model/Collection]
          (let [parent (first (collection/create-collections! [{:location "/" :name "{parent}"}]))
                child (first (collection/create-collections! [{:name "{child}", :location (collection/children-location parent)}]))]
            (is (= #{}
                   (group->perms [parent child] group))))))
      (testing "parent given read permissions after the fact -- should not update existing children"
        (mt/with-model-cleanup [:model/Collection]
          (let [parent (first (collection/create-collections! [{:location "/" :name "{parent}"}]))
                child (first (collection/create-collections! [{:name "{child}", :location (collection/children-location parent)}]))]
            (perms/grant-collection-read-permissions! group parent)
            (is (= #{"/collection/{parent}/read/"}
                   (group->perms [parent child] group))))))
      (testing "If we have Root Collection perms they shouldn't be copied for a Child"
        (mt/with-model-cleanup [:model/Collection]
          (let [parent (first (collection/create-collections! [{:location "/" :name "{parent}"}]))]
            (perms/grant-collection-read-permissions! group collection/root-collection)
            (mt/with-model-cleanup [:model/Collection]
              (let [child (first (collection/create-collections! [{:name "{child}", :location (collection/children-location parent)}]))]
                (is (= #{"/collection/root/read/"}
                       (group->perms [parent child] group)))))))))
    (testing (str "Make sure that when creating a new Collection as child of a Personal Collection, no group "
                  "permissions are created")
      (mt/with-model-cleanup [:model/Collection]
        (let [child (first (collection/create-collections! [{:name "{child}", :location (lucky-collection-children-location)}]))]
          (is (not (t2/exists? :model/Permissions :object [:like (format "/collection/%d/%%" (u/the-id child))]))))))
    (testing (str "Make sure that when creating a new Collection as grandchild of a Personal Collection, no group "
                  "permissions are created")
      (mt/with-model-cleanup [:model/Collection]
        (let [child (first (collection/create-collections! [{:name (mt/random-name) :location (lucky-collection-children-location)}]))
              grandchild (first (collection/create-collections! [{:name (mt/random-name) :location (collection/children-location child)}]))]
          (is (not (t2/exists? :model/Permissions :object [:like (format "/collection/%d/%%" (u/the-id child))])))
          (is (not (t2/exists? :model/Permissions :object [:like (format "/collection/%d/%%" (u/the-id grandchild))]))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Personal Collections                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest personal-collections-restrictions-test
  (testing "Make sure we're not allowed to *unarchive* a Personal Collection"
    (mt/with-temp [:model/User my-cool-user]
      (let [personal-collection (collection/user->personal-collection (u/the-id my-cool-user))]
        (is (thrown?
             Exception
             (collection/update-collections! [{:id (u/the-id personal-collection) :archived true}] nil))))))
  (testing "Make sure we're not allowed to *move* a Personal Collection"
    (mt/with-temp [:model/User       my-cool-user          {}
                   :model/Collection some-other-collection {}]
      (let [personal-collection (collection/user->personal-collection (u/the-id my-cool-user))]
        (is (thrown?
             Exception
             (collection/update-collections! [{:id (u/the-id personal-collection) :location (collection/location-path some-other-collection)}] nil))))))
  (testing "Make sure we're not allowed to change the owner of a Personal Collection"
    (mt/with-temp [:model/User my-cool-user]
      (let [personal-collection (collection/user->personal-collection (u/the-id my-cool-user))]
        (is (thrown?
             Exception
             (collection/update-collections! [{:id (u/the-id personal-collection) :personal_owner_id (mt/user->id :crowberto)}] nil))))))
  (testing "We are not allowed to change the authority_level of a Personal Collection"
    (mt/with-temp [:model/User my-cool-user]
      (let [personal-collection (collection/user->personal-collection (u/the-id my-cool-user))]
        (is (thrown-with-msg?
             Exception
             #"You are not allowed to change the authority level of a Personal Collection."
             (collection/update-collections! [{:id (u/the-id personal-collection) :authority_level :official}] nil))))))
  (testing "Does hydrating `:personal_collection_id` force creation of Personal Collections?"
    (mt/with-temp [:model/User temp-user]
      (is (malli= [:map [:personal_collection_id ms/PositiveInt]]
                  (t2/hydrate temp-user :personal_collection_id))))))

(deftest personal-collection-id-backfill-statement-count-test
  (testing "Hydrating `:personal_collection_id` creates the missing Personal Collections of 8 Users in as many statements as of 2"
    (binding [collection/*allow-deleting-personal-collections* true]
      (mt/with-model-cleanup [:model/User :model/Collection]
        (let [counts (fn [n]
                       (let [users (t2/select :model/User :id [:in (t2/insert-returning-pks!
                                                                    :model/User
                                                                    (repeatedly n #(mt/with-temp-defaults :model/User)))])]
                         (is (not-any? (collections.db/personal-collection-ids-by-owner (set (map :id users)))
                                       (map :id users)))
                         (t2/with-call-count [call-count]
                           (is (every? (comp pos-int? :personal_collection_id)
                                       (t2/hydrate users :personal_collection_id)))
                           (call-count))))]
          (counts 1)
          (is (= (counts 2) (counts 8))))))))

(deftest hydrate-is-personal-test
  (binding [collection/*allow-deleting-personal-collections* true]
    (mt/with-temp [:model/User {user-id :id} {}]
      (let [personal-coll (u/the-id (collection/user->personal-collection user-id))]
        (mt/with-temp
          [:model/Collection {nested-personal-coll :id}  {:location          (format "/%d/" personal-coll)
                                                          :personal_owner_id nil}
           :model/Collection {top-level-coll :id}        {:location "/"}
           :model/Collection {nested-top-level-coll :id} {:location (format "/%d/" top-level-coll)}
           ;; a grandchild of a Personal Collection: only the *first* ID in the location is the personal one
           :model/Collection {deep-personal-coll :id}    {:location (format "/%d/%d/" personal-coll nested-personal-coll)}
           ;; Personal Collections only ever live in the Root Collection, so a personal ID appearing deeper in a
           ;; location does not make that Collection personal
           :model/Collection {sneaky-coll :id}           {:location (format "/%d/%d/" top-level-coll personal-coll)}]
          (let [check-is-personal (fn [id-or-ids]
                                    (if (int? id-or-ids)
                                      (-> (t2/select-one :model/Collection :id id-or-ids)
                                          (t2/hydrate :is_personal)
                                          :is_personal)
                                      (as-> (t2/select :model/Collection :id [:in id-or-ids] {:order-by [:id]}) collections
                                        (t2/hydrate collections :is_personal)
                                        (map :is_personal collections))))]
            (testing "simple hydration and batched hydration should return correctly"
              (is (= [true true false false]
                     (map check-is-personal [personal-coll nested-personal-coll top-level-coll nested-top-level-coll])
                     (check-is-personal [personal-coll nested-personal-coll top-level-coll nested-top-level-coll])))
              (testing "only the first ID of the location decides"
                (is (= [true false]
                       (map check-is-personal [deep-personal-coll sneaky-coll])
                       (check-is-personal [deep-personal-coll sneaky-coll])))))
            (testing "root collection shouldn't be hydrated"
              (is (= nil (t2/hydrate nil :is_personal)))
              (is (= [nil true] (map :is_personal (t2/hydrate [nil (t2/select-one :model/Collection :id personal-coll)] :is_personal)))))))))))

(deftest hydrate-is-personal-without-any-personal-collections-test
  (testing "batched hydration works on a fresh instance where no Personal Collection has been created yet"
    (mt/with-empty-h2-app-db!
      (let [ids (mapv :id (collection/create-collections! [{:name "A" :location "/"}
                                                           {:name "B" :location "/"}]))]
        (is (= [false false]
               (map :is_personal (t2/hydrate (t2/select :model/Collection :id [:in ids] {:order-by [:id]})
                                             :is_personal))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    Moving Collections "Across the Boundary"                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

;; When moving a Collection from a Personal Collection (or a descendant of one) to a non-Personal one (or a descendant
;; of one), we need to work some magic on its (and its descendants') Permissions.

;;; --------------------------------------------- Personal -> Impersonal ---------------------------------------------

(defmacro ^:private with-collection-hierarchy-in [parent-location [collection-symb & more] & body]
  (if-not collection-symb
    `(do ~@body)
    `(mt/with-temp [:model/Collection ~collection-symb {:name     ~(u/upper-case-en (name collection-symb))
                                                        :location ~parent-location}]
       (with-collection-hierarchy-in (collection/children-location ~collection-symb) ~more ~@body))))

(defmacro ^:private with-personal-and-impersonal-collections {:style/indent 1}
  [[group-binding personal-and-root-collection-bindings] & body]
  (let [collections (zipmap (vals personal-and-root-collection-bindings)
                            (keys personal-and-root-collection-bindings))]
    `(mt/with-temp [:model/PermissionsGroup ~group-binding]
       (with-collection-hierarchy-in (lucky-collection-children-location) ~(:personal collections)
         (with-collection-hierarchy-in (collection/children-location collection/root-collection) ~(:root collections)
           ~@body)))))

(deftest move-from-personal-to-impersonal-test
  (testing "Moving a Collection"
    (testing "from a Personal Collection"
      (testing (str "to the Root Collection, we should create perms entries that match the Root Collection's entries "
                    "for any groups that have Root Collection perms.")
        ;; Personal Collection > A          Personal Collection
        ;;                           ===>
        ;; Root Collection                  Root Collection > A
        (with-personal-and-impersonal-collections [group {[a] :personal}]
          (perms/grant-collection-read-permissions! group collection/root-collection)
          (collection/update-collections! [{:id (u/the-id a) :location (collection/children-location collection/root-collection)}] nil)
          (is (= #{"/collection/root/read/"
                   "/collection/A/read/"}
                 (group->perms [a] group)))))
      (testing (str "to a non-personal Collection, we should create perms entries that match the Root Collection's "
                    "entries for any groups that  have Root Collection perms.")
        ;; Personal Collection > A         Personal Collection
        ;;                           ===>
        ;; Root Collection > B             Root Collection > B > A
        (with-personal-and-impersonal-collections [group {[a] :personal, [b] :root}]
          (perms/grant-collection-read-permissions! group b)
          (collection/update-collections! [{:id (u/the-id a) :location (collection/children-location b)}] nil)
          (is (= #{"/collection/A/read/"
                   "/collection/B/read/"}
                 (group->perms [a b] group))))))
    (testing "from a descendant of a Personal Collection"
      (testing (str "to the Root Collection, we should create perms entries that match the Root Collection's entries "
                    "for any groups that have Root Collection perms.")
        ;; Personal Collection > A > B         Personal Collection > A
        ;;                              ===>
        ;; Root Collection                     Root Collection > B
        (with-personal-and-impersonal-collections [group {[a b] :personal}]
          (perms/grant-collection-readwrite-permissions! group collection/root-collection)
          (collection/update-collections! [{:id (u/the-id b) :location (collection/children-location collection/root-collection)}] nil)
          (is (= #{"/collection/root/"
                   "/collection/B/"}
                 (group->perms [a b] group)))))
      (testing (str "to a non-personal Collection, we should create perms entries that match the Root Collection's "
                    "entries for any groups that have Root Collection perms.")
        ;; Personal Collection > A > B         Personal Collection > A
        ;;                              ===>
        ;; Root Collection > C                 Root Collection > C > B
        (with-personal-and-impersonal-collections [group {[a b] :personal, [c] :root}]
          (perms/grant-collection-readwrite-permissions! group c)
          (collection/update-collections! [{:id (u/the-id b) :location (collection/children-location c)}] nil)
          (is (= #{"/collection/B/"
                   "/collection/C/"}
                 (group->perms [a b c] group))))))))

(deftest move-from-personal-to-impersonal-test-2
  (testing "Perms should apply recursively as well..."
    ;; Personal Collection > A > B         Personal Collection
    ;;                              ===>
    ;; Root Collection > C                 Root Collection > C > A > B
    (with-personal-and-impersonal-collections [group {[a b] :personal, [c] :root}]
      (perms/grant-collection-readwrite-permissions! group c)
      (collection/update-collections! [{:id (u/the-id a) :location (collection/children-location c)}] nil)
      (is (= #{"/collection/A/"
               "/collection/B/"
               "/collection/C/"}
             (group->perms [a b c] group))))))

(deftest move-from-personal-to-impersonal-deeply-nested-test
  (testing "Collections three levels below a Collection moved out of a Personal Collection get the new parent's perms"
    (with-personal-and-impersonal-collections [group {[a b c d] :personal, [e] :root}]
      (perms/grant-collection-readwrite-permissions! group e)
      (collection/update-collections! [{:id (u/the-id a) :location (collection/children-location e)}] nil)
      (is (= #{"/collection/A/"
               "/collection/B/"
               "/collection/C/"
               "/collection/D/"
               "/collection/E/"}
             (group->perms [a b c d e] group))))))

;;; --------------------------------------------- Impersonal -> Personal ---------------------------------------------

(deftest move-from-impersonal-to-personal-test
  (testing "Moving a Collection"
    (testing "from Root"
      (testing "to a Personal Collection, we should *delete* perms entries for it"
        ;; Personal Collection        Personal Collection > A
        ;;                      ===>
        ;; Root Collection > A        Root Collection
        (with-personal-and-impersonal-collections [group {[a] :root}]
          (perms/grant-collection-readwrite-permissions! group a)
          (collection/update-collections! [{:id (u/the-id a) :location (lucky-collection-children-location)}] nil)
          (is (= #{}
                 (group->perms [a] group)))))
      (testing "to a descendant of a Personal Collection, we should *delete* perms entries for it"
        ;; Personal Collection > A        Personal Collection > A > B
        ;;                          ===>
        ;; Root Collection > B            Root Collection
        (with-personal-and-impersonal-collections [group {[a] :personal, [b] :root}]
          (perms/grant-collection-readwrite-permissions! group b)
          (collection/update-collections! [{:id (u/the-id b) :location (collection/children-location a)}] nil)
          (is (= #{}
                 (group->perms [a b] group))))))
    (testing "from a non-Personal Collection"
      (testing "to a Personal Collection, we should *delete* perms entries for it"
        ;; Personal Collection            Personal Collection > B
        ;;                          ===>
        ;; Root Collection > A > B        Root Collection > A
        (with-personal-and-impersonal-collections [group {[a b] :root}]
          (perms/grant-collection-readwrite-permissions! group a)
          (perms/grant-collection-readwrite-permissions! group b)
          (collection/update-collections! [{:id (u/the-id b) :location (lucky-collection-children-location)}] nil)
          (is (= #{"/collection/A/"}
                 (group->perms [a b] group)))))
      (testing "to a descendant of a Personal Collection, we should *delete* perms entries for it"
        ;; Personal Collection > A        Personal Collection > A > C
        ;;                          ===>
        ;; Root Collection > B > C        Root Collection > B
        (with-personal-and-impersonal-collections [group {[a] :personal, [b c] :root}]
          (perms/grant-collection-readwrite-permissions! group b)
          (perms/grant-collection-readwrite-permissions! group c)
          (collection/update-collections! [{:id (u/the-id c) :location (collection/children-location a)}] nil)
          (is (= #{"/collection/B/"}
                 (group->perms [a b c] group)))))))
  (testing "Deleting perms should apply recursively as well..."
    ;; Personal Collection > A        Personal Collection > A > B > C
    ;;                          ===>
    ;; Root Collection > B > C        Root Collection
    (with-personal-and-impersonal-collections [group {[a] :personal, [b c] :root}]
      (perms/grant-collection-readwrite-permissions! group b)
      (perms/grant-collection-readwrite-permissions! group c)
      (collection/update-collections! [{:id (u/the-id b) :location (collection/children-location a)}] nil)
      (is (= #{}
             (group->perms [a b c] group))))))

(deftest ^:parallel valid-location-path?-test
  (are [path expected] (= expected
                          (#'collection/valid-location-path? path))
    nil       false
    ""        false
    "/"       true
    "/1"      false
    "/1/"     true
    "/1/2/"   true
    "/1/1/"   false
    "/1/2/1/" false
    "/1/2/3/" true
    "/abc/"   false
    "1"       false
    "/1.0/"   false
    "/-1/"    false
    1         false
    1.0       false))

(deftest check-parent-collection-namespace-matches-test
  (doseq [[parent-namespace child-namespace] [[nil "x"]
                                              ["x" nil]
                                              ["x" "y"]]]
    (mt/with-temp [:model/Collection parent-collection {:namespace parent-namespace}]
      (when child-namespace
        (testing (format "You should not be able to create a Collection in namespace %s inside a Collection in namespace %s"
                         (pr-str child-namespace) (pr-str parent-namespace))
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Collection must be in the same namespace as its parent"
               (collection/create-collections! [{:location  (format "/%d/" (:id parent-collection))
                                                 :name      "Child Collection"
                                                 :namespace child-namespace}])))))
      (testing (format "You should not be able to move a Collection of namespace %s into a Collection of namespace %s"
                       (pr-str child-namespace) (pr-str parent-namespace))
        (mt/with-temp [:model/Collection collection-2 {:namespace child-namespace}]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Collection must be in the same namespace as its parent"
               (collection/update-collections! [{:id (u/the-id collection-2) :location (format "/%d/" (:id parent-collection))}] nil)))))
      (testing (format "You should not be able to change the namespace of a Collection from %s to %s"
                       (pr-str parent-namespace) (pr-str child-namespace))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"You cannot move a Collection to a different namespace once it has been created"
             (collection/update-collections! [{:id (:id parent-collection) :namespace child-namespace}] nil)))))))

(deftest collection-without-namespace-takes-namespace-of-parent-test
  (mt/with-temp [:model/Collection parent {:namespace "x"}]
    (testing "A Collection inserted without a namespace takes the namespace of its parent"
      (let [child-id (:id (first (collection/create-collections! [{:location (collection/children-location parent)
                                                                   :name     "Child Collection"}])))]
        (is (= :x (t2/select-one-fn :namespace :model/Collection :id child-id)))))))

(deftest check-special-collection-namespace-cannot-be-personal-collection
  (testing "You should not be able to create a Personal Collection with a non-nil `:namespace`."
    (mt/with-temp [:model/User {user-id :id}]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Personal Collections must be in the default namespace"
           (collection/create-collections! [{:name              "Personal Collection"
                                             :namespace         "x"
                                             :personal_owner_id user-id}]))))))

(deftest check-collection-namespace-test
  (testing "check-collection-namespace"
    (testing "Should succeed if namespace is allowed"
      (mt/with-temp [:model/Collection {collection-id :id}]
        (is (= nil
               (collection/check-collection-namespace :model/Card collection-id)))))
    (testing "Should throw exception if namespace is not allowed"
      (mt/with-temp [:model/Collection {collection-id :id} {:namespace "x"}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"A Card can only go in Collections in the \"default\" or :shared-tenant-collection or :tenant-specific or :analytics or :data-apps namespace."
             (collection/check-collection-namespace :model/Card collection-id)))))
    (testing "Should throw exception if Collection does not exist"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Collection does not exist"
           (collection/check-collection-namespace :model/Card Integer/MAX_VALUE))))))

(deftest delete-collection-cascades
  (testing "When deleting a Collection, should delete things that used to be in that collection"
    (mt/with-temp [:model/Collection {coll-id :id}      {}
                   :model/Card       {card-id :id}      {:collection_id coll-id}
                   :model/Dashboard  {dashboard-id :id} {:collection_id coll-id}
                   :model/Pulse      {pulse-id :id}     {:collection_id coll-id}]
      (collection/delete-collections! [coll-id])
      (is (not (t2/exists? :model/Card :id card-id)))
      (is (not (t2/exists? :model/Dashboard :id dashboard-id)))
      (is (not (t2/exists? :model/Pulse :id pulse-id))))
    (mt/with-temp [:model/Collection         {coll-id :id}    {:namespace "snippets"}
                   :model/NativeQuerySnippet {snippet-id :id} {:collection_id coll-id}]
      (collection/delete-collections! [coll-id])
      (is (not (t2/exists? :model/NativeQuerySnippet :id snippet-id))
          "Snippet"))))

(deftest collections->tree-test
  (is (= [{:name     "A"
           :id       1
           :location "/"
           :below    #{:dataset :card}
           :children [{:name "B", :id 2, :location "/1/", :children []}
                      {:name     "C"
                       :id       3
                       :location "/1/"
                       :below    #{:dataset :card}
                       :children [{:name     "D"
                                   :id       4
                                   :location "/1/3/"
                                   :here     #{:dataset}
                                   :below    #{:dataset}
                                   :children [{:name "E", :id 5, :location "/1/3/4/",
                                               :children [] :here #{:dataset}}]}
                                  {:name     "F"
                                   :id       6
                                   :location "/1/3/"
                                   :here     #{:card}
                                   :children [{:name "G", :id 7, :location "/1/3/6/", :children []}]}]}]}
          {:name "H", :id 8, :location "/", :children []}
          {:name "aaa", :id 9, :location "/", :children [] :here #{:card}}]
         (collection/collections->tree
          {:dataset #{4 5} :card #{6 9}}
          [{:name "A", :id 1, :location "/"}
           {:name "B", :id 2, :location "/1/"}
           {:name "C", :id 3, :location "/1/"}
           {:name "D", :id 4, :location "/1/3/"}
           {:name "E", :id 5, :location "/1/3/4/"}
           {:name "F", :id 6, :location "/1/3/"}
           {:name "G", :id 7, :location "/1/3/6/"}
           {:name "H", :id 8, :location "/"}
           {:name "aaa", :id 9, :location "/"}])))
  (is (= []
         (collection/collections->tree {} nil)
         (collection/collections->tree {} [])))
  (testing "Make sure it doesn't throw an NPE if Collection name is nil for some reason (FE test data?)"
    (is (= [{:name nil, :location "/", :id 1, :children []}
            {:name "a", :location "/", :id 2, :children []}]
           (collection/collections->tree {}
                                         [{:name nil, :location "/", :id 1}
                                          {:name "a", :location "/", :id 2}])))))

(deftest ^:parallel collections->tree-missing-parents-test
  (testing "collections->tree should 'pull' Collections up to a higher level if their parent isn't present (#14114)"
    ;; Imagine a hierarchy like:
    ;;
    ;; + Our analytics (All Users group has no perms)
    ;; +--+ [1] Parent Collection (All Users group has no perms)
    ;;    +--+ [2] Child Collection (All Users group has readwrite perms)
    ;;       +--+ [3] Grandchild collection (All Users group has readwrite perms)
    (is (= [{:name     "Child"
             :location "/1/"
             :id       2
             :here     #{:card}
             :below    #{:card}
             :children [{:name "Grandchild", :location "/1/2/", :id 3, :children [] :here #{:card}}]}]
           (collection/collections->tree {:card #{1 2 3}}
                                         [{:name "Child", :location "/1/", :id 2}
                                          {:name "Grandchild", :location "/1/2/", :id 3}])))))

(deftest ^:parallel collections->tree-permutations-test
  (testing "The tree should build a proper tree regardless of which order the Collections are passed in (#14280)"
    (doseq [collections (math.combo/permutations [{:id 1, :name "a", :location "/3/"}
                                                  {:id 2, :name "a", :location "/3/1/"}
                                                  {:id 3, :name "a", :location "/"}
                                                  {:id 4, :name "a", :location "/3/1/"}
                                                  {:id 5, :name "a", :location "/3/1/2/"}
                                                  {:id 6, :name "a", :location "/3/"}])]
      (testing (format "Permutation: %s" (pr-str (map :id collections)))
        (let [id->idx (into {} (map-indexed
                                (fn [i c]
                                  [(:id c) i])
                                collections))
              correctly-order (fn [colls]
                                (sort-by (comp id->idx :id) colls))]
          (testing "sanity check: correctly-order puts collections into the order they were passed in"
            (is (= collections (correctly-order collections))))
          (testing "A correct tree is generated, with children ordered as they were passed in"
            (is (= [{:id       3
                     :name     "a"
                     :location "/"
                     :children (correctly-order
                                [{:id       1
                                  :name     "a"
                                  :location "/3/"
                                  :children (correctly-order
                                             [{:id       2
                                               :name     "a"
                                               :location "/3/1/"
                                               :children (correctly-order
                                                          [{:id       5
                                                            :name     "a"
                                                            :location "/3/1/2/"
                                                            :children []}])}
                                              {:id       4
                                               :name     "a"
                                               :location "/3/1/"
                                               :children []}])}
                                 {:id       6
                                  :name     "a"
                                  :location "/3/"
                                  :children []}])}]
                   (collection/collections->tree {} collections)))))))))

(deftest ^:parallel annotate-collections-test
  (let [collections [{:id 1, :name "a", :location "/"}
                     {:id 2, :name "b", :location "/1/"}
                     {:id 3, :name "c", :location "/1/2/"}
                     {:id 4, :name "d", :location "/1/2/3/"}
                     {:id 5, :name "e", :location "/1/"}]]
    (is (= [{:id 1 :name "a" :location "/"       :here #{:card}    :below #{:card :dataset}}
            {:id 2 :name "b" :location "/1/"                       :below #{:dataset}}
            {:id 3 :name "c" :location "/1/2/"   :here #{:dataset} :below #{:dataset}}
            {:id 4 :name "d" :location "/1/2/3/" :here #{:dataset}}
            {:id 5 :name "e" :location "/1/"     :here #{:card}}]
           (#'collection/annotate-collections {:card #{1 5} :dataset #{3 4}} collections)))
    (is (=? [{:id 1 :here #{:card} :below #{:card :dataset}
              :children
              [{:id 2 :below #{:dataset}
                :children
                [{:id 3 :here #{:dataset} :below #{:dataset}
                  :children
                  [{:id 4 :here #{:dataset}}]}]}
               {:id 5 :here #{:card}}]}]
            (collection/collections->tree {:card #{1 5} :dataset #{3 4}} collections)))))

;;; TODO -- does this belong here, or in the `audit-app` module?
(deftest instance-analytics-collections-test
  (testing "Instance analytics and it's contents isn't writable, even for admins."
    (mt/with-temp [:model/Collection audit-collection {:type "instance-analytics"}
                   :model/Card       audit-card       {:collection_id (:id audit-collection)}
                   :model/Dashboard  audit-dashboard  {:collection_id (:id audit-collection)}
                   :model/Collection cr-collection    {}
                   :model/Card       cr-card          {:collection_id (:id cr-collection)}
                   :model/Dashboard  cr-dashboard     {:collection_id (:id cr-collection)}]
      (mt/with-dynamic-fn-redefs [audit/audit-collection-ids (constantly {:audit-collection-id          (:id audit-collection)
                                                                          :custom-reports-collection-id (:id cr-collection)})]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-additional-premium-features #{:audit-app}
            (is (not (mi/can-write? (t2/hydrate audit-collection :can_write)))
                "Admin isn't able to write to audit collection")
            (is (not (mi/can-write? (t2/hydrate audit-card :can_write)))
                "Admin isn't able to write to audit collection card")
            (is (not (mi/can-write? (t2/hydrate audit-dashboard :can_write)))
                "Admin isn't able to write to audit collection dashboard"))
          (mt/with-premium-features #{}
            (is (not (mi/can-read? (t2/hydrate audit-collection :can_read)))
                "Admin isn't able to read audit collection when audit app isn't enabled")
            (is (not (mi/can-read? (t2/hydrate audit-card :can_read)))
                "Admin isn't able to read audit collection card when audit app isn't enabled")
            (is (not (mi/can-read? (t2/hydrate audit-dashboard :can_read)))
                "Admin isn't able to read audit collection dashboard when audit app isn't enabled")
            (is (not (mi/can-read? (t2/hydrate cr-collection :can_read)))
                "Admin isn't able to read custom reports collection when audit app isn't enabled")
            (is (not (mi/can-read? (t2/hydrate cr-card :can_read)))
                "Admin isn't able to read custom reports card when audit app isn't enabled")
            (is (not (mi/can-read? (t2/hydrate cr-dashboard :can_read)))
                "Admin isn't able to read custom reports dashboard when audit app isn't enabled")))))))

(deftest collection-insert-updates-permission-graph-revision-test
  (testing "Creating a new collection should increment the CollectionPermissionGraphRevision"
    (let [initial-revision-count (t2/count :model/CollectionPermissionGraphRevision)]
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-model-cleanup [:model/Collection]
          (let [_ (first (collection/create-collections! [{:location "/" :name "Test Collection"}]))
                final-revision-count (t2/count :model/CollectionPermissionGraphRevision)]
            (is (= (inc initial-revision-count) final-revision-count)
                "A new CollectionPermissionGraphRevision should be created when inserting a collection")))))))

(deftest collection-insert-skips-permissions-for-personal-collections-test
  (testing "Creating a collection inside a personal collection should not copy permissions"
    (let [user-id (mt/user->id :rasta)
          personal-collection (collection/user->personal-collection user-id)
          initial-perms-count (t2/count :model/Permissions)]
      ;; Create a collection inside the personal collection
      (mt/with-current-user (mt/user->id :rasta)
        (mt/with-temp [:model/Collection _ {:name "Personal Child Collection"
                                            :location (collection/children-location personal-collection)}]
          ;; Verify no new permissions were created (beyond any that might exist for the personal collection itself)
          (let [final-perms-count (t2/count :model/Permissions)]
            ;; The count should be the same since personal collections don't get permission entries
            (is (= initial-perms-count final-perms-count)
                "No new permissions should be created for collections inside personal collections")))))))

(deftest has-remote-synced-collection?-test
  (testing "Returns false when no remote-synced collections exist"
    (collection/clear-remote-synced-collection!)
    (is (false? (collection/has-remote-synced-collection?))))
  (testing "Returns true when at least one remote-synced collection exists"
    (mt/with-temp [:model/Collection _ {:name "Synced" :is_remote_synced true}]
      (is (true? (collection/has-remote-synced-collection?)))))
  (testing "Returns false after clearing remote-synced collections"
    (mt/with-temp [:model/Collection _ {:name "Synced" :is_remote_synced true}]
      (collection/clear-remote-synced-collection!)
      (is (false? (collection/has-remote-synced-collection?))))))

(deftest clear-remote-synced-collection-keeps-library-test
  (mt/with-empty-h2-app-db!
    (let [library   (collection/create-library-collection!)
          [other]   (collection/create-collections! [{:name "Synced" :location "/" :is_remote_synced true}])
          library-ids (cons (:id library) (map :id (collection/descendants library)))]
      (collection/clear-remote-synced-collection!)
      (testing "Library and its collections stay synced"
        (is (= #{true} (t2/select-fn-set :is_remote_synced :model/Collection :id [:in library-ids]))))
      (testing "other collection is not synced"
        (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id other)))))
      (is (false? (collection/has-remote-synced-collection?))))))

(deftest remote-synced-parent-validation-creating-regular-in-remote-test
  (mt/with-model-cleanup [:model/Collection]
    (testing "A regular collection cannot be placed in a remote-synced collection"
      (mt/with-temp [:model/Collection {parent-id :id} {:name "Parent Collection"
                                                        :location "/"
                                                        :is_remote_synced true}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"A collection placed in a synced collection must also be synced"
             (collection/create-collections! [{:name "Remote Synced Collection"
                                               :is_remote_synced false
                                               :location (format "/%d/" parent-id)}])))
        (testing "a collection that doesn't say takes the flag of its parent"
          (let [child-id (:id (first (collection/create-collections! [{:name "Inheriting Collection"
                                                                       :location (format "/%d/" parent-id)}])))]
            (is (true? (t2/select-one-fn :is_remote_synced :model/Collection :id child-id)))))))))

(deftest remote-synced-parent-validation-creating-in-root-test
  (mt/with-model-cleanup [:model/Collection]
    (testing "A remote-synced collection can only be placed in another remote-synced collection or the root collection"
      (testing "Creating a remote-synced collection in root is allowed"
        (is (some? (collection/create-collections! [{:name "Remote Synced Collection"
                                                     :is_remote_synced true}])))))))

(deftest remote-synced-parent-validation-creating-inside-remote-synced-test
  (mt/with-model-cleanup [:model/Collection]
    (testing "A remote-synced collection can only be placed in another remote-synced collection or the root collection"
      (testing "Creating a remote-synced collection inside another remote-synced collection is allowed"
        (mt/with-temp [:model/Collection parent-collection {:is_remote_synced true}]
          (is (some? (collection/create-collections! [{:name "Child Remote Synced Collection"
                                                       :is_remote_synced true
                                                       :location (format "/%d/" (:id parent-collection))}]))))))))

(deftest remote-synced-parent-validation-creating-inside-regular-collection-test
  (mt/with-model-cleanup [:model/Collection]
    (testing "A remote-synced collection can only be placed in another remote-synced collection or the root collection"
      (testing "Creating a remote-synced collection inside a regular collection should fail"
        (mt/with-temp [:model/Collection parent-collection {}]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"A synced collection can only be placed in another synced collection or the root collection"
               (collection/create-collections! [{:name "Child Remote Synced Collection"
                                                 :is_remote_synced true
                                                 :location (format "/%d/" (:id parent-collection))}]))))))))

(deftest remote-synced-parent-validation-moving-into-regular-collection-test
  (mt/with-model-cleanup [:model/Collection]
    (testing "A remote-synced collection can only be placed in another remote-synced collection or the root collection"
      (testing "Moving a remote-synced collection into a regular collection makes it a regular collection"
        (mt/with-temp [:model/Collection regular-parent {}
                       :model/Collection remote-synced-collection {:is_remote_synced true}]
          (collection/update-collections! [{:id (:id remote-synced-collection) :location (format "/%d/" (:id regular-parent))}] nil)
          (is (false? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id remote-synced-collection))))))
      (testing "Moving a regular collection into a remote-synced collection makes it remote-synced"
        (mt/with-temp [:model/Collection remote-synced-parent {:is_remote_synced true}
                       :model/Collection regular-collection {}]
          (collection/update-collections! [{:id (:id regular-collection) :location (format "/%d/" (:id remote-synced-parent))}] nil)
          (is (true? (t2/select-one-fn :is_remote_synced :model/Collection :id (:id regular-collection)))))))))

(deftest synced-collections-lose-authority-level-test
  (mt/with-model-cleanup [:model/Collection]
    (mt/with-temp [:model/Collection synced-parent  {:name "Synced" :location "/" :is_remote_synced true}
                   :model/Collection regular-parent {:name "Regular" :location "/"}
                   :model/Collection official       {:name "Official" :location "/" :authority_level "official"}
                   :model/Collection official-child {:name     "Official child"
                                                     :location (format "/%d/" (:id official))
                                                     :authority_level "official"}
                   :model/Collection kept           {:name "Kept" :location "/" :authority_level "official"}]
      (let [columns (fn [id] (t2/select-one [:model/Collection :is_remote_synced :authority_level] :id id))]
        (testing "a collection created in a synced collection is not official"
          (let [[created] (collection/create-collections! [{:name            "Created"
                                                            :location        (format "/%d/" (:id synced-parent))
                                                            :authority_level "official"}])]
            (is (=? {:is_remote_synced true :authority_level nil} (columns (:id created))))))
        (testing "a collection moved into a synced collection, and what is in it, are not official"
          (collection/update-collections! [{:id (:id official) :location (format "/%d/" (:id synced-parent))}] nil)
          (is (=? {:is_remote_synced true :authority_level nil} (columns (:id official))))
          (is (=? {:is_remote_synced true :authority_level nil} (columns (:id official-child)))))
        (testing "a collection moved into a collection that is not synced stays official"
          (collection/update-collections! [{:id (:id kept) :location (format "/%d/" (:id regular-parent))}] nil)
          (is (=? {:is_remote_synced false :authority_level :official} (columns (:id kept)))))))))

(deftest synced-collection-refuses-authority-level-test
  (mt/with-model-cleanup [:model/Collection]
    (mt/with-temp [:model/Collection synced   {:name "Synced" :location "/" :is_remote_synced true}
                   :model/Collection official {:name "Official" :location "/" :authority_level "official"}]
      (testing "a synced collection can't be created with an authority level"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A synced collection can't have an authority level"
                              (t2/insert! :model/Collection {:name             "Created"
                                                             :location         "/"
                                                             :is_remote_synced true
                                                             :authority_level  "official"}))))
      (testing "a synced collection can't get an authority level"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A synced collection can't have an authority level"
                              (t2/update! :model/Collection :id (:id synced) {:authority_level "official"}))))
      (testing "an official collection can't be synced without losing its authority level"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A synced collection can't have an authority level"
                              (t2/update! :model/Collection :id (:id official) {:is_remote_synced true})))))))

(deftest import-drops-authority-level-of-synced-collection-test
  (mt/with-temp [:model/Collection synced   {:name "Synced" :location "/" :authority_level "official"}
                 :model/Collection official {:name "Official" :location "/" :authority_level "official"}]
    (let [[synced-entity official-entity] (into [] (serialization/export :model/Collection [synced official]))
          columns                         (fn [id]
                                            (t2/select-one [:model/Collection :is_remote_synced :authority_level] :id id))]
      (serialization/load :model/Collection [(assoc synced-entity :is_remote_synced true) official-entity])
      (testing "a synced collection is imported without its authority level"
        (is (=? {:is_remote_synced true :authority_level nil} (columns (:id synced)))))
      (testing "a collection that doesn't sync keeps its authority level"
        (is (=? {:is_remote_synced false :authority_level :official} (columns (:id official))))))))

(deftest non-internal-filter-clause-test
  (testing "The non-internal-filter-clause multimethod returns correct HoneySQL expressions"
    (testing "filters exclude internal collections in practice"
      (mt/with-temp [:model/Collection regular-collection {:name "Regular Collection"}
                     :model/Collection trash-collection {:name "Trash Collection" :type "trash"}
                     :model/Collection analytics-collection {:name "Analytics Collection" :type "instance-analytics"}
                     :model/Collection sample-collection {:name "Sample Collection" :is_sample true}]
        (testing "regular collection is included"
          (is (some #(= (:id regular-collection) (:id %))
                    (t2/select :model/Collection :id (:id regular-collection)))))
        (testing "trash collection would be excluded by filter"
          (let [hsql-clause (mi/non-internal-filter-clause :model/Collection :collection)
                query (t2/select :model/Collection
                                 {:where [:and [:= :id (:id trash-collection)] hsql-clause]})]
            (is (empty? query))))
        (testing "analytics collection would be excluded by filter"
          (let [hsql-clause (mi/non-internal-filter-clause :model/Collection :collection)
                query (t2/select :model/Collection
                                 {:where [:and [:= :id (:id analytics-collection)] hsql-clause]})]
            (is (empty? query))))
        (testing "sample collection would be excluded by filter"
          (let [hsql-clause (mi/non-internal-filter-clause :model/Collection :collection)
                query (t2/select :model/Collection
                                 {:where [:and [:= :id (:id sample-collection)] hsql-clause]})]
            (is (empty? query))))))))

(deftest can-delete-works
  (mt/with-temp [:model/Collection collection {:archived true}
                 :model/Dashboard dash {:archived true}
                 :model/Card card {:archived true}
                 :model/Collection non-archived-collection {:archived false}
                 :model/Dashboard non-archived-dash {:archived false}
                 :model/Card non-archived-card {:archived false}]
    (testing "Admins can permanently delete collections"
      (mt/with-test-user :crowberto
        (is (= [true true true]
               (map :can_delete (collection/can-delete [collection dash card]))))))
    (testing "Regular users can permanently delete non-collections"
      (mt/with-test-user :rasta
        (is (= [false true true]
               (map :can_delete (collection/can-delete [collection dash card]))))))
    (testing "The root collection cannot be deleted"
      (mt/with-test-user :crowberto
        (is (= false (:can_delete (first (collection/can-delete [collection/root-collection])))))))
    (testing "Non-archived things cannot be deleted"
      (mt/with-test-user :crowberto
        (is (= [false false false] (map :can_delete (collection/can-delete [non-archived-collection
                                                                            non-archived-dash
                                                                            non-archived-card]))))))))

(deftest data-apps-collection-is-admin-only-test
  (testing "Only administrators write a collection of the data apps namespace"
    (mt/with-temp [:model/Collection collection {:namespace "data-apps"}]
      (mt/with-test-user :crowberto
        (is (true? (mi/can-write? (t2/hydrate collection :can_write))))
        (is (true? (mi/can-write? (t2/hydrate (t2/select-one :model/Collection :id (:id collection)) :can_write)))))
      (mt/with-test-user :rasta
        (is (false? (mi/can-write? (t2/hydrate collection :can_write))))
        (is (false? (mi/can-write? (t2/hydrate (t2/select-one :model/Collection :id (:id collection)) :can_write))))))))

(deftest collection-check-hydration-test
  (mt/with-model-cleanup [:model/Collection]
    (let [collection (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
      (mt/with-test-user :rasta
        (testing "check throws on Collection without hydrated answer"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No :can_read is hydrated on a Collection"
                                (#'mi/can-read? collection)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No :can_write is hydrated on a Collection"
                                (#'mi/can-write? collection))))
        (testing "`:can_read` is kept out of row"
          (let [hydrated (t2/hydrate collection :can_read)]
            (is (true? (mi/can-read? hydrated)))
            (is (= collection hydrated))
            (is (= (keys collection) (keys hydrated)))))
        (testing "`:can_write` is set on row"
          (let [hydrated (t2/hydrate collection :can_write)]
            (is (true? (:can_write hydrated)))
            (is (true? (mi/can-write? hydrated)))))
        (testing "hydration throws without columns it reads"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No :namespace is set for a Collection"
                                (t2/hydrate (t2/select-one [:model/Collection :id :type] :id (:id collection))
                                            :can_read))))))))

(deftest create-library
  (mt/with-empty-h2-app-db!
    (testing "Can create a library if none exist"
      (let [library (collection/create-library-collection!)]
        (is (= "Library" (:name library)))
        (is (= ["Data" "Metrics"] (sort (map :name (collection/descendants library)))))
        (testing "Library and its collections are remote-synced"
          (is (= #{true}
                 (t2/select-fn-set :is_remote_synced :model/Collection
                                   :id [:in (cons (:id library) (map :id (collection/descendants library)))]))))
        (testing "Only admins can write to the library, all users can read"
          (mt/with-current-user (mt/user->id :rasta)
            (is (true? (mi/can-read? (t2/hydrate (t2/select-one :model/Collection :id (:id library)) :can_read))))
            (is (false? (mi/can-write? (t2/hydrate (t2/select-one :model/Collection :id (:id library)) :can_write))))
            (doseq [{sub-id :id} (collection/descendants library)]
              (is (true? (mi/can-read? (t2/hydrate (t2/select-one :model/Collection :id sub-id) :can_read))))
              (is (false? (mi/can-write? (t2/hydrate (t2/select-one :model/Collection :id sub-id) :can_write)))))))))
    (testing "Creating a Layer when one already exists throws an exception"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Semantic layer already exists" (collection/create-library-collection!))))
    ;;cleanup created libraries
    (t2/delete! :model/Collection :type [:in [collection/library-collection-type
                                              collection/library-data-collection-type
                                              collection/library-metrics-collection-type]])))

(deftest create-library-gives-same-entity-ids-on-every-instance-test
  (mt/with-empty-h2-app-db!
    (let [library-types [collection/library-collection-type
                         collection/library-data-collection-type
                         collection/library-metrics-collection-type]
          create!       (fn []
                          (collection/create-library-collection!)
                          (t2/select-fn-set :entity_id :model/Collection :type [:in library-types]))
          first-ids     (create!)]
      (t2/delete! :model/Collection :type [:in library-types])
      (is (= 3 (count first-ids)))
      (is (contains? first-ids collection/library-entity-id))
      (is (= first-ids (create!)))
      (t2/delete! :model/Collection :type [:in library-types]))))

(deftest imported-library-gets-library-permissions-test
  (mt/with-empty-h2-app-db!
    (let [[library] (collection/create-collections! [{:name      "Library"
                                                      :type      collection/library-collection-type
                                                      :location  "/"
                                                      :entity_id collection/library-entity-id}]
                                                    {:writer :import})]
      (mt/with-current-user (mt/user->id :rasta)
        (let [library (t2/select-one :model/Collection :id (:id library))]
          (is (true? (mi/can-read? (t2/hydrate library :can_read))))
          (is (false? (mi/can-write? (t2/hydrate library :can_write)))))))))

(deftest imported-library-entity-id-out-of-place-gets-parent-permissions-test
  (mt/with-empty-h2-app-db!
    (let [[private] (collection/create-collections! [{:name "Private" :location "/"}])
          _         (perms/revoke-collection-permissions! (perms/all-users-group) private)
          [data]    (collection/create-collections! [{:name      "Data"
                                                      :location  (collection/children-location private)
                                                      :entity_id @#'collection/library-data-entity-id}]
                                                    {:writer :import})]
      (mt/with-current-user (mt/user->id :rasta)
        (is (false? (mi/can-read? (t2/hydrate (t2/select-one :model/Collection :id (:id data)) :can_read))))))))

(deftest is-library-collection?
  (mt/with-temp [:model/Collection {library-id :id} {:name "Test Library" :type collection/library-collection-type}
                 :model/Collection {models-id :id} {:name "Test Semantic Model Layer" :type collection/library-data-collection-type}
                 :model/Collection {metrics-id :id} {:name "Test Semantic Metrics Layer" :type collection/library-metrics-collection-type}
                 :model/Collection {regular-collection-id :id} {:name "Regular Collection" :type nil}]
    (testing "Correctly identifies library collections"
      (is (true? (collection/is-library-collection? library-id)))
      (is (true? (collection/is-library-collection? models-id)))
      (is (true? (collection/is-library-collection? metrics-id)))
      (is (false? (collection/is-library-collection? regular-collection-id))))))
(deftest insert-sets-remote-sync-test
  (mt/with-model-cleanup [:model/Collection]
    (let [collection (first (collection/create-collections! [(merge {:type "remote-synced"}
                                                                    (mt/with-temp-defaults :model/Collection))]))]
      (is (nil? (:type collection)))
      (is (true? (:is_remote_synced collection))))))

(deftest update-sets-remote-sync-test
  (mt/with-temp [:model/Collection {id :id} {}]
    (collection/update-collections! [{:id id :type "remote-synced"}] nil)
    (let [collection (t2/select-one :model/Collection :id id)]
      (is (nil? (:type collection)))
      (is (true? (:is_remote_synced collection))))))

(deftest data-apps-collection-holds-only-questions-and-implicit-actions-test
  (testing "a collection of the data apps namespace holds questions and implicit actions, nothing else"
    (when config/ee-available?
      (mt/with-temp [:model/Collection {collection-id :id :as collection} {:namespace "data-apps"}
                     :model/Dashboard  {dashboard-id :id}                 {:name "Elsewhere"}]
        (doseq [[label insert!] [["a dashboard" #(first (dashboard/create-dashboards! [{:name "Dashboard" :creator_id (mt/user->id :rasta) :collection_id collection-id}]))]
                                 ["a collection" #(collection/create-collections! [{:name      (mt/random-name)
                                                                                    :namespace "data-apps"
                                                                                    :location  (collection/children-location collection)}])]
                                 ["a model" #(mt/with-model-cleanup [:model/Card]
                                               (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:type :model :collection_id collection-id})]))]
                                 ["a metric" #(mt/with-model-cleanup [:model/Card]
                                                (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:type :metric :collection_id collection-id})]))]]]
          (testing label
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can hold only questions and implicit actions" (insert!)))))
        (testing "a dashboard moved in"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can hold only questions and implicit actions"
                                (dashboard/update-dashboards! [{:id dashboard-id :collection_id collection-id}])))
          (is (nil? (t2/select-one-fn :collection_id :model/Dashboard :id dashboard-id))))
        (testing "a bookmark is not content"
          (mt/with-temp [:model/CollectionBookmark _ {:collection_id collection-id :user_id (mt/user->id :crowberto)}]
            (is (t2/exists? :model/CollectionBookmark :collection_id collection-id))))))))

(deftest data-apps-collection-stays-top-level-collection-test
  (testing "a collection of the data apps namespace can't be moved, typed or made a sample, but can be described, synced
            and cleared of an archive marker"
    (when config/ee-available?
      (mt/with-temp [:model/Collection {collection-id :id :as collection} {:namespace "data-apps"}
                     :model/Collection {other-id :id :as other}            {:namespace "data-apps"}]
        (doseq [changes [{:type "library-metrics"} {:is_sample true} {:location (str "/" other-id "/")}]]
          (testing (pr-str changes)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stays a top-level collection of data apps"
                                  (collection/update-collections! [(assoc changes :id collection-id)] nil)))))
        (testing "move-collection!"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stays a top-level collection of data apps"
                                (collection/update-collections! [{:id (u/the-id collection) :location (collection/children-location other)}] nil))))
        (collection/update-collections! [{:id collection-id :archive_operation_id nil :is_remote_synced true :description "Birds"}] nil)
        (is (=? {:location "/" :is_remote_synced true :description "Birds"}
                (t2/select-one :model/Collection :id collection-id)))))))

(deftest collection-moves-are-checked-by-hooks-test
  (with-collection-hierarchy! [{:keys [a b c]}]
    (testing "A Collection can't be moved into itself"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"into itself or into one of its descendants"
                            (collection/update-collections! [{:id (u/the-id b) :location (collection/children-location b)}] nil))))
    (testing "A Collection can't be moved into one of its descendants"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"into itself or into one of its descendants"
                            (collection/update-collections! [{:id (u/the-id a) :location (collection/children-location b)}] nil)))
      (is (= "/" (t2/select-one-fn :location :model/Collection :id (u/the-id a)))))
    (testing "A Collection can't be moved into the Trash"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"into the Trash"
                            (collection/update-collections! [{:id (u/the-id c) :location (collection/trash-path)}] nil))))
    (testing "A Collection can be moved into a Collection that isn't one of its descendants"
      (collection/update-collections! [{:id (u/the-id c) :location (collection/children-location b)}] nil)
      (is (= (collection/children-location b)
             (t2/select-one-fn :location :model/Collection :id (u/the-id c)))))))

(deftest collection-without-type-takes-type-of-library-section-test
  (mt/with-temp [:model/Collection section {:type collection/library-metrics-collection-type}]
    (testing "A Collection inserted without a type takes the type of a library section parent"
      (let [child-id (:id (first (collection/create-collections! [{:location (collection/children-location section)
                                                                   :name     "Child Collection"}])))]
        (is (= collection/library-metrics-collection-type
               (t2/select-one-fn :type :model/Collection :id child-id)))))
    (testing "A type other than the one of the section is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can only add metrics"
                            (collection/create-collections! [{:location (collection/children-location section)
                                                              :name     "Child Collection"
                                                              :type     collection/library-data-collection-type}]))))))

(deftest schema-checks-collection-type-test
  (is (mr/validate ::collections.schema/collection.type collection/library-data-collection-type))
  (is (not (mr/validate ::collections.schema/collection.type "not-a-type"))))

(deftest tenant-collection-needs-tenants-test
  (testing "A Collection of the tenant namespace can't be created while tenants are off"
    (mt/with-temporary-setting-values [use-tenants false]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without tenants enabled"
                            (collection/create-collections! [{:name      "Tenant Collection"
                                                              :namespace collection/shared-tenant-ns}])))))
  (testing "A Collection without a namespace is not a tenant Collection"
    (mt/with-temp [:model/Collection collection {:namespace nil}]
      (is (some? collection)))))

(deftest library-placement-holds-without-premium-features-test
  (mt/with-premium-features #{}
    (mt/with-temp [:model/Collection section {:type collection/library-data-collection-type}]
      (testing "Content a library section doesn't hold is refused"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can only add tables to the 'Data' collection"
                              (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:type          :model
                                                                                                                                                                                                                                                                                                          :collection_id (:id section)})])))))
      (testing "A Collection can't move into a section of another type"
        (mt/with-temp [:model/Collection other {:type collection/library-metrics-collection-type}
                       :model/Collection child {:type     collection/library-metrics-collection-type
                                                :location (collection/children-location other)}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can only add tables to the 'Data' collection"
                                (collection/update-collections! [{:id (:id child) :location (collection/children-location section)}] nil))))))))

(deftest library-section-is-locked-without-premium-features-test
  (mt/with-premium-features #{}
    (mt/with-temp [:model/Collection section {:type      collection/library-data-collection-type
                                              :entity_id "librarylibrarydatadat"}]
      (testing "A section of the library can't be changed"
        (let [ex (try (collection/update-collections! [{:id (:id section) :name "Renamed"}] nil)
                      nil
                      (catch clojure.lang.ExceptionInfo e e))]
          (is (= 400 (:status-code (ex-data ex))))
          (is (= "Cannot update properties on a semantic layer collection." (ex-message ex))))))))

(deftest plain-writes-of-fixed-collections-are-refused-test
  (testing "A plain update is refused by the update hook with the message of the write function"
    (testing "of the Trash"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot modify the Trash Collection."
                            (t2/update! :model/Collection :id (collection/trash-collection-id) {:description "Changed"}))))
    (testing "of the owner of a Personal Collection"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You are not allowed to change the owner of a Personal Collection."
                            (t2/update! :model/Collection :id (:id (collection/user->personal-collection (mt/user->id :rasta)))
                                        {:personal_owner_id (mt/user->id :crowberto)}))))
    (testing "of a Collection moved into its own descendant"
      (mt/with-temp [:model/Collection parent {}
                     :model/Collection child  {:location (collection/children-location parent)}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You cannot move a Collection into itself or into one of its descendants."
                              (t2/update! :model/Collection :id (:id parent) {:location (collection/children-location child)})))))
    (testing "of a section of the library"
      (mt/with-premium-features #{}
        (mt/with-temp [:model/Collection section {:type      collection/library-data-collection-type
                                                  :entity_id "librarylibrarydatadat"}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot update properties on a semantic layer collection."
                                (t2/update! :model/Collection :id (:id section) {:name "Renamed"})))))))
  (testing "A plain insert of a Personal Collection outside the default namespace is refused by the insert hook"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Personal Collections must be in the default namespace"
                          (t2/insert! :model/Collection {:name              "Snippets"
                                                         :namespace         "snippets"
                                                         :personal_owner_id (mt/user->id :lucky)})))))

(deftest only-one-library-test
  (mt/with-premium-features #{}
    (mt/with-temp [:model/Collection _library {:type collection/library-collection-type}]
      (testing "A second Collection of the library type is refused on insert"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Semantic layer already exists"
                              (collection/create-collections! [{:name "Second Library"
                                                                :type collection/library-collection-type}]))))
      (testing "A Collection can't become a second library"
        (mt/with-temp [:model/Collection other {}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Semantic layer already exists"
                                (collection/update-collections! [{:id (:id other) :type collection/library-collection-type}] nil))))))))

(deftest can-create-collection-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection parent {}]
      (mt/with-test-user :rasta
        (testing "Creating a Collection takes write access to its parent"
          (is (false? (boolean (mi/can-create? :model/Collection {:name "New" :parent_id (:id parent)}))))
          (is (false? (boolean (mi/can-create? :model/Collection {:name "New" :location (collection/children-location parent)}))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                (api/create-check :model/Collection {:name "New" :parent_id (:id parent)}))))
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) parent)
        (is (true? (mi/can-create? :model/Collection {:name "New" :parent_id (:id parent)})))
        (is (true? (mi/can-create? :model/Collection {:name "New" :location (collection/children-location parent)})))))))

(deftest can-update-collection-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection source     {}
                   :model/Collection descendant {:location (collection/children-location source)}
                   :model/Collection target     {}]
      (letfn [(can-update? [changes]
                (mt/with-test-user :rasta
                  (mi/can-update? (t2/hydrate (t2/select-one :model/Collection :id (:id source)) :can_write) changes)))
              (grant! [& collections]
                (doseq [coll collections]
                  (perms/grant-collection-readwrite-permissions! (perms/all-users-group) coll)))]
        (testing "Without write access to the Collection nothing can change"
          (is (false? (can-update? {:name "Renamed"})))
          (is (false? (can-update? {:parent_id (:id target)}))))
        (grant! source)
        (testing "Write access to the Collection is enough for a change that doesn't move it"
          (is (true? (can-update? {:name "Renamed"})))
          (is (true? (can-update? {:parent_id nil}))))
        (testing "A move takes write access to the descendants and the new parent too"
          (is (false? (can-update? {:parent_id (:id target)})))
          (grant! target)
          (is (false? (can-update? {:parent_id (:id target)})))
          (is (false? (can-update? {:location (collection/children-location target)})))
          (grant! descendant)
          (is (true? (can-update? {:parent_id (:id target)})))
          (is (true? (can-update? {:location (collection/children-location target)}))))))))

(deftest create-collections-with-different-columns-test
  (mt/with-model-cleanup [:model/Collection]
    (let [collections (collection/create-collections! [{:name "Plain"}
                                                       {:name "Archived-not" :description "d"}])]
      (is (= ["Plain" "Archived-not"] (map :name collections)))
      (is (= [false false] (map #(t2/select-one-fn :archived :model/Collection :id (:id %)) collections))))))

(deftest create-personal-collections-across-partitions-test
  (testing "every User gets a Personal Collection when there are more Users than one batch"
    (mt/with-temp [:model/User {a :id} {} :model/User {b :id} {} :model/User {c :id} {}
                   :model/User {d :id} {} :model/User {e :id} {}]
      (let [ids [a b c d e]]
        (t2/delete! :model/Collection :personal_owner_id [:in ids])
        (mt/with-partition-size 2
          (collection/create-personal-collections! ids))
        (is (= (set ids) (t2/select-fn-set :personal_owner_id :model/Collection :personal_owner_id [:in ids])))))))

(defn- do-with-audit-collection!
  "Calls `f` with the Collection with `entity-id`, the stored one or a temporary one, while audit content counts as
  loaded."
  [entity-id f]
  (mt/with-temporary-setting-values [last-analytics-checksum 1]
    (if-let [stored (t2/select-one :model/Collection :entity_id entity-id)]
      (f stored)
      (mt/with-temp [:model/Collection collection {:entity_id entity-id :name "Audit Collection" :location "/"}]
        (f collection)))))

(deftest custom-reports-collection-rule-after-edit-test
  (testing "archiving the Custom Reports Collection is refused, also after its description changes"
    (do-with-audit-collection!
     @#'audit/default-custom-reports-entity-id
     (fn [{collection-id :id}]
       (is (thrown-with-msg? Exception #"You cannot operate on the Custom Reports Collection."
                             (collection/collection-ids-for-archiving (t2/select-one :model/Collection :id collection-id))))
       (mt/with-temp-vals-in-db :model/Collection collection-id {:description "Edited description"}
         (is (thrown-with-msg? Exception #"You cannot operate on the Custom Reports Collection."
                               (collection/collection-ids-for-archiving
                                (t2/select-one :model/Collection :id collection-id)))))))))

(deftest audit-collection-access-test
  (mt/when-ee-evailable
   (do-with-audit-collection!
    audit/default-audit-collection-entity-id
    (fn [{collection-id :id}]
      (let [audit-collection #(t2/select-one :model/Collection :id collection-id)]
        (mt/with-temp [:model/PermissionsGroup           {group-id :id} {}
                       :model/PermissionsGroupMembership _              {:group_id group-id :user_id (mt/user->id :rasta)}]
          (mt/with-non-admin-groups-no-collection-perms (audit-collection)
            (perms/grant-collection-read-permissions! group-id collection-id)
            (mt/with-additional-premium-features #{:audit-app}
              (testing "with the audit app a user with read permission reads the audit Collection"
                (mt/with-test-user :rasta
                  (is (true? (mi/can-read? (t2/hydrate (audit-collection) :can_read))))))
              (testing "with the audit app a user without read permission does not read the audit Collection"
                (mt/with-test-user :lucky
                  (is (false? (mi/can-read? (t2/hydrate (audit-collection) :can_read))))))
              (testing "an admin does not write the audit Collection"
                (mt/with-test-user :crowberto
                  (is (false? (mi/can-write? (t2/hydrate (audit-collection) :can_write)))))))
            (mt/with-premium-features #{}
              (testing "without the audit app neither an admin nor a user with read permission reads it"
                (mt/with-test-user :crowberto
                  (is (false? (mi/can-read? (t2/hydrate (audit-collection) :can_read)))))
                (mt/with-test-user :rasta
                  (is (false? (mi/can-read? (t2/hydrate (audit-collection) :can_read)))))))))))))
  (defn- collection-permissions-call-count!
    "The number of statements hydrating the permissions of `n` fresh Collections issues for rasta while the audit app is
  off."
    [n]
    (mt/with-model-cleanup [:model/Collection]
      (let [ids         (t2/insert-returning-pks! :model/Collection (for [i (range n)]
                                                                      {:name (str "Fresh " i) :location "/"}))
            collections (t2/select :model/Collection :id [:in ids])]
        (mt/with-premium-features #{}
          (mt/with-test-user :rasta
            (t2/with-call-count [call-count]
              (is (= n (count (doall (t2/hydrate collections :can_read :can_write)))))
              (call-count))))))))

(deftest collection-permissions-call-count-test
  (testing "hydrating the permissions of more fresh Collections issues no more statements"
    (do-with-audit-collection!
     audit/default-audit-collection-entity-id
     (fn [_]
       (collection-permissions-call-count! 1)
       (is (= (collection-permissions-call-count! 2)
              (collection-permissions-call-count! 6)))))))

(deftest move-to-missing-collection-test
  (testing "a move to a Collection that does not exist is a 404 for can-move? and can-move-all-or-404?, and false for can-move-all?"
    (mt/with-temp [:model/Collection {from-id :id} {}]
      (perms/grant-collection-readwrite-permissions! (perms/all-users-group) from-id)
      (mt/with-current-user (mt/user->id :rasta)
        (let [rows    [{:collection_id from-id}]
              changes {:collection_id Integer/MAX_VALUE}
              status  (fn [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:status-code (ex-data e)))))]
          (is (= 404 (status #(collection/can-move? (first rows) changes))))
          (is (= 404 (status #(collection/can-move-all-or-404? rows changes))))
          (is (false? (collection/can-move-all? rows changes))))))))

(deftest archive-several-roots-statement-count-test
  (testing "archiving 6 Collections in one call runs at most 2 more statements for each additional root than archiving 2"
    (mt/with-model-cleanup [:model/Card :model/Collection]
      (mt/with-test-user :crowberto
        (let [archive! (fn [n]
                         (let [roots (t2/insert-returning-pks! :model/Collection
                                                               (for [i (range n)] {:name (str "Archived root " i) :location "/"}))
                               below (t2/insert-returning-pks! :model/Collection
                                                               (for [id roots] {:name "Archived child" :location (str "/" id "/")}))]
                           (t2/insert! :model/Card
                                       (for [id below]
                                         {:name "Archived card" :collection_id id :display :table :type :question
                                          :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))
                                          :visualization_settings {} :creator_id (mt/user->id :crowberto)}))
                           {:count (events.tu/real-statement-count!
                                    #(collection/update-collections! (mapv (fn [id] {:id id :archived true}) roots) nil))
                            :rows  (t2/select [:model/Collection :id :archived :archived_directly :archive_operation_id]
                                              :id [:in (concat roots below)])
                            :roots (set roots)}))]
          (archive! 2)
          (let [small (archive! 2)
                large (archive! 6)]
            (is (<= (- (:count large) (:count small)) (* 2 (- 6 2))))
            (testing "rows get an archive operation and their cause"
              (let [{:keys [rows roots]} large]
                (is (every? :archived rows))
                (is (every? :archive_operation_id rows))
                (is (every? #(= (contains? roots (:id %)) (:archived_directly %)) rows))))))))))

(deftest root-collection-permissions-statements-do-not-grow-with-rows-test
  (mt/with-premium-features #{}
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-test-user :rasta
        (let [roots   (vec (for [i (range 6)]
                             (collection/root-collection-with-ui-details (when (odd? i) "snippets"))))
              hydrate (fn [n]
                        (t2/with-call-count [call-count]
                          (let [hydrated (doall (t2/hydrate (vec (take n roots)) :can_read :can_write))]
                            {:statements (call-count)
                             :values     (mapv (juxt mi/can-read? :can_write) hydrated)})))]
          (hydrate 1)
          (is (= (:statements (hydrate 2)) (:statements (hydrate 6))))
          (is (= (map #(vector % %) [false true false true false true]) (:values (hydrate 6))))
          (testing "each root gets the answer the per-root check gave"
            (is (= (mapv (fn [root] [(#'collection/root-collection-permission-at-least? root :read)
                                     (#'collection/root-collection-permission-at-least? root :read-and-write)])
                         roots)
                   (:values (hydrate 6))))))))))

(deftest worktree-has-no-personal-collections-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (is (nil? (collection/user->personal-collection (mt/user->id :rasta))))
        (is (nil? (:personal_collection_id (t2/hydrate (t2/select-one :model/User :id (mt/user->id :rasta))
                                                       :personal_collection_id))))
        (is (not (t2/exists? :model/Collection :personal_owner_id (mt/user->id :rasta))))))))

(deftest worktree-library-gets-no-permissions-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (let [library (collection/create-library-collection!)
              ids     (cons (:id library) (map :id (collection/descendants library)))]
          (is (= 3 (count ids)))
          (is (not (t2/exists? :model/Permissions :collection_id [:in ids]))))))))

(deftest worktree-root-collections-are-synced-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (testing "root collection in default namespace and its child are synced"
          (let [[root]  (collection/create-collections! [{:name "Root" :location "/"}])
                [child] (collection/create-collections! [{:name "Child" :location (collection/children-location root)}])]
            (is (true? (:is_remote_synced root)))
            (is (true? (:is_remote_synced child)))))
        (testing "shared tenant root collection is synced"
          (mt/with-additional-premium-features #{:tenants}
            (mt/with-temporary-setting-values [use-tenants true]
              (let [[shared] (collection/create-collections! [{:name      "Shared"
                                                               :location  "/"
                                                               :namespace collection/shared-tenant-ns}])]
                (is (true? (:is_remote_synced shared)))))))
        (testing "root collection in another namespace keeps its default"
          (let [[snippets] (collection/create-collections! [{:name "Snippets" :location "/" :namespace "snippets"}])]
            (is (false? (:is_remote_synced snippets)))))
        (testing "explicit is_remote_synced is kept"
          (let [[unsynced] (collection/create-collections! [{:name "Unsynced" :location "/" :is_remote_synced false}])]
            (is (false? (:is_remote_synced unsynced))))))
      (testing "root collection in default worktree is not synced"
        (mt/with-model-cleanup [:model/Collection]
          (let [[main] (collection/create-collections! [{:name "Main" :location "/"}])]
            (is (false? (:is_remote_synced main)))))))))

(deftest worktree-personal-collection-is-refused-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Personal Collections can only be created in the default worktree"
                              (collection/create-collections! [{:name              "Personal"
                                                                :location          "/"
                                                                :personal_owner_id (mt/user->id :rasta)}])))))))

(deftest worktree-trash-collection-is-not-synced-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope worktree-id
        (collection/ensure-trash-collection!)
        (is (false? (:is_remote_synced (collection/trash-collection))))))))

(deftest worktree-collections-get-no-permissions-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
      (mdb/with-worktree-scope worktree-id
        (remote-sync/ensure-built-ins!)
        (let [[{collection-id :id}] (collection/create-collections! [{:name "Test Collection"}])]
          (is (not (t2/exists? :model/Permissions :collection_id collection-id))))))))
