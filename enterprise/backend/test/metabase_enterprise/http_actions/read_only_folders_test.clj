(ns ^:synchronized metabase-enterprise.http-actions.read-only-folders-test
  "A Data actions folder that holds an HTTP action, itself or in a folder under it, is read-only, as the action is: only
  an import writes it. Its permissions stay editable."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.test-util :as http-actions.tu]
   [metabase.actions.models :as actions.models]
   [metabase.collections.models.collection :as collection]
   [metabase.events.test-util :as events.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-premium-features #{:data-apps}
                        (mt/with-model-cleanup [:model/Action]
                          (http-actions.tu/with-crm-service
                            (thunk))))))

(defn- do-with-folders!
  "Call `f` with the ids of the Data actions folders `:a`, `:b` in A, which holds the HTTP action `:action`, and `:c`
  beside A."
  [f]
  (mt/with-temp [:model/Collection {a :id} {:namespace "data-actions" :name "A"}
                 :model/Collection {b :id} {:namespace "data-actions" :name "B" :location (str "/" a "/")}
                 :model/Collection {c :id} {:namespace "data-actions" :name "C"}]
    (let [{action :id} (http-actions.tu/saved! (assoc (http-actions.tu/request-discount) :collection_id b))]
      (f {:a a :b b :c c :action action}))))

(defn- can-write?
  "Whether an admin writes the Collection with `id`, as the API answers."
  [id]
  (:can_write (mt/user-http-request :crowberto :get 200 (str "collection/" id))))

(deftest folder-holding-an-http-action-is-read-only-test
  (do-with-folders!
   (fn [{:keys [a b c]}]
     (testing "a folder that holds an HTTP action, itself or in a folder under it, is read-only, even to an admin"
       (is (false? (can-write? a)))
       (is (false? (can-write? b))))
     (testing "a folder that holds none is not"
       (is (true? (can-write? c))))
     (testing "nor is the Data actions root"
       (is (true? (:can_write (mt/user-http-request :crowberto :get 200 "collection/root" :namespace "data-actions")))))
     (testing "so an admin can't rename or archive one, move a folder into one, or create a folder in one"
       (mt/user-http-request :crowberto :put 403 (str "collection/" a) {:name "Renamed"})
       (mt/user-http-request :crowberto :put 403 (str "collection/" a) {:archived true})
       (mt/user-http-request :crowberto :put 403 (str "collection/" c) {:parent_id b})
       (mt/user-http-request :crowberto :post 403 "collection" {:name "New" :parent_id b :namespace "data-actions"})
       (is (=? {:name "A" :archived false} (t2/select-one :model/Collection :id a)))
       (is (= "/" (t2/select-one-fn :location :model/Collection :id c))))
     (testing "while its permissions stay editable"
       (perms.test-util/with-restored-perms!
         (mt/with-temp [:model/PermissionsGroup {group-id :id} {}]
           (mt/user-http-request :crowberto :put 200 "collection/graph?force=true"
                                 {:namespace "data-actions" :groups {group-id {a "read"}}})
           (is (= "read" (get-in (mt/user-http-request :crowberto :get 200 "collection/graph" :namespace "data-actions")
                                 [:groups group-id a])))))))))

(deftest table-action-in-a-read-only-folder-is-read-only-test
  (do-with-folders!
   (fn [{:keys [b c]}]
     (mt/with-temp [:model/Action {in-b :id} {:name "In B" :type :query :collection_id b}
                    :model/Action {in-c :id} {:name "In C" :type :query :collection_id c}]
       (testing "an action of another type in a read-only folder is read-only too, as that folder's content"
         (mt/with-test-user :crowberto
           (is (= {in-b false in-c true}
                  (into {} (map (juxt :id :can_write))
                        (t2/hydrate (t2/select :model/Action :id [:in [in-b in-c]]) :can_write))))))))))

(deftest folder-writable-again-test
  (do-with-folders!
   (fn [{:keys [a b action]}]
     (testing "a folder is writable again once an import archives its HTTP action"
       (actions.models/update-actions! [{:id action :archived true}] {:writer :import})
       (is (true? (can-write? a)))
       (is (true? (can-write? b))))
     (testing "read-only once an import restores it"
       (actions.models/update-actions! [{:id action :archived false}] {:writer :import})
       (is (false? (can-write? a))))
     (testing "and writable again once an import deletes it"
       (actions.models/delete-actions! [action])
       (is (true? (can-write? a)))
       (is (true? (can-write? b)))))))

(deftest pull-moves-a-read-only-folder-test
  (do-with-folders!
   (fn [{:keys [a b c]}]
     (testing "an import renames a read-only folder and moves it into another folder"
       (collection/update-collections! [{:id a :name "Renamed" :location (str "/" c "/")}] {:writer :import})
       (is (=? {:name "Renamed" :location (str "/" c "/")} (t2/select-one :model/Collection :id a)))
       (is (= (str "/" c "/" a "/") (t2/select-one-fn :location :model/Collection :id b)))
       (testing "which makes the folder it moved into read-only"
         (is (false? (can-write? c))))))))

(deftest read-only-folders-statement-count-test
  (testing "hydrating can_write on folders runs as many statements for 1 as for 10"
    (do-with-folders!
     (fn [{:keys [b]}]
       (mt/with-model-cleanup [:model/Collection]
         (let [folders (into [(t2/select-one :model/Collection :id b)]
                             (t2/insert-returning-instances! :model/Collection
                                                             (for [i (range 9)]
                                                               {:namespace "data-actions" :name (str "F" i)})))]
           (doseq [user [:crowberto :rasta]]
             (testing user
               (let [counted (fn [n]
                               (events.tu/statement-count!
                                #(mt/with-test-user user
                                   (doall (t2/hydrate (vec (take n folders)) :can_write)))))]
                 (counted 1)
                 (is (= (counted 1) (counted 10))))))))))))

(deftest card-write-check-reads-no-folders-test
  (testing "a card's write check runs as many statements whether its user writes the card's collection or not: it
           never reads which data actions folders hold an HTTP action"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {writable :id} {}
                     :model/Collection {other :id}    {}
                     :model/Card       writable-card  {:collection_id writable}
                     :model/Card       other-card     {:collection_id other}]
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) writable)
        (let [can-write? #(mt/with-test-user :rasta (:can_write (t2/hydrate % :can_write)))
              counted    #(events.tu/statement-count! (partial can-write? %))]
          (is (= [true false] (map can-write? [writable-card other-card])))
          (is (= (counted other-card) (counted writable-card))))))))
