(ns metabase-enterprise.data-apps.models.data-app-action-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.models.data-app-action :as data-app-action]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest only-data-actions-can-be-opted-in-to-test
  (mt/with-temp [:model/Collection {actions-id :id} {:namespace :data-actions}
                 :model/Collection {own-id :id}     {:namespace :data-apps}
                 :model/DataApp    {app-id :id}     {:resource_collection_id own-id}
                 :model/Card       {model-id :id}   {:type :model}
                 :model/Action     {nested-id :id}  {:type :implicit :name "Nested" :collection_id actions-id}
                 :model/Action     {root-id :id}    {:type :implicit :name "Root"}
                 :model/Action     {app-own-id :id} {:type :implicit :name "App" :collection_id own-id}
                 :model/Action     {of-model-id :id} {:type :implicit :name "Model" :model_id model-id}]
    (let [create! (fn [& action-ids]
                    (data-app-action/create-data-app-actions!
                     (for [id action-ids] {:data_app_id app-id :action_id id})))]
      (testing "an action of an app's collection or of a model is refused, with all those next to it"
        (doseq [id [app-own-id of-model-id]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can opt in only to data actions"
                                (create! nested-id id)))
          (is (not (t2/exists? :model/DataAppAction :data_app_id app-id)))))
      (testing "an action in a data actions collection or in the root is taken"
        (create! nested-id root-id)
        (is (= #{nested-id root-id} (t2/select-fn-set :action_id :model/DataAppAction :data_app_id app-id)))))))

(deftest import-replaces-opted-in-actions-test
  (mt/with-temp [:model/Collection {own-id :id}    {:namespace :data-apps}
                 :model/DataApp    {app-id :id}    {:resource_collection_id own-id :version 1}
                 :model/Action     {first-id :id}  {:type :implicit :name "First" :entity_id "z_action_000000000001"}
                 :model/Action     {second-id :id} {:type :implicit :name "Second" :entity_id "a_action_000000000002"}
                 :model/DataAppAction {row-id :id} {:data_app_id app-id :action_id first-id}]
    (let [export   #(first (serialization/export-batch :model/DataApp [(t2/select-one :model/DataApp :id app-id)]))
          refs     #(mapv :action_id (:allowed_actions (export)))
          import!  (fn [& refs]
                     (serialization/load :model/DataApp [(assoc (export) :allowed_actions (mapv #(hash-map :action_id %) refs))]))
          opted-in #(t2/select-fn-set :action_id :model/DataAppAction :data_app_id app-id)]
      (is (= ["z_action_000000000001"] (refs)))
      (testing "adding an action keeps the row of the other"
        (import! "z_action_000000000001" "a_action_000000000002")
        (is (= #{first-id second-id} (opted-in)))
        (is (= row-id (t2/select-one-pk :model/DataAppAction :data_app_id app-id :action_id first-id))))
      (testing "the export lists the actions by entity id, in whatever order they were added"
        (is (= ["a_action_000000000002" "z_action_000000000001"] (refs))))
      (testing "an action left out of the file is no longer opted in to"
        (import! "a_action_000000000002")
        (is (= #{second-id} (opted-in)))
        (import!)
        (is (empty? (opted-in)))))))
