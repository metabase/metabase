(ns metabase.revisions.specs.card-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.revisions.specs.card-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.revisions.init]
   [metabase.revisions.models.revision :as revision]
   [metabase.revisions.spec :as revisions.spec]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(comment metabase.revisions.init/keep-me)

(defn- diff-strings
  "The `revision/describe` of `o1` and `o2`, naming the Collections and Dashboards they reference."
  [model o1 o2]
  (revision/describe model o1 o2 (revision/readable-names (filterv some? [o1 o2]))))

(deftest ^:parallel diff-cards-str-test
  (are [x y expected] (= expected
                         (u/build-sentence (diff-strings :model/Card x y)))
    {:name        "Diff Test"
     :description nil}
    {:name        "Diff Test Changed"
     :description "foobar"}
    "added a description and renamed it from \"Diff Test\" to \"Diff Test Changed\"."

    {:name "Apple"}
    {:name "Next"}
    "renamed this Card from \"Apple\" to \"Next\"."

    {:display :table}
    {:display :pie}
    "changed the display from table to pie."

    {:name        "Diff Test"
     :description nil}
    {:name        "Diff Test changed"
     :description "New description"}
    "added a description and renamed it from \"Diff Test\" to \"Diff Test changed\"."))

;; Regression test for https://github.com/metabase/metabase/issues/73681
(deftest diff-cards-str-deleted-collection-test
  (mt/initialize-if-needed! :db)
  (testing "When a collection referenced in a revision has been deleted, the description should not show 'null'"
    (let [deleted-coll-id 99999]
      (are [x y expected] (= expected
                             (u/build-sentence (diff-strings :model/Card x y)))
        ;; moved from nil (root) to a now-deleted collection
        {:name "Apple"}
        {:name          "Apple"
         :collection_id deleted-coll-id}
        (str "moved this Card to #" deleted-coll-id ".")

        ;; moved from a now-deleted collection back to root: should show ID, not "null"
        {:name          "Apple"
         :collection_id deleted-coll-id}
        {:name "Apple"}
        (str "moved this Card from #" deleted-coll-id " to Our analytics.")))))

(deftest ^:parallel diff-cards-str-update-collection--test
  (mt/with-temp
    [:model/Collection {coll-id-1 :id} {:name "Old collection"}
     :model/Collection {coll-id-2 :id} {:name "New collection"}]
    (mt/with-test-user :crowberto
      (are [x y expected] (= expected
                             (u/build-sentence (diff-strings :model/Card x y)))

        {:name "Apple"}
        {:name          "Apple"
         :collection_id coll-id-2}
        "moved this Card to New collection."

        {:name        "Diff Test"
         :description nil}
        {:name        "Diff Test changed"
         :description "New description"}
        "added a description and renamed it from \"Diff Test\" to \"Diff Test changed\"."

        {:name          "Apple"
         :collection_id coll-id-1}
        {:name          "Apple"
         :collection_id coll-id-2}
        "moved this Card from Old collection to New collection."))))

(defn- create-card-revision!
  "Fetch the latest version of a Dashboard and save a revision entry for it. Returns the fetched Dashboard."
  [card-id is-creation?]
  (revisions.tu/push-revision!
   {:object       (t2/select-one :model/Card :id card-id)
    :entity       :model/Card
    :id           card-id
    :user-id      (mt/user->id :crowberto)
    :is-creation? is-creation?}))

(deftest record-revision-and-description-completeness-test
  (mt/with-temp
    [:model/Database   db   {:name "random db"}
     :model/Dashboard  dashboard {:name "dashboard"}
     :model/Card       base-card {}
     :model/Card       card {:name                "A Card"
                             :description         "An important card"
                             :collection_position 0
                             :cache_ttl           1000
                             :archived            false
                             :parameters          [{:name       "Category Name"
                                                    :slug       "category_name"
                                                    :id         "_CATEGORY_NAME_"
                                                    :type       "category"}]}
     :model/Collection coll {:name "A collection"}]
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (let [columns     (disj (set (revisions.spec/tracked-columns :model/Card))
                              ;; we only record result metadata for models, so we'll test that seperately
                              :result_metadata :result_metadata_overrides)
            update-col  (fn [col value]
                          (cond
                            (= col :collection_id)     (:id coll)
                            (= col :parameters)        (cons {:name "Category ID"
                                                              :slug "category_id"
                                                              :id   "_CATEGORY_ID_"
                                                              :type "number"}
                                                             value)
                            (= col :display)           :pie
                            (= col :made_public_by_id) (mt/user->id :crowberto)
                            (= col :embedding_params)  {:category_name "locked"}
                            (= col :embedding_type)    "static-legacy"
                            (= col :public_uuid)       (str (random-uuid))
                            (= col :table_id)          (mt/id :venues)
                            (= col :source_card_id)    (:id base-card)
                            (= col :database_id)       (:id db)
                            (= col :dashboard_id)      (:id dashboard)
                            (= col :query_type)        :native
                            (= col :type)              "model"
                            (= col :dataset_query)     (mt/mbql-query users)
                            (= col :visualization_settings) {:text "now it's a text card"}
                            (int? value)               (inc value)
                            (boolean? value)           (not value)
                            (string? value)            (str value "_changed")))]
        (doseq [col columns]
          (let [before  (select-keys card [col])
                changes {col (update-col col (get card col))}]
            ;; we'll automatically delete old revisions if we have more than [[revision/max-revisions]]
            ;; revisions for an instance, so let's clear everything to make it easier to test
            (t2/delete! :model/Revision :model "Card" :model_id (:id card))
            (t2/update! :model/Card :id (:id card) changes)
            (create-card-revision! (:id card) false)
            (testing (format "we should track when %s changes" col)
              (is (= 1 (t2/count :model/Revision :model "Card" :model_id (:id card)))))
            (when-not (#{;; these columns are expected to not have a description because it's always
                         ;; comes with a dataset_query changes
                         :table_id :database_id :query_type :source_card_id
                         ;; we don't need a description for made_public_by_id because whenever this field changes
                         ;; public_uuid will change and we have a description for it.
                         :made_public_by_id
                         ;; similarly, we don't need a description for `archived_directly` because whenever
                         ;; this field changes `archived` will also change and we have a description for that.
                         :archived_directly
                         ;; we don't expect a description for this column because it should never change
                         ;; once created by the migration
                         :dataset_query_metrics_v2_migration_backup}
                       col)
              (testing (format "we should have a revision description for %s" col)
                (let [diff-strings (diff-strings
                                    ;; TODO -- huh? Shouldn't this be testing against `:model/Card` here???
                                    :model/Dashboard
                                    before
                                    changes)]
                  (is (seq diff-strings))
                  (is (u/build-sentence diff-strings)))))))))))

(deftest record-revision-and-description-completeness-test-2
  ;; test tracking result_metadata for models
  (let [card-info (mt/card-with-source-metadata-for-query
                   (mt/mbql-query venues))]
    (mt/with-temp
      [:model/Card card card-info]
      (let [before  (select-keys card [:result_metadata])
            changes (update before :result_metadata drop-last)]
        (t2/update! :model/Card :id (:id card) changes)
        (create-card-revision! (:id card) false)
        (testing "we should track when :result_metadata changes on model"
          (is (= 1 (t2/count :model/Revision :model "Card" :model_id (:id card)))))
        (testing "we should have a revision description for :result_metadata on model"
          (is (some? (u/build-sentence
                      (diff-strings
                       :model/Dashboard
                       before
                       changes)))))))))

(deftest card-revision-excludes-metabot-origin-test
  (testing "the Metabot origin columns are not captured in revisions, so reverting can never write back a stale conversation id"
    (mt/with-temp [:model/Card card {:metabot_chart_id "chart-1"}]
      (let [serialized (revision/snapshot :model/Card card)]
        (is (not (contains? serialized :metabot_chart_id)))
        (is (not (contains? serialized :metabot_conversation_id)))))))

(deftest revert-to-revision-without-result-metadata-overrides-test
  (testing "a revert to a revision that does not have the overrides of a model makes them unknown"
    (mt/with-temp [:model/Card {card-id :id} {:type          :model
                                              :dataset_query (let [mp (mt/metadata-provider)]
                                                               (lib/query mp (lib.metadata/table mp (mt/id :venues))))}]
      (let [snapshot    (dissoc (revision/snapshot :model/Card (t2/select-one :model/Card :id card-id))
                                :result_metadata_overrides)
            revision-id (t2/insert-returning-pk! :model/Revision {:model    "Card"
                                                                  :model_id card-id
                                                                  :user_id  (mt/user->id :rasta)
                                                                  :object   snapshot})]
        (t2/update! :model/Card :id card-id {:result_metadata_overrides {"NAME" {:display_name "Venue"}}})
        (revision/revert! {:entity      :model/Card
                           :id          card-id
                           :user-id     (mt/user->id :crowberto)
                           :revision-id revision-id})
        (is (nil? (t2/select-one-fn :result_metadata_overrides :model/Card :id card-id)))))))

(deftest revert-to-revision-holding-card-schema-test
  (testing "a revision recorded while Cards had `card_schema` holds it, and still reads and reverts"
    (mt/with-temp [:model/Card {card-id :id} {:name          "Test Card"
                                              :dataset_query (let [mp (mt/metadata-provider)]
                                                               (lib/query mp (lib.metadata/table mp (mt/id :venues))))
                                              :display       :table}]
      (let [old-snapshot (assoc (revision/snapshot :model/Card (t2/select-one :model/Card :id card-id))
                                :card_schema 22)
            revision-id  (t2/insert-returning-pk! :model/Revision {:model    "Card"
                                                                   :model_id card-id
                                                                   :user_id  (mt/user->id :rasta)
                                                                   :object   old-snapshot
                                                                   :message  "Recorded with card_schema"})]
        (t2/update! :model/Card :id card-id {:name "Renamed"})
        (testing "the revisions list reads it"
          (is (= "Recorded with card_schema"
                 (:message (m/find-first #(= revision-id (:id %)) (revision/revisions+details :model/Card card-id))))))
        (testing "a revert to it restores the card and writes no card_schema"
          (revision/revert! {:entity      :model/Card
                             :id          card-id
                             :user-id     (mt/user->id :crowberto)
                             :revision-id revision-id})
          (is (= "Test Card" (t2/select-one-fn :name :model/Card :id card-id)))
          (is (= 24 (t2/select-one-fn :card_schema_for_downgrade (t2/table-name :model/Card) :id card-id))))))))
