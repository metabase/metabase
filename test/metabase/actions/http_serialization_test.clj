(ns metabase.actions.http-serialization-test
  (:require
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(defn- fixture
  "The entity of the file `file-name` in the `actions/` folder of the test backend, an HTTP action as git holds it,
  `request_discount.yaml` by default."
  ([]
   (fixture "request_discount.yaml"))
  ([file-name]
   (yaml/parse-string (slurp (io/resource (str "http_actions/" file-name))))))

(def ^:private fixtures
  "The file name, definition key and entity id of an HTTP action of each type in the test backend."
  [["request_discount.yaml" :http_action "2cfpNUk0Pb5sItOz4jVAg"]
   ["file_bug_report.yaml" :http_action_provider "j6IrggZQ45BQ5XHii-ugP"]])

(defn- import!
  "Imports the Action `entity` into the app DB, returning its row."
  [entity]
  (t2/select-one :model/Action :id (:id (first (serialization/load :model/Action [entity])))))

(defn- export
  "The entity the Action with `id` exports to."
  [id]
  (u/rfirst (serialization/export :model/Action (t2/select :model/Action :id id))))

(defn- yaml-of
  "The text of the YAML file of `entity`, with its keys sorted."
  [entity]
  (yaml/generate-string (walk/postwalk #(cond->> % (map? %) (into (sorted-map-by (fn [a b] (compare (str a) (str b))))))
                                       (serialization/storable entity))
                        {:dumper-options {:flow-style :block :split-lines false}}))

(deftest export-shape-test
  (mt/with-model-cleanup [:model/Action]
    (doseq [[file-name k] fixtures
            :let [entity   (fixture file-name)
                  exported (export (:id (import! entity)))]]
      (testing (str file-name ": an HTTP action exports its name, description, entity id, type and definition, and "
                    "nothing else")
        (is (= #{:name :description :entity_id :type k :serdes/meta} (set (keys exported))))
        (is (= (get entity k) (get exported k)))))))

(deftest creator-not-exported-test
  (mt/with-model-cleanup [:model/Action]
    (let [{:keys [id]} (import! (fixture))]
      (t2/update! :model/Action :id id {:creator_id (mt/user->id :crowberto)})
      (testing "an HTTP action created by a user exports without its creator"
        (is (not (contains? (export id) :creator_id))))
      (testing "an HTTP action file without a creator imports with none"
        (import! (fixture))
        (is (nil? (t2/select-one-fn :creator_id :model/Action :id id)))))))

(deftest creator-import-test
  (mt/with-model-cleanup [:model/Action :model/User]
    (testing "the creator in an HTTP action file is ignored: no user is looked up or created, and the action has none"
      (let [{:keys [id]} (import! (assoc (fixture) :creator_id "nobody@example.com"))]
        (is (nil? (t2/select-one-fn :creator_id :model/Action :id id)))
        (is (not (t2/exists? :model/User :email "nobody@example.com")))))
    (testing "the file of another type of action imports its creator"
      (let [{:keys [id]} (import! {:serdes/meta [{:model "Action"}]
                                   :name        "Table action"
                                   :type        "implicit"
                                   :entity_id   "kkkkkkkkkkkkkkkkkkkkk"
                                   :creator_id  "rasta@metabase.com"
                                   :implicit    [{:kind "row/create" :table_id [(:name (mt/db)) "PUBLIC" "VENUES"]}]})]
        (is (= (mt/user->id :rasta) (t2/select-one-fn :creator_id :model/Action :id id)))))))

(deftest storage-path-test
  (mt/with-model-cleanup [:model/Action]
    (doseq [[file-name _ eid] fixtures
            :let [entity (fixture file-name)]]
      (testing (str file-name ": an HTTP action is stored in the top-level actions folder, named after its name")
        (is (= [[{:label "actions"} {:label (:name entity) :key eid}]]
               (serialization/batch-storage-paths [(export (:id (import! entity)))])))))))

(defn- unchanged-yaml
  "The YAML files of a model action and of a table action in a data actions folder on the Database named `db-name`, as
  exports wrote them before HTTP actions."
  [db-name]
  [(str "creator_id: crowberto@metabase.com\n"
        "entity_id: iiiiiiiiiiiiiiiiiiiii\n"
        "implicit:\n"
        "- kind: row/update\n"
        "model_id: mmmmmmmmmmmmmmmmmmmmm\n"
        "name: Implicit action\n"
        "query: []\n"
        "serdes/meta:\n"
        "- model: Action\n"
        "type: implicit\n")
   (str "collection_id: ccccccccccccccccccccc\n"
        "creator_id: rasta@metabase.com\n"
        "description: Creates a venue\n"
        "entity_id: jjjjjjjjjjjjjjjjjjjjj\n"
        "implicit:\n"
        "- kind: row/create\n"
        "  table_id:\n"
        "  - " db-name "\n"
        "  - PUBLIC\n"
        "  - VENUES\n"
        "name: Table action\n"
        "parameters:\n"
        "- id: name\n"
        "  slug: name\n"
        "  target:\n"
        "  - variable\n"
        "  - - template-tag\n"
        "    - name\n"
        "  type: string/=\n"
        "query: []\n"
        "serdes/meta:\n"
        "- model: Action\n"
        "type: implicit\n"
        "visualization_settings:\n"
        "  name: Create venue\n")])

(deftest implicit-export-unchanged-test
  (let [eid #(apply str (repeat 21 %))
        mp  (mt/metadata-provider)]
    (mt/with-temp [:model/Card           {model-id :id}      {:type          :model
                                                              :entity_id     (eid \m)
                                                              :name          "Model"
                                                              :table_id      (mt/id :venues)
                                                              :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                   :model/Action         {model-action :id}  {:type       :implicit
                                                              :entity_id  (eid \i)
                                                              :name       "Implicit action"
                                                              :model_id   model-id
                                                              :creator_id (mt/user->id :crowberto)}
                   :model/ImplicitAction _                   {:action_id model-action :kind "row/update"}
                   :model/Collection     {coll-id :id}       {:name "Actions folder" :namespace "data-actions" :entity_id (eid \c)}
                   :model/Action         {table-action :id}  {:type                   :implicit
                                                              :entity_id              (eid \j)
                                                              :name                   "Table action"
                                                              :description            "Creates a venue"
                                                              :collection_id          coll-id
                                                              :creator_id             (mt/user->id :rasta)
                                                              :parameters             [{:id     "name"
                                                                                        :slug   "name"
                                                                                        :type   :string/=
                                                                                        :target [:variable [:template-tag "name"]]}]
                                                              :visualization_settings {:name "Create venue"}}
                   :model/ImplicitAction _                   {:action_id table-action
                                                              :kind      "row/create"
                                                              :table_id  (mt/id :venues)}]
      (testing "implicit actions export the same files as before HTTP actions"
        (is (= (unchanged-yaml (:name (mt/db)))
               (mapv (comp yaml-of export) [model-action table-action])))))))

(deftest import-round-trip-test
  (mt/with-model-cleanup [:model/Action]
    (let [{:keys [id] :as imported} (import! (fixture))
          exported                  (export id)]
      (testing "importing what an HTTP action exports leaves it as it is"
        (is (= imported (import! exported)))
        (is (= exported (export id)))))))
