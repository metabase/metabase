(ns metabase.serialization.normalize-test
  (:require
   [clojure.test :refer :all]
   [metabase.serialization.core :as serialization]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private serialized-parent
  {:serdes/meta [{:model "Collection"}] :entity_id (u/generate-nano-id) :name "Normalized parent"})

(def ^:private serialized-child
  {:serdes/meta [{:model "Collection"}]
   :entity_id   (u/generate-nano-id)
   :name        "Normalized child"
   :parent_id   (:entity_id serialized-parent)})

(defn- normalize-all [entities]
  (serialization/normalize-all (map serialization/key-of entities)
                               (partial mapv (into {} (map (juxt serialization/key-of identity)) entities))))

(deftest normalize-all-test
  (let [result (normalize-all [serialized-child serialized-parent])]
    (testing "returns the entities an export writes once the entities are imported, with the columns the import derives"
      (is (=? {:entities [[["collections" "main" "normalized_parent"]
                           {:entity_id (:entity_id serialized-parent) :slug "normalized_parent"}]
                          [["collections" "main" "normalized_parent" "normalized_child"]
                           {:entity_id (:entity_id serialized-child)
                            :slug      "normalized_child"
                            :parent_id (:entity_id serialized-parent)}]]
               :errors   []}
              (update result :entities #(sort-by (comp count first) %)))))
    (testing "imports nothing"
      (is (not (t2/exists? :model/Collection
                           :entity_id [:in (map :entity_id [serialized-parent serialized-child])]))))))

(defn- normalized
  "The normalized entity with the `entity-id` among the normalized `entities`, which all load."
  [entities entity-id]
  (let [{normalized-entities :entities, :keys [errors]} (normalize-all entities)]
    (is (= [] errors))
    (some (fn [[_resolved entity]] (when (= entity-id (:entity_id entity)) entity)) normalized-entities)))

(def ^:private serialized-metric
  {:serdes/meta   [{:model "Card"}]
   :entity_id     (u/generate-nano-id)
   :name          "Normalized metric"
   :type          "metric"
   :creator_id    "user@example.com"
   :database_id   "Normalized database"
   :dataset_query {:lib/type "mbql/query"
                   :database "Normalized database"
                   :stages   [{:lib/type     "mbql.stage/mbql"
                               :source-table ["Normalized database" nil "orders"]
                               :aggregation  [["count" {}]]}]}})

(deftest normalize-all-load-error-test
  (testing "returns the load error of each entity that fails to load, and the others exported"
    (let [metric (assoc serialized-metric :dimensions [{:id (str (random-uuid))}])
          result (normalize-all [metric serialized-parent])]
      (is (=? {:entities [[["collections" "main" "normalized_parent"] {:entity_id (:entity_id serialized-parent)}]]
               :errors   [#(and (serialization/load-error? %)
                                (= {:model :model/Card :id (:entity_id metric)}
                                   (select-keys (ex-data %) [:model :id])))]}
              result)))))

(deftest normalize-all-missing-reference-test
  (testing "an entity keeps a reference to content that is not among the entities"
    (is (=? {:parent_id (:entity_id serialized-parent)}
            (normalized [serialized-child] (:entity_id serialized-child))))))

(deftest normalize-all-collection-inheritance-test
  (testing "a Collection gets the namespace of its parent"
    (is (=? {:namespace :snippets}
            (normalized [(assoc serialized-parent :namespace "snippets") serialized-child]
                        (:entity_id serialized-child))))))

(deftest normalize-all-timeline-event-icon-test
  (testing "a TimelineEvent without an icon gets the icon of its Timeline"
    (let [timeline {:serdes/meta [{:model "Timeline"}]
                    :entity_id   (u/generate-nano-id)
                    :name        "Normalized timeline"
                    :icon        "cake"
                    :default     false
                    :creator_id  "user@example.com"
                    :events      [{:entity_id    (u/generate-nano-id)
                                   :name         "Normalized event"
                                   :timestamp    "2026-01-01T00:00:00Z"
                                   :timezone     "UTC"
                                   :time_matters false
                                   :creator_id   "user@example.com"}]}]
      (is (=? {:events [{:name "Normalized event" :icon "cake"}]}
              (normalized [timeline] (:entity_id timeline)))))))

(deftest normalize-all-snippet-template-tags-test
  (testing "a NativeQuerySnippet gets the template tags of its content, which refer to the other snippets"
    (let [inner {:serdes/meta [{:model "NativeQuerySnippet"}]
                 :entity_id   (u/generate-nano-id)
                 :name        "inner"
                 :content     "total > 10"
                 :creator_id  "user@example.com"}
          outer {:serdes/meta [{:model "NativeQuerySnippet"}]
                 :entity_id   (u/generate-nano-id)
                 :name        "outer"
                 :content     "{{snippet: inner}} AND id = {{id}}"
                 :creator_id  "user@example.com"}]
      (is (=? {:template_tags {"snippet: inner" {:type :snippet :snippet-id (:entity_id inner)}
                               "id"             {:type :text}}}
              (normalized [outer inner] (:entity_id outer)))))))

(deftest normalize-all-dashboard-question-collection-test
  (testing "a question of a Dashboard gets the collection of the Dashboard"
    (let [dashboard {:serdes/meta   [{:model "Dashboard"}]
                     :entity_id     (u/generate-nano-id)
                     :name          "Normalized dashboard"
                     :collection_id (:entity_id serialized-parent)
                     :creator_id    "user@example.com"}
          question  (assoc serialized-metric :type "question" :dashboard_id (:entity_id dashboard))]
      (is (=? {:collection_id (:entity_id serialized-parent)}
              (normalized [serialized-parent dashboard question] (:entity_id question)))))))

(deftest normalize-all-metabot-prompt-model-test
  (testing "a MetabotPrompt gets the type of its Card as its model"
    (let [metabot {:serdes/meta [{:model "Metabot"}]
                   :entity_id   (u/generate-nano-id)
                   :name        "Normalized metabot"
                   :prompts     [{:entity_id (u/generate-nano-id)
                                  :prompt    "How many orders?"
                                  :model     "model"
                                  :card_id   (:entity_id serialized-metric)}]}]
      (is (=? {:prompts [{:model :metric}]}
              (normalized [serialized-metric metabot] (:entity_id metabot)))))))
