(ns metabase-enterprise.data-testing.revision-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.action-test :as data-testing.models.action-test]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.models.segment-test :as data-testing.models.segment-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.tu]
   [metabase.revisions.core :as revisions]
   [metabase.revisions.events]
   [metabase.revisions.models.revision :as revision]
   [metabase.revisions.models.revision.diff :as revision.diff]
   [metabase.revisions.test-util :as revisions.tu]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private saved-test-defaults
  "The columns a saved test gets unless a test gives them."
  {:name "Test" :inputs [] :expectations []})

(def ^:private one-input
  [{:table   {:schema "public" :name "people"}
    :format  :rows
    :columns [{:name "id" :cast_type "INTEGER"}]
    :rows    [{"id" 1}]}])

(def ^:private one-expectation
  [{:type :empty :name "none" :sql "SELECT 1 WHERE 1 = 0"}])

(def ^:private revertible
  "Inputs and expectations that an edit, and so a revert, accepts for a subject reading only `id` of Postgres's people table."
  {:inputs one-input :expectations one-expectation})

(defn- id-card
  "Card attributes for an MBQL card selecting `id` from the people table."
  []
  (let [mp (mt/metadata-provider)]
    {:dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                        (lib/with-fields [(lib.metadata/field mp (mt/id :people :id))]))}))

(defn- transform-test!
  "A transform test with `props` created through its write function, by rasta unless `props` says otherwise."
  [props]
  (first (data-testing.models/create-transform-tests! [(merge saved-test-defaults {:creator_id (mt/user->id :rasta)} props)])))

(defn- card-test!
  "A card test with `props` created through its write function, by rasta unless `props` says otherwise."
  [props]
  (first (data-testing.models.card-test/create-card-tests! [(merge saved-test-defaults {:creator_id (mt/user->id :rasta)} props)])))

(deftest transform-test-revision-serialization-test
  (let [transform-test (t2/instance :model/TransformTest
                                    {:id           1
                                     :entity_id    "test-entity-id"
                                     :transform_id 2
                                     :creator_id   3
                                     :name         "No nulls"
                                     :description  "Checks the output"
                                     :inputs       []
                                     :expectations []
                                     :created_at   :not-revisioned
                                     :updated_at   :not-revisioned})]
    (is (= {:transform_id 2
            :name         "No nulls"
            :description  "Checks the output"
            :inputs       []
            :expectations []}
           (revisions/snapshot :model/TransformTest transform-test)))))

(deftest transform-test-create-and-update-revisions-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Transform {transform-id :id} {}]
      (let [{transform-test-id :id} (transform-test! {:transform_id transform-id
                                                      :creator_id   (mt/user->id :crowberto)
                                                      :name         "Original"})]
        (testing "creation records the initial revision"
          (let [[creation] (revisions/revisions :model/TransformTest transform-test-id)]
            (is (true? (:is_creation creation)))
            (is (= "Original" (get-in creation [:object :name])))
            (is (= (mt/user->id :crowberto) (:user_id creation)))))
        (testing "an update records the changed editable fields"
          (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
          (let [[updated creation] (revisions/revisions :model/TransformTest transform-test-id)]
            (is (= "Renamed" (get-in updated [:object :name])))
            (is (false? (:is_creation updated)))
            (is (= "Original" (get-in creation [:object :name])))))))))

(deftest transform-test-revision-revert-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)]
            (let [{transform-test-id :id} (transform-test! (merge revertible {:transform_id transform-id
                                                                              :name         "Original"}))]
              (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
              (let [creation (last (revisions/revisions :model/TransformTest transform-test-id))]
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity      "transform-test"
                                       :id          transform-test-id
                                       :revision_id (:id creation)})
                (testing "the saved test is restored"
                  (is (= "Original" (t2/select-one-fn :name :model/TransformTest :id transform-test-id))))
                (testing "the reversion is the one revision that the revert records"
                  (let [[reversion update creation]
                        (revisions/revisions :model/TransformTest transform-test-id)]
                    (is (= 3 (count (revisions/revisions :model/TransformTest transform-test-id))))
                    (is (true? (:is_reversion reversion)))
                    (is (= "Original" (get-in reversion [:object :name])))
                    (is (= "Renamed" (get-in update [:object :name])))
                    (is (true? (:is_creation creation)))))))))))))

(deftest transform-test-revision-revert-restores-now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)]
            (mt/with-model-cleanup [:model/TransformTest]
              (let [{transform-test-id :id} (transform-test! (merge revertible {:transform_id transform-id
                                                                                :now          (t/offset-date-time "2026-10-13T00:00:00Z")}))]
                (data-testing.models/update-transform-tests! [{:id transform-test-id :now nil}])
                (testing "an update of `now` is recorded"
                  (is (= 2 (count (revisions/revisions :model/TransformTest transform-test-id)))))
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity      "transform-test"
                                       :id          transform-test-id
                                       :revision_id (:id (last (revisions/revisions :model/TransformTest transform-test-id)))})
                (testing "a revert restores the moment"
                  (is (= (t/instant "2026-10-13T00:00:00Z")
                         (some-> (t2/select-one-fn :now :model/TransformTest :id transform-test-id) t/instant))))))))))))

(deftest transform-test-runs-are-not-revisioned-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {transform-test-id :id} {:transform_id transform-id}]
      (let [{run-id :id} (data-testing.run-tracking/start-run! :transform transform-test-id (mt/user->id :crowberto))]
        (try
          (data-testing.run-tracking/finish-run! run-id :passed)
          (is (zero? (t2/count :model/Revision :model "DataTestRun" :model_id run-id)))
          (finally
            (t2/delete! :model/DataTestRun :id run-id)))))))

(deftest transform-test-revision-history-api-test
  (testing "GET /api/revision/transform-test/:id describes a rename"
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Transform {transform-id :id} {}]
            (let [{transform-test-id :id} (transform-test! {:transform_id transform-id
                                                            :name         "Original"})]
              (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
              (is (=? [{:is_creation false
                        :description "renamed this Transform test from \"Original\" to \"Renamed\"."}
                       {:is_creation true
                        :description "created this."}]
                      (mt/user-http-request :crowberto :get 200 (str "revision/transform-test/" transform-test-id)))))))))))

(deftest transform-test-revision-vs-current-api-test
  (testing "GET /api/revision/transform-test/:id/:revision-id returns the test a Revision recorded, the test now, and the diff"
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Transform {transform-id :id} {}]
            (let [{transform-test-id :id} (transform-test! {:transform_id transform-id
                                                            :name         "Original"})
                  tested                  (:id (first (revisions/revisions :model/TransformTest transform-test-id)))]
              (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
              (is (=? {:revision {:id tested :object {:name "Original" :transform_id transform-id}}
                       :current  {:name "Renamed" :transform_id transform-id}
                       :diff     {:before {:name "Original"} :after {:name "Renamed"}}}
                      (mt/user-http-request :crowberto :get 200
                                            (format "revision/transform-test/%d/%d" transform-test-id tested)))))))))))

(deftest transform-test-revision-vs-current-api-requires-feature-test
  (testing "GET /api/revision/transform-test/:id/:revision-id is refused without :transforms-testing, as the test's own API is"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Transform {transform-id :id} {}]
          (let [{transform-test-id :id} (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
                                          (transform-test! {:transform_id transform-id
                                                            :name         "Original"
                                                            :expectations [{:type :empty :name "none" :sql "SELECT 'secret-sql'"}]}))
                tested                  (:id (first (revisions/revisions :model/TransformTest transform-test-id)))
                revision-url            (format "revision/transform-test/%d/%d" transform-test-id tested)]
            (testing "control: with the feature, the test's own API and the endpoint answer"
              (mt/with-premium-features #{:transforms-basic :transforms-testing}
                (mt/user-http-request :crowberto :get 200 (str "ee/transform-test/" transform-test-id))
                (is (=? {:revision {:id tested :object {:name "Original"}}}
                        (mt/user-http-request :crowberto :get 200 revision-url)))))
            (mt/with-premium-features #{:transforms-basic}
              (testing "premise: without the feature, the test's own API is refused"
                (mt/assert-has-premium-feature-error
                 "Transforms Testing"
                 (mt/user-http-request :crowberto :get 402 (str "ee/transform-test/" transform-test-id))))
              (testing "the history list still answers, as master pins"
                (mt/user-http-request :crowberto :get 200 (str "revision/transform-test/" transform-test-id)))
              (testing "the endpoint does not serve the stored and current definition"
                (let [{:keys [status body]} (mt/user-http-request-full-response :crowberto :get revision-url)]
                  (is (= 402 status))
                  (is (not (re-find #"secret-sql" (pr-str body)))))))))))))

(deftest revision-vs-current-requires-the-feature-for-every-data-test-entity-test
  (testing "GET /api/revision/:entity/:id/:revision-id answers 402 for each data-test entity without :transforms-testing"
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {:keys [action-id]} {}]
        (let [saved-test {:name "Test" :inputs [] :expectations [{:type :empty :name "none" :sql "SELECT 1"}]}]
          (mt/with-temp [:model/Transform     {transform-id :id}   {}
                         :model/Card          {card-id :id}        {}
                         :model/Segment       {segment-id :id}     (data-testing.test-util/from-google-segment)
                         :model/Measure       {measure-id :id}     (data-testing.test-util/from-google-measure)
                         :model/TransformTest {transform-test :id} (assoc saved-test :transform_id transform-id)
                         :model/CardTest      {card-test :id}      (assoc saved-test :card_id card-id)
                         :model/ActionTest    {action-test :id}    (assoc saved-test :action_id action-id)
                         :model/SegmentTest   {segment-test :id}   (assoc saved-test :segment_id segment-id)
                         :model/MeasureTest   {measure-test :id}   (assoc saved-test :measure_id measure-id)]
            (doseq [[entity model test-id] [["transform-test" :model/TransformTest transform-test]
                                            ["card-test"      :model/CardTest      card-test]
                                            ["action-test"    :model/ActionTest    action-test]
                                            ["segment-test"   :model/SegmentTest   segment-test]
                                            ["measure-test"   :model/MeasureTest   measure-test]]]
              (testing entity
                (revisions.tu/push-revision! {:object       (t2/select-one model :id test-id)
                                              :entity       model
                                              :id           test-id
                                              :user-id      (mt/user->id :crowberto)
                                              :is-creation? true})
                (let [revision-id (:id (first (revisions/revisions model test-id)))
                      url         (format "revision/%s/%d/%d" entity test-id revision-id)]
                  (testing "with the feature, the endpoint answers"
                    (mt/with-premium-features #{:transforms-basic :transforms-testing}
                      (is (=? {:revision {:id revision-id}} (mt/user-http-request :crowberto :get 200 url)))))
                  (testing "without it, the endpoint refuses"
                    (mt/with-premium-features #{:transforms-basic}
                      (mt/assert-has-premium-feature-error
                       "Transforms Testing"
                       (mt/user-http-request :crowberto :get 402 url)))))))))))))

(deftest transform-test-revision-history-without-display-name-api-test
  (testing "GET /api/revision/transform-test/:id loads when the model has no display name"
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Transform {transform-id :id} {}]
            (let [{transform-test-id :id} (transform-test! {:transform_id transform-id
                                                            :name         "Original"})]
              (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
              (mt/with-dynamic-fn-redefs [revision.diff/model-str->i18n-str
                                          (fn [model-str]
                                            (throw (IllegalArgumentException. (str "No matching clause: " model-str))))]
                (mt/with-log-messages-for-level [messages [metabase.revisions.models.revision.diff :warn]]
                  (is (=? [{:is_creation false
                            :description "renamed this TransformTest from \"Original\" to \"Renamed\"."}
                           {:is_creation true
                            :description "created this."}]
                          (mt/user-http-request :crowberto :get 200 (str "revision/transform-test/" transform-test-id))))
                  (is (=? [{:level :warn, :message #".*TransformTest.*"}]
                          (messages))))))))))))

;;; ------------------------------------------------- Card tests -------------------------------------------------

(defn- action-test!
  "An action test with `props` created through its write function, by rasta unless `props` says otherwise."
  [props]
  (first (data-testing.models.action-test/create-action-tests! [(merge saved-test-defaults {:creator_id (mt/user->id :rasta)} props)])))

(defn- update-action-test!
  "Apply `changes` to the action test `id` through its write function."
  [id changes]
  (data-testing.models.action-test/update-action-tests! [(assoc changes :id id)]))

(deftest card-test-revision-serialization-test
  (let [card-test (t2/instance :model/CardTest
                               {:id           1
                                :entity_id    "test-entity-id"
                                :card_id      2
                                :creator_id   3
                                :name         "No nulls"
                                :description  "Checks the output"
                                :inputs       []
                                :expectations []
                                :created_at   :not-revisioned
                                :updated_at   :not-revisioned})]
    (is (= {:card_id      2
            :name         "No nulls"
            :description  "Checks the output"
            :inputs       []
            :expectations []}
           (revisions/snapshot :model/CardTest card-test)))))

(deftest card-test-create-and-update-revisions-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [{card-test-id :id} (card-test! {:card_id    card-id
                                            :creator_id (mt/user->id :crowberto)
                                            :name       "Original"})]
        (testing "creation records the initial revision"
          (let [[creation :as revisions] (revisions/revisions :model/CardTest card-test-id)]
            (is (= 1 (count revisions)))
            (is (=? {:is_creation true
                     :user_id     (mt/user->id :crowberto)
                     :object      {:card_id card-id :name "Original"}}
                    creation))))
        (testing "an update records the changed editable fields"
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
          (let [[updated creation] (revisions/revisions :model/CardTest card-test-id)]
            (is (=? {:is_creation false :object {:name "Renamed"}} updated))
            (is (=? {:is_creation true :object {:name "Original"}} creation))))))))

(deftest card-test-revert-to-a-taken-name-is-refused-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id} (id-card)]
          (let [{card-test-id :id} (card-test! (merge revertible {:card_id card-id :name "Original"}))]
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
            (let [{other-id :id} (card-test! (merge revertible {:card_id card-id :name "Original"}))
                  creation       (last (revisions/revisions :model/CardTest card-test-id))]
              (testing "a revert that gives the test the name another test of the card took since is refused"
                (is (= {:message    (format "This card already has a test named \"Original\", with id %d." other-id)
                        :error-code "card-test.duplicate-name"}
                       (mt/user-http-request :crowberto :post 400 "revision/revert"
                                             {:entity "card-test" :id card-test-id :revision_id (:id creation)})))
                (is (= "Renamed" (t2/select-one-fn :name :model/CardTest :id card-test-id)))))))))))

(deftest transform-test-revert-to-a-taken-name-is-refused-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)]
            (mt/with-model-cleanup [:model/TransformTest]
              (let [{test-id :id} (transform-test! (merge revertible {:transform_id transform-id :name "Original"}))]
                (data-testing.models/update-transform-tests! [{:id test-id :name "Renamed"}])
                (let [{other-id :id} (transform-test! (merge revertible {:transform_id transform-id :name "Original"}))
                      creation       (last (revisions/revisions :model/TransformTest test-id))]
                  (testing "a revert that gives the test the name another test of the transform took since is refused"
                    (is (= {:message    (format "This transform already has a test named \"Original\", with id %d." other-id)
                            :error-code "transform-test.duplicate-name"}
                           (mt/user-http-request :crowberto :post 400 "revision/revert"
                                                 {:entity "transform-test" :id test-id :revision_id (:id creation)})))
                    (is (= "Renamed" (t2/select-one-fn :name :model/TransformTest :id test-id)))))))))))))

(deftest segment-test-revert-to-a-taken-name-is-refused-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")]
          (mt/with-model-cleanup [:model/SegmentTest]
            (let [segment-test! #(first (data-testing.models.segment-test/create-segment-tests!
                                         [(merge saved-test-defaults revertible {:segment_id segment-id
                                                                                 :creator_id (mt/user->id :crowberto)
                                                                                 :name       %})]))
                  {test-id :id} (segment-test! "Original")]
              (data-testing.models.segment-test/update-segment-tests! [{:id test-id :name "Renamed"}])
              (let [{other-id :id} (segment-test! "Original")
                    creation       (last (revisions/revisions :model/SegmentTest test-id))]
                (testing "a revert that gives the test the name another test of the segment took since is refused"
                  (is (= {:message    (format "This segment already has a test named \"Original\", with id %d." other-id)
                          :error-code "segment-test.duplicate-name"}
                         (mt/user-http-request :crowberto :post 400 "revision/revert"
                                               {:entity "segment-test" :id test-id :revision_id (:id creation)})))
                  (is (= "Renamed" (t2/select-one-fn :name :model/SegmentTest :id test-id))))))))))))

(deftest measure-test-revert-to-a-taken-name-is-refused-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")]
          (mt/with-model-cleanup [:model/MeasureTest]
            (let [measure-test! #(first (data-testing.models.measure-test/create-measure-tests!
                                         [(merge saved-test-defaults revertible {:measure_id measure-id
                                                                                 :creator_id (mt/user->id :crowberto)
                                                                                 :name       %})]))
                  {test-id :id} (measure-test! "Original")]
              (data-testing.models.measure-test/update-measure-tests! [{:id test-id :name "Renamed"}])
              (let [{other-id :id} (measure-test! "Original")
                    creation       (last (revisions/revisions :model/MeasureTest test-id))]
                (testing "a revert that gives the test the name another test of the measure took since is refused"
                  (is (= {:message    (format "This measure already has a test named \"Original\", with id %d." other-id)
                          :error-code "measure-test.duplicate-name"}
                         (mt/user-http-request :crowberto :post 400 "revision/revert"
                                               {:entity "measure-test" :id test-id :revision_id (:id creation)})))
                  (is (= "Renamed" (t2/select-one-fn :name :model/MeasureTest :id test-id))))))))))))

(deftest card-test-revision-revert-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id} (id-card)]
          (let [{card-test-id :id} (card-test! (merge revertible {:card_id card-id
                                                                  :name    "Original"}))]
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
            (let [creation (last (revisions/revisions :model/CardTest card-test-id))]
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity      "card-test"
                                     :id          card-test-id
                                     :revision_id (:id creation)})
              (testing "the saved test is restored"
                (is (= "Original" (t2/select-one-fn :name :model/CardTest :id card-test-id))))
              (testing "the reversion is the one revision that the revert records"
                (let [[reversion update creation :as all]
                      (revisions/revisions :model/CardTest card-test-id)]
                  (is (= 3 (count all)))
                  (is (=? {:is_reversion true :object {:name "Original"}} reversion))
                  (is (=? {:object {:name "Renamed"}} update))
                  (is (=? {:is_creation true} creation)))))))))))

(deftest card-test-revision-revert-restores-now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Card {card-id :id} (id-card)]
          (mt/with-model-cleanup [:model/CardTest]
            (let [{card-test-id :id} (card-test! (merge revertible {:card_id card-id
                                                                    :now     (t/offset-date-time "2026-10-13T00:00:00Z")}))]
              (data-testing.models.card-test/update-card-tests! [{:id card-test-id :now nil}])
              (testing "an update of `now` is recorded"
                (is (= 2 (count (revisions/revisions :model/CardTest card-test-id))))
                (is (=? {:object {:now nil}} (first (revisions/revisions :model/CardTest card-test-id)))))
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity      "card-test"
                                     :id          card-test-id
                                     :revision_id (:id (last (revisions/revisions :model/CardTest card-test-id)))})
              (testing "a revert restores the moment"
                (is (= (t/instant "2026-10-13T00:00:00Z")
                       (t/instant (t2/select-one-fn :now :model/CardTest :id card-test-id))))))))))))

(deftest card-test-revert-checks-the-reverted-state-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "Reverting a card test to a revision about a card the user may not edit is refused"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {writable :id}  {}
                       :model/Collection {readable :id}  {}
                       :model/Card       {old-card :id}  {:collection_id readable
                                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                       :model/Card       {new-card :id}  {:collection_id writable
                                                          :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable)
          (perms/grant-collection-read-permissions! (perms-group/all-users) readable)
          (mt/with-current-user (mt/user->id :crowberto)
            (let [{card-test-id :id} (card-test! {:card_id old-card})]
              (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id new-card}])
              (let [creation (last (revisions/revisions :model/CardTest card-test-id))]
                (testing "premise: rasta may edit the test as it is now"
                  (mt/with-current-user (mt/user->id :rasta)
                    (is (true? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/CardTest :id card-test-id) :can_write)))))))
                (is (= "You don't have permissions to do that."
                       (mt/user-http-request :rasta :post 403 "revision/revert"
                                             {:entity      "card-test"
                                              :id          card-test-id
                                              :revision_id (:id creation)})))
                (testing "the test still covers the card rasta may edit"
                  (is (= new-card (t2/select-one-fn :card_id :model/CardTest :id card-test-id))))))))))))

(deftest card-test-runs-are-not-revisioned-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [{card-test-id :id} (card-test! {:card_id card-id})]
        (mt/with-log-messages-for-level [messages [metabase.revisions.events :warn]]
          (let [revision-count #(t2/count :model/Revision :model "CardTest" :model_id card-test-id)
                before         (revision-count)
                {run-id :id}   (data-testing.run-tracking/start-run! :card card-test-id (mt/user->id :crowberto))]
            (try
              (data-testing.run-tracking/finish-run! run-id :passed)
              (testing "the run adds no revision to the test"
                (is (= before (revision-count))))
              ;; A run event routed to the card-test revision handler fails there and is only logged.
              (testing "no run event reaches a revision handler"
                (is (= [] (messages))))
              (testing "the test has only its creation revision"
                (is (=? [{:is_creation true}] (revisions/revisions :model/CardTest card-test-id))))
              (finally
                (t2/delete! :model/DataTestRun :id run-id)))))))))

(deftest card-test-revision-history-api-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [{card-test-id :id} (card-test! {:card_id card-id
                                              :name    "Original"})]
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
          (let [expected [{:is_creation false
                           :description "renamed this Card test from \"Original\" to \"Renamed\"."}
                          {:is_creation true
                           :description "created this."}]]
            (testing "GET /api/revision?entity=card-test"
              (is (=? expected
                      (mt/user-http-request :crowberto :get 200 "revision" :entity "card-test" :id card-test-id))))
            (testing "GET /api/revision/card-test/:id"
              (is (=? expected
                      (mt/user-http-request :crowberto :get 200 (str "revision/card-test/" card-test-id)))))
            (testing "a non-admin who can read the card reads the history"
              (is (=? expected
                      (mt/user-http-request :rasta :get 200 (str "revision/card-test/" card-test-id)))))
            (testing "a user who cannot read the card cannot read the history"
              (mt/with-non-admin-groups-no-root-collection-perms
                (mt/with-temp [:model/Collection {coll-id :id} {}]
                  (t2/update! :model/Card :id card-id {:collection_id coll-id})
                  (is (= "You don't have permissions to do that."
                         (mt/user-http-request :rasta :get 403 "revision" :entity "card-test" :id card-test-id))))))))))))

(deftest card-test-revision-history-hides-revisions-about-unreadable-cards-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "A non-admin who may read the test's current card does not see a revision about an older card they may not read"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {readable :id}     {}
                       :model/Collection {hidden :id}       {}
                       :model/Card       {hidden-card :id}  {:collection_id hidden}
                       :model/Card       {visible-card :id} {:collection_id readable}]
          (perms/grant-collection-read-permissions! (perms-group/all-users) readable)
          (mt/with-current-user (mt/user->id :crowberto)
            (let [{card-test-id :id} (card-test! {:card_id hidden-card :name "Hidden name"})]
              (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id visible-card :name "Visible name"}])
              (testing "control: an admin sees both revisions"
                (let [history (mt/user-http-request :crowberto :get 200 (str "revision/card-test/" card-test-id))]
                  (is (= 2 (count history)))
                  (is (re-find #"Hidden name" (pr-str history)))))
              (let [history (mt/user-http-request :rasta :get 200 (str "revision/card-test/" card-test-id))]
                (is (=? [{:is_creation false :diff nil}] history))
                (is (= 1 (count history)))
                (is (not (re-find #"Hidden name" (pr-str history))))))))))))

(deftest card-test-revision-history-after-the-old-card-is-deleted-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing (str "After a card test moves to another card and the old card is deleted, the history loads, and a non-admin "
                  "sees only the revision about the card that exists")
      (mt/with-temp [:model/Card {old-card :id} {}
                     :model/Card {new-card :id} {}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [{card-test-id :id} (card-test! {:card_id old-card :name "On the old card"})]
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id new-card :name "On the new card"}])
            (t2/delete! :model/Card :id old-card)
            (testing "premise: the old card is gone and the test remains"
              (is (not (t2/exists? :model/Card :id old-card)))
              (is (t2/exists? :model/CardTest :id card-test-id)))
            (testing "an admin"
              (testing "GET /api/revision/card-test/:id"
                (is (=? {:status 200 :body [{:is_creation false}]}
                        (mt/user-http-request-full-response :crowberto :get (str "revision/card-test/" card-test-id)))))
              (testing "GET /api/revision?entity=card-test"
                (is (=? {:status 200 :body [{:is_creation false}]}
                        (mt/user-http-request-full-response :crowberto :get "revision"
                                                            :entity "card-test" :id card-test-id)))))
            (testing "a non-admin"
              (let [history (mt/user-http-request :rasta :get 200 (str "revision/card-test/" card-test-id))]
                (is (=? [{:is_creation false}] history))
                (is (= 1 (count history)))
                (is (not (re-find #"On the old card" (pr-str history))))))))))))

(deftest card-test-revert-by-a-user-who-may-edit-both-cards-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (testing "A non-admin who may edit the current and the reverted card reverts a card test"
        (mt/with-non-admin-groups-no-root-collection-perms
          (mt/with-temp [:model/Collection {writable :id} {}
                         :model/Card       {old-card :id} {:collection_id writable
                                                           :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                         :model/Card       {new-card :id} {:collection_id writable
                                                           :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable)
            (mt/with-current-user (mt/user->id :crowberto)
              ;; The cards read no table, so the test needs no input.
              (let [{card-test-id :id} (card-test! {:card_id old-card :expectations one-expectation})]
                (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id new-card}])
                (let [creation (last (revisions/revisions :model/CardTest card-test-id))]
                  (mt/user-http-request :rasta :post 200 "revision/revert"
                                        {:entity      "card-test"
                                         :id          card-test-id
                                         :revision_id (:id creation)})
                  (is (= old-card (t2/select-one-fn :card_id :model/CardTest :id card-test-id))))))))))))

(deftest card-test-revert-without-native-queries-is-refused-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "a user without native queries on the card's database may not revert a card test to another card"
      (mt/with-non-admin-groups-no-root-collection-perms
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                        :perms/create-queries :query-builder}
            (mt/with-temp [:model/Collection {writable :id} {}
                           :model/Card       {old-card :id} (assoc (id-card) :collection_id writable)
                           :model/Card       {new-card :id} (assoc (id-card) :collection_id writable)]
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable)
              (mt/with-current-user (mt/user->id :crowberto)
                (let [{card-test-id :id} (card-test! (assoc revertible :card_id old-card))]
                  (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id new-card}])
                  (let [creation (last (revisions/revisions :model/CardTest card-test-id))]
                    (testing "premise: rasta may edit the test as it is now"
                      (mt/with-current-user (mt/user->id :rasta)
                        (is (true? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/CardTest :id card-test-id)
                                                                       :can_write)))))))
                    (mt/user-http-request :rasta :post 403 "revision/revert"
                                          {:entity      "card-test"
                                           :id          card-test-id
                                           :revision_id (:id creation)})
                    (is (= new-card (t2/select-one-fn :card_id :model/CardTest :id card-test-id)))))))))))))

(defn- check-revert-requires-the-feature
  "Check that a revert of the saved test `test-id` of `model`, the revision entity `entity`, is refused with 402 under
  the premium features `without` and done under `with`, while both history endpoints serve its revisions under both.
  The test's name must be \"Renamed\", its oldest revision \"Original\"."
  [model entity test-id without with]
  (let [creation-id (:id (last (revisions/revisions model test-id)))
        revert      {:entity entity :id test-id :revision_id creation-id}
        history     (fn []
                      (testing "both history endpoints serve the revisions"
                        (is (=? [{:is_creation false} {:is_creation true}]
                                (mt/user-http-request :crowberto :get 200 "revision" :entity entity :id test-id)))
                        (is (=? [{:is_creation false} {:is_creation true}]
                                (mt/user-http-request :crowberto :get 200 (str "revision/" entity "/" test-id))))))]
    (testing (str "without :transforms-testing, a revert of a " entity " is refused")
      (mt/with-premium-features without
        (history)
        (mt/assert-has-premium-feature-error
         "Transforms Testing"
         (mt/user-http-request :crowberto :post 402 "revision/revert" revert)))
      (is (= "Renamed" (t2/select-one-fn :name model :id test-id))))
    (testing (str "with :transforms-testing, a " entity " is reverted")
      (mt/with-premium-features with
        (history)
        (mt/user-http-request :crowberto :post 200 "revision/revert" revert)
        (is (= "Original" (t2/select-one-fn :name model :id test-id)))))))

(deftest transform-test-revert-requires-feature-test
  (mt/test-driver :postgres
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)]
          (let [{transform-test-id :id} (transform-test! (merge revertible {:transform_id transform-id
                                                                            :name         "Original"}))]
            (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
            (check-revert-requires-the-feature :model/TransformTest "transform-test" transform-test-id
                                               #{:transforms-basic} #{:transforms-basic :transforms-testing})))))))

(deftest card-test-revert-requires-feature-test
  (mt/test-driver :postgres
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {card-id :id} (id-card)]
        (let [{card-test-id :id} (card-test! (merge revertible {:card_id card-id
                                                                :name    "Original"}))]
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
          (check-revert-requires-the-feature :model/CardTest "card-test" card-test-id #{} #{:transforms-testing}))))))

(deftest card-test-revert-of-a-test-of-a-card-with-no-query-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "A non-admin who may edit a card with no query may revert the name of its test"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {coll :id}    {}
                       :model/Card       {card-id :id} {:collection_id coll :dataset_query {}}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) coll)
          (mt/with-current-user (mt/user->id :crowberto)
            (let [{card-test-id :id} (card-test! {:card_id card-id :name "Original"})]
              (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
              (let [creation (last (revisions/revisions :model/CardTest card-test-id))
                    body     {:entity "card-test" :id card-test-id :revision_id (:id creation)}]
                (testing "premise: the card has no query and rasta may edit the card"
                  (is (= {} (t2/select-one-fn :dataset_query :model/Card :id card-id)))
                  (mt/with-current-user (mt/user->id :rasta)
                    (is (true? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/Card :id card-id) :can_write)))))))
                (mt/user-http-request :rasta :post 200 "revision/revert" body)
                (is (= "Original" (t2/select-one-fn :name :model/CardTest :id card-test-id)))))))))))

(deftest card-test-revert-without-the-feature-answers-402-and-writes-nothing-test
  (testing "Without :transforms-testing, a revert that passes the checks gets 402 and changes nothing"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {coll :id}    {}
                     :model/Card       {card-id :id} {:collection_id coll}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [{card-test-id :id} (card-test! {:card_id card-id :name "Original"})]
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
            (let [creation-id (:id (last (revisions/revisions :model/CardTest card-test-id)))
                  missing-id  (inc (t2/select-one-fn :id :model/CardTest {:order-by [[:id :desc]]}))
                  history     (fn [id]
                                [[:get "revision" :entity "card-test" :id id]
                                 [:get (str "revision/card-test/" id)]])
                  revert      (fn [id] [:post "revision/revert" {:entity "card-test" :id id :revision_id creation-id}])
                  refusals    (fn [requests]
                                (doseq [[id status] [[card-test-id 403] [missing-id 404]]
                                        [method & args] (requests id)]
                                  (testing (str method " " (first args) " " id)
                                    (apply mt/user-http-request :rasta method status args))))]
              (testing "premise: rasta may not read the test, and the missing id names no test"
                (mt/with-current-user (mt/user->id :rasta)
                  (is (false? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/CardTest :id card-test-id) :can_read))))))
                (is (not (t2/exists? :model/CardTest :id missing-id))))
              (testing "with the feature, the read and write checks refuse rasta"
                (data-testing.test-util/with-test-features #{:transforms-testing}
                  (refusals #(conj (history %) (revert %)))))
              (mt/with-premium-features #{}
                (testing "without the feature, the checks of the test still refuse rasta"
                  (refusals #(conj (history %) (revert %))))
                (testing "without the feature, a revert that passes the checks gets 402"
                  (let [[method & args] (revert card-test-id)]
                    (mt/assert-has-premium-feature-error
                     "Transforms Testing"
                     (apply mt/user-http-request :crowberto method 402 args)))))
              (is (= "Renamed" (t2/select-one-fn :name :model/CardTest :id card-test-id)))
              (is (= 2 (count (revisions/revisions :model/CardTest card-test-id)))))))))))

(deftest card-test-revert-to-a-revision-about-a-deleted-card-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "Reverting a card test to a revision about a deleted card is refused and changes nothing"
      (mt/with-temp [:model/Card {old-card :id} {}
                     :model/Card {new-card :id} {}]
        (mt/with-current-user (mt/user->id :crowberto)
          (let [{card-test-id :id} (card-test! {:card_id old-card :name "On the old card"})]
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id new-card :name "On the new card"}])
            (let [creation (last (revisions/revisions :model/CardTest card-test-id))]
              (t2/delete! :model/Card :id old-card)
              (testing "premise: the revision names the deleted card, and the test remains"
                (is (= old-card (get-in creation [:object :card_id])))
                (is (not (t2/exists? :model/Card :id old-card)))
                (is (t2/exists? :model/CardTest :id card-test-id)))
              (is (= "You don't have permissions to do that."
                     (mt/user-http-request :crowberto :post 403 "revision/revert"
                                           {:entity      "card-test"
                                            :id          card-test-id
                                            :revision_id (:id creation)})))
              (is (= {:card_id new-card :name "On the new card"}
                     (t2/select-one [:model/CardTest :card_id :name] :id card-test-id))))))))))

(deftest card-test-update-revision-records-the-acting-user-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "An update through the API records the user who made it, not the test's creator"
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [{card-test-id :id} (mt/with-current-user (mt/user->id :rasta)
                                   (card-test! {:card_id    card-id
                                                :creator_id (mt/user->id :rasta)
                                                :name       "Original"}))]
          (testing "premise: the creation revision names the creator"
            (is (=? [{:is_creation true :user_id (mt/user->id :rasta)}]
                    (revisions/revisions :model/CardTest card-test-id))))
          (mt/user-http-request :crowberto :put 200 (str "ee/card-test/" card-test-id) {:name "Renamed"})
          (is (=? [{:is_creation false :user_id (mt/user->id :crowberto) :object {:name "Renamed"}}
                   {:is_creation true}]
                  (revisions/revisions :model/CardTest card-test-id))))))))

;;; ------------------------------------------------ Action tests ------------------------------------------------

(deftest action-test-revision-serialization-test
  (let [action-test (t2/instance :model/ActionTest
                                 {:id           1
                                  :entity_id    "test-entity-id"
                                  :action_id    2
                                  :creator_id   3
                                  :name         "Refunds one order"
                                  :description  "Checks the table"
                                  :parameters   {"id" 1}
                                  :inputs       []
                                  :expectations []
                                  :created_at   :not-revisioned
                                  :updated_at   :not-revisioned})]
    (is (= {:action_id    2
            :name         "Refunds one order"
            :description  "Checks the table"
            :parameters   {"id" 1}
            :inputs       []
            :expectations []}
           (revisions/snapshot :model/ActionTest action-test)))))

(deftest action-test-revisions-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (data-testing.test-util/with-actions-test-data-and-a-writable-connection
          (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                            {:keys [action-id]} {}]
            ;; A revert that changes the parameter values is checked as an edit is, so the test is one that could run.
            (let [{action-test-id :id} (action-test! {:action_id    action-id
                                                      :creator_id   (mt/user->id :crowberto)
                                                      :name         "Original"
                                                      :parameters   {"id" 1 "name" "Wood"}
                                                      :inputs       [(update (data-testing.test-util/categories-input) :format keyword)]
                                                      :expectations [(update (data-testing.test-util/categories-named "Wood Shop" "Food")
                                                                             :type keyword)]})]
              (testing "creation records the initial revision"
                (is (=? [{:is_creation true
                          :object      {:action_id action-id :name "Original" :parameters {"id" 1 "name" "Wood"}}}]
                        (revisions/revisions :model/ActionTest action-test-id))))
              (update-action-test! action-test-id {:name "Renamed" :parameters {"id" 2 "name" "Wood"}})
              (testing "an update records the changed fields, and the history API describes it"
                (is (=? [{:is_creation false
                          :description "changed the parameter values and renamed it from \"Original\" to \"Renamed\"."}
                         {:is_creation true :description "created this."}]
                        (mt/user-http-request :crowberto :get 200 (str "revision/action-test/" action-test-id)))))
              (testing "reverting restores the name and the parameter values"
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity      "action-test"
                                       :id          action-test-id
                                       :revision_id (:id (last (revisions/revisions :model/ActionTest action-test-id)))})
                (is (=? {:name "Original" :parameters {"id" 1 "name" "Wood"}}
                        (t2/select-one :model/ActionTest :id action-test-id)))))))))))

(deftest action-test-revision-history-hides-revisions-about-unreadable-actions-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "A non-admin who may read the test's current action does not see a revision about an older action they may not read"
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/Collection {readable :id} {}
                       :model/Collection {hidden :id}   {}]
          (mt/with-actions [_                     {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                                   :collection_id hidden}
                            {hidden-action :action-id} {}]
            (mt/with-actions [_                      {:type :model :dataset_query (data-testing.test-util/table-query :categories)
                                                      :collection_id readable}
                              {visible-action :action-id} {}]
              (perms/grant-collection-read-permissions! (perms-group/all-users) readable)
              (mt/with-current-user (mt/user->id :crowberto)
                (let [{action-test-id :id} (action-test! {:action_id hidden-action :name "Hidden name"})]
                  (update-action-test! action-test-id {:action_id visible-action :name "Visible name"})
                  (testing "control: an admin sees both revisions"
                    (let [history (mt/user-http-request :crowberto :get 200 (str "revision/action-test/" action-test-id))]
                      (is (= 2 (count history)))
                      (is (re-find #"Hidden name" (pr-str history)))))
                  (let [history (mt/user-http-request :rasta :get 200 (str "revision/action-test/" action-test-id))]
                    (is (=? [{:is_creation false :diff nil}] history))
                    (is (= 1 (count history)))
                    (is (not (re-find #"Hidden name" (pr-str history)))))
                  (testing "a user who cannot read the test's action cannot read the history"
                    (update-action-test! action-test-id {:action_id hidden-action})
                    (is (= "You don't have permissions to do that."
                           (mt/user-http-request :rasta :get 403 "revision" :entity "action-test" :id action-test-id)))))))))))))

(deftest action-test-revert-requires-feature-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {:keys [action-id]} {}]
      (let [{action-test-id :id} (action-test! {:action_id action-id :name "Original"})]
        (update-action-test! action-test-id {:name "Renamed"})
        (check-revert-requires-the-feature :model/ActionTest "action-test" action-test-id #{} #{:transforms-testing})))))

;;; ---------------------------------------------- Revision descriptions ----------------------------------------------

(deftest test-revisions-describe-changes-to-inputs-expectations-and-subject-test
  ;; A transform is readable, so named, only with transforms enabled.
  (mt/with-premium-features #{:transforms-basic}
    (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Transform {transform-1 :id} {:name "Orders summary"}
                       :model/Transform {transform-2 :id} {:name "People summary"}
                       :model/Card      {card-1 :id}      {:name "Revenue"}
                       :model/Card      {card-2 :id}      {:name "Refunds"}
                       :model/Segment   {segment-1 :id}   (data-testing.test-util/segment-on (mt/id :people) "From Google")
                       :model/Segment   {segment-2 :id}   (data-testing.test-util/segment-on (mt/id :people) "From Twitter")
                       :model/Measure   {measure-1 :id}   (data-testing.test-util/measure-on (mt/id :people) "Google people")
                       :model/Measure   {measure-2 :id}   (data-testing.test-util/measure-on (mt/id :people) "Twitter people")]
          (doseq [[model subject-key [from from-name] [to to-name]]
                  [["TransformTest" :transform_id [transform-1 "Orders summary"] [transform-2 "People summary"]]
                   ["CardTest"      :card_id      [card-1 "Revenue"]               [card-2 "Refunds"]]
                   ["SegmentTest"   :segment_id   [segment-1 "From Google"]        [segment-2 "From Twitter"]]
                   ["MeasureTest"   :measure_id   [measure-1 "Google people"]      [measure-2 "Twitter people"]]]
                  :let [before  {subject-key from :name "t" :description nil :inputs [] :expectations []}
                        strings #(let [after (merge before %)]
                                   (mapv str (revision.diff/diff-strings* model before after
                                                                          (revision/readable-names [before after]))))]]
            (testing model
              (testing "a change of the inputs"
                (is (= ["changed the inputs"] (strings {:inputs one-input}))))
              (testing "a change of the expectations"
                (is (= ["changed the expectations"] (strings {:expectations one-expectation}))))
              (testing "a change of `now`"
                (is (= ["changed the time the test reads as now"]
                       (strings {:now (t/offset-date-time "2026-10-13T00:00:00Z")}))))
              (testing "a change of the subject names both subjects"
                (is (= [(str "moved this " (#'revision.diff/model-str->i18n-str model) " from " from-name " to " to-name)]
                       (strings {subject-key to}))))
              (testing "control: a rename names the old and new names"
                (is (= [(str "renamed this " (#'revision.diff/model-str->i18n-str model) " from \"t\" to \"u\"")]
                       (strings {:name "u"})))))))))))

(deftest action-test-revisions-describe-a-change-of-action-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-actions [_                 {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {from :action-id} {:name "Rename category"}
                      {to :action-id}   {:name "Reprice category"}]
      (let [before  {:action_id from :name "t" :description nil :parameters nil :inputs [] :expectations []}
            strings #(let [after (merge before %)]
                       (mapv str (revision.diff/diff-strings* "ActionTest" before after
                                                              (revision/readable-names [before after]))))]
        (testing "a change of the action names both actions"
          (is (= ["moved this Action test from Rename category to Reprice category"]
                 (strings {:action_id to}))))
        (testing "control: a change of the parameter values"
          (is (= ["changed the parameter values"] (strings {:parameters {"id" 1}}))))))))

(deftest a-moved-test-names-only-the-subjects-the-reader-may-read-test
  (let [moved (fn [from to]
                (let [before {:segment_id from :name "t"}
                      after  {:segment_id to :name "t"}]
                  (mapv str (revision.diff/diff-strings* "SegmentTest" before after
                                                         (revision/readable-names [before after])))))]
    (testing "a reader sees the id of a segment they may not read, and the name of one they may"
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                      :perms/create-queries :query-builder}
          (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :venues) :perms/view-data :blocked
            (mt/with-temp [:model/Segment {hidden :id}  (data-testing.test-util/segment-on (mt/id :venues) "Cheap venues")
                           :model/Segment {visible :id} (data-testing.test-util/segment-on (mt/id :people) "From Google")]
              (mt/with-current-user (mt/user->id :rasta)
                (testing "premise: rasta may read only the segment on the people table"
                  (is (false? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/Segment :id hidden) :can_read)))))
                  (is (true? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/Segment :id visible) :can_read))))))
                (is (= [(str "moved this Segment test from #" hidden " to From Google")]
                       (moved hidden visible))))
              (testing "control: an admin sees both names"
                (mt/with-current-user (mt/user->id :crowberto)
                  (is (= ["moved this Segment test from Cheap venues to From Google"]
                         (moved hidden visible))))))))))
    (testing "a deleted segment is shown by its id, also to an admin"
      (mt/with-temp [:model/Segment {deleted :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")
                     :model/Segment {visible :id} (data-testing.test-util/segment-on (mt/id :people) "From Google")]
        (segment/delete-segments! [deleted])
        (mt/with-current-user (mt/user->id :crowberto)
          (is (= [(str "moved this Segment test from #" deleted " to From Google")]
                 (moved deleted visible))))))))

;;; ------------------------------------------------ Segment tests ------------------------------------------------

(deftest segment-test-revision-serialization-test
  (is (= {:segment_id 2 :name "No nulls" :description "Checks the output" :inputs [] :expectations []}
         (revisions/snapshot :model/SegmentTest (t2/instance :model/SegmentTest
                                                             {:id           1
                                                              :entity_id    "test-entity-id"
                                                              :segment_id   2
                                                              :creator_id   3
                                                              :name         "No nulls"
                                                              :description  "Checks the output"
                                                              :inputs       []
                                                              :expectations []
                                                              :created_at   :not-revisioned
                                                              :updated_at   :not-revisioned})))))

(deftest segment-test-create-update-and-revert-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")]
          (mt/with-model-cleanup [:model/SegmentTest]
            (let [{segment-test-id :id} (first (data-testing.models.segment-test/create-segment-tests!
                                                [(merge saved-test-defaults revertible {:segment_id segment-id
                                                                                        :creator_id (mt/user->id :crowberto)
                                                                                        :name       "Original"})]))]
              (testing "creation records the initial revision"
                (is (=? [{:is_creation true :user_id (mt/user->id :crowberto) :object {:segment_id segment-id :name "Original"}}]
                        (revisions/revisions :model/SegmentTest segment-test-id))))
              (data-testing.models.segment-test/update-segment-tests! [{:id segment-test-id :name "Renamed"}])
              (testing "an update records the changed fields, and both history endpoints describe it"
                (is (=? [{:is_creation false :object {:name "Renamed"}} {:is_creation true}]
                        (revisions/revisions :model/SegmentTest segment-test-id)))
                (let [expected [{:is_creation false :description "renamed this Segment test from \"Original\" to \"Renamed\"."}
                                {:is_creation true :description "created this."}]]
                  (is (=? expected (mt/user-http-request :crowberto :get 200 "revision"
                                                         :entity "segment-test" :id segment-test-id)))
                  (is (=? expected (mt/user-http-request :crowberto :get 200 (str "revision/segment-test/" segment-test-id))))))
              (testing "a revert restores the saved test"
                (let [creation (last (revisions/revisions :model/SegmentTest segment-test-id))]
                  (mt/user-http-request :crowberto :post 200 "revision/revert"
                                        {:entity "segment-test" :id segment-test-id :revision_id (:id creation)})
                  (is (= "Original" (t2/select-one-fn :name :model/SegmentTest :id segment-test-id))))))))))))

(deftest segment-test-revert-requires-feature-test
  (mt/test-driver :postgres
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")]
        (mt/with-model-cleanup [:model/SegmentTest]
          (let [{segment-test-id :id} (first (data-testing.models.segment-test/create-segment-tests!
                                              [(merge saved-test-defaults revertible {:segment_id segment-id
                                                                                      :creator_id (mt/user->id :rasta)
                                                                                      :name       "Original"})]))]
            (data-testing.models.segment-test/update-segment-tests! [{:id segment-test-id :name "Renamed"}])
            (check-revert-requires-the-feature :model/SegmentTest "segment-test" segment-test-id #{} #{:transforms-testing})))))))

(deftest segment-test-revision-revert-restores-now-test
  ;; Not on H2, which does not run data tests: a revert that changes `now` is checked as the same edit
  ;; would be.
  (mt/test-drivers #{:postgres :mysql}
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/from-google-segment)]
          (mt/with-model-cleanup [:model/SegmentTest]
            (let [{segment-test-id :id} (first (data-testing.models.segment-test/create-segment-tests!
                                                [{:segment_id   segment-id
                                                  :name         "Test"
                                                  :inputs       (data-testing.test-util/google-segment-inputs-of-driver)
                                                  :expectations (mapv #(update % :type keyword)
                                                                      data-testing.test-util/google-segment-expectations)
                                                  :creator_id   (mt/user->id :crowberto)
                                                  :now          (t/offset-date-time "2026-10-13T00:00:00Z")}]))
                  revisions             #(revisions/revisions :model/SegmentTest segment-test-id)]
              (data-testing.models.segment-test/update-segment-tests! [{:id segment-test-id :now nil}])
              (testing "an update of `now` is recorded"
                (is (= 2 (count (revisions))))
                (is (=? {:object {:now nil}} (first (revisions)))))
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "segment-test" :id segment-test-id :revision_id (:id (last (revisions)))})
              (testing "a revert restores the moment"
                (is (= (t/instant "2026-10-13T00:00:00Z")
                       (some-> (t2/select-one-fn :now :model/SegmentTest :id segment-test-id) t/instant)))))))))))

(deftest segment-test-revision-history-after-the-old-segment-is-deleted-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "After a segment test moves to another segment and the old one is deleted, the history loads and hides the revision about the deleted segment from a non-admin"
      (mt/with-temp [:model/Segment {old-segment :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")
                     :model/Segment {new-segment :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/SegmentTest {segment-test-id :id} {:segment_id old-segment :name "On the old segment"}]
            (data-testing.models.segment-test/update-segment-tests! [{:id segment-test-id :segment_id new-segment :name "On the new segment"}])
            (segment/delete-segments! [old-segment])
            (testing "premise: the old segment is gone and the test remains"
              (is (not (t2/exists? :model/Segment :id old-segment)))
              (is (t2/exists? :model/SegmentTest :id segment-test-id)))
            (let [history (mt/user-http-request :rasta :get 200 (str "revision/segment-test/" segment-test-id))]
              (is (=? [{:is_creation false}] history))
              (is (= 1 (count history)))
              (is (not (re-find #"On the old segment" (pr-str history)))))))))))

(deftest a-moved-measure-test-names-only-the-measures-the-reader-may-read-test
  (let [moved (fn [from to]
                (let [before {:measure_id from :name "t"}
                      after  {:measure_id to :name "t"}]
                  (mapv str (revision.diff/diff-strings* "MeasureTest" before after
                                                         (revision/readable-names [before after])))))]
    (testing "a reader sees the id of a measure they may not read, and the name of one they may"
      (perms.tu/with-no-data-perms-for-all-users!
        (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                      :perms/create-queries :query-builder}
          (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :venues) :perms/view-data :blocked
            (mt/with-temp [:model/Measure {hidden :id}  (data-testing.test-util/measure-on (mt/id :venues) "Cheap venues")
                           :model/Measure {visible :id} (data-testing.test-util/measure-on (mt/id :people) "From Google")]
              (mt/with-current-user (mt/user->id :rasta)
                (testing "premise: rasta may read only the measure on the people table"
                  (is (false? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/Measure :id hidden) :can_read)))))
                  (is (true? (boolean (mi/can-read? (t2/hydrate (t2/select-one :model/Measure :id visible) :can_read))))))
                (is (= [(str "moved this Measure test from #" hidden " to From Google")]
                       (moved hidden visible))))
              (testing "control: an admin sees both names"
                (mt/with-current-user (mt/user->id :crowberto)
                  (is (= ["moved this Measure test from Cheap venues to From Google"]
                         (moved hidden visible))))))))))
    (testing "a deleted measure is shown by its id, also to an admin"
      (mt/with-temp [:model/Measure {deleted :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")
                     :model/Measure {visible :id} (data-testing.test-util/measure-on (mt/id :people) "From Google")]
        (measure/delete-measures! [deleted])
        (mt/with-current-user (mt/user->id :crowberto)
          (is (= [(str "moved this Measure test from #" deleted " to From Google")]
                 (moved deleted visible))))))))

;;; ------------------------------------------------ Measure tests ------------------------------------------------

(deftest measure-test-revision-serialization-test
  (is (= {:measure_id 2 :name "No nulls" :description "Checks the output" :inputs [] :expectations []}
         (revisions/snapshot :model/MeasureTest (t2/instance :model/MeasureTest
                                                             {:id           1
                                                              :entity_id    "test-entity-id"
                                                              :measure_id   2
                                                              :creator_id   3
                                                              :name         "No nulls"
                                                              :description  "Checks the output"
                                                              :inputs       []
                                                              :expectations []
                                                              :created_at   :not-revisioned
                                                              :updated_at   :not-revisioned})))))

(deftest measure-test-create-update-and-revert-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")]
        (mt/with-model-cleanup [:model/MeasureTest]
          (let [{measure-test-id :id} (first (data-testing.models.measure-test/create-measure-tests!
                                              [(merge saved-test-defaults revertible {:measure_id measure-id
                                                                                      :creator_id (mt/user->id :crowberto)
                                                                                      :name       "Original"})]))]
            (testing "creation records the initial revision"
              (is (=? [{:is_creation true :user_id (mt/user->id :crowberto) :object {:measure_id measure-id :name "Original"}}]
                      (revisions/revisions :model/MeasureTest measure-test-id))))
            (data-testing.models.measure-test/update-measure-tests! [{:id measure-test-id :name "Renamed"}])
            (testing "an update records the changed fields, and both history endpoints describe it"
              (is (=? [{:is_creation false :object {:name "Renamed"}} {:is_creation true}]
                      (revisions/revisions :model/MeasureTest measure-test-id)))
              (let [expected [{:is_creation false :description "renamed this Measure test from \"Original\" to \"Renamed\"."}
                              {:is_creation true :description "created this."}]]
                (is (=? expected (mt/user-http-request :crowberto :get 200 "revision"
                                                       :entity "measure-test" :id measure-test-id)))
                (is (=? expected (mt/user-http-request :crowberto :get 200 (str "revision/measure-test/" measure-test-id))))))
            (testing "a revert restores the saved test"
              (let [creation (last (revisions/revisions :model/MeasureTest measure-test-id))]
                (mt/user-http-request :crowberto :post 200 "revision/revert"
                                      {:entity "measure-test" :id measure-test-id :revision_id (:id creation)})
                (is (= "Original" (t2/select-one-fn :name :model/MeasureTest :id measure-test-id)))))))))))

(deftest measure-test-revert-requires-feature-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")]
      (mt/with-model-cleanup [:model/MeasureTest]
        (let [{measure-test-id :id} (first (data-testing.models.measure-test/create-measure-tests!
                                            [(merge saved-test-defaults revertible {:measure_id measure-id
                                                                                    :creator_id (mt/user->id :rasta)
                                                                                    :name       "Original"})]))]
          (data-testing.models.measure-test/update-measure-tests! [{:id measure-test-id :name "Renamed"}])
          (check-revert-requires-the-feature :model/MeasureTest "measure-test" measure-test-id #{} #{:transforms-testing}))))))

(deftest measure-test-revert-checks-the-reverted-state-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (testing "Reverting a measure test to a revision about a measure the user may not edit is refused"
        (perms.tu/with-no-data-perms-for-all-users!
          (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                        :perms/create-queries :query-builder-and-native}
            (mt/with-perm-for-group-and-table! (perms-group/all-users) (mt/id :venues) :perms/view-data :blocked
              (mt/with-temp [:model/Measure {hidden :id}  (data-testing.test-util/measure-on (mt/id :venues) "Venues")
                             :model/Measure {visible :id} (data-testing.test-util/measure-on (mt/id :people) "People")]
                (mt/with-model-cleanup [:model/MeasureTest]
                  (let [{measure-test-id :id}
                        (mt/with-current-user (mt/user->id :crowberto)
                          (first (data-testing.models.measure-test/create-measure-tests!
                                  [{:measure_id   hidden
                                    :name         "Test"
                                    :inputs       [{:table   {:schema "public" :name "venues"}
                                                    :format  :rows
                                                    :columns [{:name "id" :cast_type "INTEGER"}]
                                                    :rows    [{"id" 1}]}]
                                    :expectations [{:type :empty :name "none" :sql "SELECT * FROM {{output}} WHERE result < 0"}]
                                    :creator_id   (mt/user->id :crowberto)}])))
                        _        (mt/with-current-user (mt/user->id :crowberto)
                                   (data-testing.models.measure-test/update-measure-tests!
                                    [{:id measure-test-id :measure_id visible}]))
                        creation (last (revisions/revisions :model/MeasureTest measure-test-id))
                        revert   {:entity "measure-test" :id measure-test-id :revision_id (:id creation)}]
                    (mt/with-data-analyst-role! (mt/user->id :lucky)
                      (testing "premise: lucky may edit the test as it is now, and not the measure of the revision"
                        (mt/with-current-user (mt/user->id :lucky)
                          (is (true? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/MeasureTest :id measure-test-id)
                                                                         :can_write)))))
                          (is (false? (boolean (mi/can-write? (t2/hydrate (t2/select-one :model/Measure :id hidden)
                                                                          :can_write)))))))
                      (is (= "You don't have permissions to do that."
                             (mt/user-http-request :lucky :post 403 "revision/revert" revert)))
                      (testing "the test still covers the measure lucky may edit"
                        (is (= visible (t2/select-one-fn :measure_id :model/MeasureTest :id measure-test-id)))))
                    (testing "control: an admin reverts the test onto the first measure"
                      (mt/user-http-request :crowberto :post 200 "revision/revert" revert)
                      (is (= hidden (t2/select-one-fn :measure_id :model/MeasureTest :id measure-test-id))))))))))))))

(deftest measure-test-revert-to-sql-inputs-needs-native-access-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features data-testing.test-util/data-analyst-features
      (testing "A user without native query access may not revert a measure test to a revision with an SQL input"
        (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)]
          (mt/with-model-cleanup [:model/MeasureTest]
            (let [sql-inputs    [{:table  {:schema "public" :name "people"}
                                  :format "sql"
                                  :sql    "SELECT 1 AS id, 'Google' AS source"}]
                  {test-id :id} (mt/user-http-request :crowberto :post 200 "ee/measure-test"
                                                      {:measure_id   measure-id
                                                       :name         "Test"
                                                       :inputs       sql-inputs
                                                       :expectations data-testing.test-util/google-measure-expectations})
                  test-path     (str "ee/measure-test/" test-id)
                  _             (mt/user-http-request :crowberto :put 200 test-path
                                                      {:inputs data-testing.test-util/google-measure-inputs})
                  input-format  #(t2/select-one-fn (comp :format first :inputs) :model/MeasureTest :id test-id)
                  creation      (last (revisions/revisions :model/MeasureTest test-id))
                  revert        {:entity "measure-test" :id test-id :revision_id (:id creation)}]
              (testing "premise: the creation revision has the SQL input, and the test now has rows"
                (is (=? {:is_creation true :object {:inputs [{:format :sql}]}} creation))
                (is (= :rows (input-format))))
              (perms.tu/with-no-data-perms-for-all-users!
                (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                              :perms/create-queries :query-builder}
                  (mt/with-data-analyst-role! (mt/user->id :lucky)
                    (testing "control: lucky may edit the test, and lucky's edit to the SQL input is refused"
                      (is (=? {:name "Renamed"} (mt/user-http-request :lucky :put 200 test-path {:name "Renamed"})))
                      (mt/user-http-request :lucky :put 403 test-path {:inputs sql-inputs})
                      (is (= :rows (input-format))))
                    (testing "a revert to the SQL input is refused, and leaves the inputs"
                      (mt/user-http-request :lucky :post 403 "revision/revert" revert)
                      (is (= :rows (input-format)))))))
              (testing "control: an admin reverts the test to the SQL input"
                (mt/user-http-request :crowberto :post 200 "revision/revert" revert)
                (is (= :sql (input-format)))))))))))

(deftest measure-test-revision-history-after-the-old-measure-is-deleted-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (testing "After a measure test moves to another measure and the old one is deleted, the history loads and hides the revision about the deleted measure from a non-admin"
      (mt/with-temp [:model/Measure {old-measure :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")
                     :model/Measure {new-measure :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/MeasureTest {measure-test-id :id} {:measure_id old-measure :name "On the old measure"}]
            (data-testing.models.measure-test/update-measure-tests! [{:id measure-test-id :measure_id new-measure :name "On the new measure"}])
            (measure/delete-measures! [old-measure])
            (testing "premise: the old measure is gone and the test remains"
              (is (not (t2/exists? :model/Measure :id old-measure)))
              (is (t2/exists? :model/MeasureTest :id measure-test-id)))
            (let [history (mt/user-http-request :rasta :get 200 (str "revision/measure-test/" measure-test-id))]
              (is (=? [{:is_creation false}] history))
              (is (= 1 (count history)))
              (is (not (re-find #"On the old measure" (pr-str history)))))))))))

(deftest measure-test-revision-revert-restores-now-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/from-google-measure)]
          (mt/with-model-cleanup [:model/MeasureTest]
            (let [{measure-test-id :id} (first (data-testing.models.measure-test/create-measure-tests!
                                                [{:measure_id   measure-id
                                                  :name         "Test"
                                                  :inputs       (mapv #(update % :format keyword)
                                                                      data-testing.test-util/google-measure-inputs)
                                                  :expectations (mapv #(update % :type keyword)
                                                                      data-testing.test-util/google-measure-expectations)
                                                  :creator_id   (mt/user->id :crowberto)
                                                  :now          (t/offset-date-time "2026-10-13T00:00:00Z")}]))
                  revisions             #(revisions/revisions :model/MeasureTest measure-test-id)]
              (data-testing.models.measure-test/update-measure-tests! [{:id measure-test-id :now nil}])
              (testing "an update of `now` is recorded"
                (is (= 2 (count (revisions))))
                (is (=? {:object {:now nil}} (first (revisions)))))
              (mt/user-http-request :crowberto :post 200 "revision/revert"
                                    {:entity "measure-test" :id measure-test-id :revision_id (:id (last (revisions)))})
              (testing "a revert restores the moment"
                (is (= (t/instant "2026-10-13T00:00:00Z")
                       (some-> (t2/select-one-fn :now :model/MeasureTest :id measure-test-id) t/instant)))))))))))

(deftest revert-to-a-revision-without-now-clears-now-test
  (mt/test-driver :postgres
    (testing "a revision written before tests had `now` has no `:now`; reverting to it returns the test to the real clock"
      (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
        (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
          (mt/with-current-user (mt/user->id :crowberto)
            (mt/with-temp [:model/Card          {card-id :id}           (id-card)
                           :model/CardTest      {card-test-id :id}      (merge revertible
                                                                               {:card_id card-id :name "Before"})
                           :model/Transform     {transform-id :id}      (data-testing.test-util/id-transform :people)
                           :model/TransformTest {transform-test-id :id} (merge revertible
                                                                               {:transform_id transform-id
                                                                                :name         "Before"})
                           :model/Segment       {segment-id :id}        (data-testing.test-util/segment-on (mt/id :people)
                                                                                                           "A segment")
                           :model/SegmentTest   {segment-test-id :id}   (merge revertible
                                                                               {:segment_id segment-id :name "Before"})
                           :model/Measure       {measure-id :id}        (data-testing.test-util/measure-on (mt/id :people)
                                                                                                           "A measure")
                           :model/MeasureTest   {measure-test-id :id}   (merge revertible
                                                                               {:measure_id measure-id :name "Before"})]
              (doseq [[model model-name entity id subject] [[:model/CardTest "CardTest" "card-test" card-test-id
                                                             {:card_id card-id}]
                                                            [:model/TransformTest "TransformTest" "transform-test"
                                                             transform-test-id {:transform_id transform-id}]
                                                            [:model/SegmentTest "SegmentTest" "segment-test"
                                                             segment-test-id {:segment_id segment-id}]
                                                            [:model/MeasureTest "MeasureTest" "measure-test"
                                                             measure-test-id {:measure_id measure-id}]]]
                (testing model
                  (let [;; A revision as a release before `now` wrote it.
                        revision-id (t2/insert-returning-pk! :model/Revision
                                                             {:model    model-name
                                                              :model_id id
                                                              :user_id  (mt/user->id :crowberto)
                                                              :object   (merge subject revertible {:name        "Before"
                                                                                                   :description nil})})]
                    (t2/update! model :id id {:name "After" :now (t/offset-date-time "2026-10-13T00:00:00Z")})
                    (mt/user-http-request :crowberto :post 200 "revision/revert"
                                          {:entity entity :id id :revision_id revision-id})
                    (is (=? {:name "Before" :now nil} (t2/select-one [model :name :now] :id id)))))))))))))

(deftest card-test-history-permission-check-is-one-lookup-test
  (data-testing.test-util/with-test-features #{:transforms-testing}
    (mt/with-temp [:model/Card {card-id :id}  {}
                   :model/Card {other-id :id} {}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [{card-test-id :id} (card-test! {:card_id card-id :name "Original"})]
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :card_id other-id}])
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed again"}])
          (let [objects (mapv :object (revisions/revisions :model/CardTest card-test-id))
                queries (fn [objects]
                          (t2/with-call-count [call-count]
                            (revision/revisions-readable? :model/CardTest objects)
                            (call-count)))]
            (is (= 4 (count objects)))
            (queries (take 1 objects))
            (is (= (queries (take 1 objects)) (queries objects)))
            (testing "a revision about a deleted card is not readable"
              (t2/delete! :model/Card :id card-id)
              (is (= [true true false false] (revision/revisions-readable? :model/CardTest objects))))))))))

(defn- insert-revision!
  "Insert a Revision of the `model-name` row with `model-id` that stores `object`, and return its id."
  [model-name model-id object]
  (t2/insert-returning-pk! :model/Revision {:model       model-name
                                            :model_id    model-id
                                            :user_id     (mt/user->id :crowberto)
                                            :object      object
                                            :is_creation false}))

(defn- revert-status!
  "The status of the revert of the saved test of `model` with `id` to the Revision `revision-id`, 200 when it is done."
  [model id revision-id]
  (try
    (mt/with-current-user (mt/user->id :crowberto)
      (revision/revert! {:entity model :id id :user-id (mt/user->id :crowberto) :revision-id revision-id}))
    200
    (catch clojure.lang.ExceptionInfo e
      (:status-code (ex-data e)))))

(deftest transform-test-revert-to-older-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-model-cleanup [:model/Revision]
          (mt/with-current-user (mt/user->id :crowberto)
            (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)
                           :model/TransformTest {transform-test-id :id} (merge revertible {:transform_id transform-id
                                                                                           :now          (t/offset-date-time "2026-10-13T00:00:00Z")})]
              (let [revision-id (insert-revision! "TransformTest" transform-test-id (merge revertible {:transform_id transform-id
                                                                                                       :name         "Older"
                                                                                                       :creator_id   (mt/user->id :rasta)}))]
                (is (= 200 (revert-status! :model/TransformTest transform-test-id revision-id)))
                (testing "a snapshot recorded before tests had `now` reads the real clock, and the columns it no longer records are not written"
                  (is (=? {:name "Older" :now nil}
                          (t2/select-one :model/TransformTest :id transform-test-id))))))))))))

(deftest transform-test-revert-to-garbage-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-basic :transforms-testing}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (mt/with-model-cleanup [:model/Revision]
          (mt/with-current-user (mt/user->id :crowberto)
            (mt/with-temp [:model/Transform {transform-id :id} (data-testing.test-util/id-transform :people)
                           :model/TransformTest {transform-test-id :id} (merge revertible {:transform_id transform-id
                                                                                           :name         "Current"})]
              (let [revision-id (insert-revision! "TransformTest" transform-test-id {:name 42})]
                (is (= 400 (revert-status! :model/TransformTest transform-test-id revision-id)))
                (is (= "Current" (t2/select-one-fn :name :model/TransformTest :id transform-test-id)))))))))))

(deftest card-test-revert-to-older-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-model-cleanup [:model/Revision]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Card     {card-id :id}      (id-card)
                         :model/CardTest {card-test-id :id} (merge revertible {:card_id card-id
                                                                               :now     (t/offset-date-time "2026-10-13T00:00:00Z")})]
            (let [revision-id (insert-revision! "CardTest" card-test-id (merge revertible {:card_id    card-id
                                                                                           :name       "Older"
                                                                                           :creator_id (mt/user->id :rasta)}))]
              (is (= 200 (revert-status! :model/CardTest card-test-id revision-id)))
              (testing "a snapshot recorded before tests had `now` reads the real clock, and the columns it no longer records are not written"
                (is (=? {:name "Older" :now nil}
                        (t2/select-one :model/CardTest :id card-test-id)))))))))))

(deftest card-test-revert-to-garbage-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-model-cleanup [:model/Revision]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Card     {card-id :id}      (id-card)
                         :model/CardTest {card-test-id :id} (merge revertible {:card_id card-id
                                                                               :name    "Current"})]
            (let [revision-id (insert-revision! "CardTest" card-test-id {:name 42})]
              (is (= 400 (revert-status! :model/CardTest card-test-id revision-id)))
              (is (= "Current" (t2/select-one-fn :name :model/CardTest :id card-test-id))))))))))

(deftest segment-test-revert-to-older-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-model-cleanup [:model/Revision]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Segment     {segment-id :id}      {}
                         :model/SegmentTest {segment-test-id :id} (merge revertible {:segment_id segment-id})]
            (let [revision-id (insert-revision! "SegmentTest" segment-test-id (merge revertible {:segment_id segment-id
                                                                                                 :name       "Older"
                                                                                                 :creator_id (mt/user->id :rasta)}))]
              (is (= 200 (revert-status! :model/SegmentTest segment-test-id revision-id)))
              (is (= "Older" (t2/select-one-fn :name :model/SegmentTest :id segment-test-id))))))))))

(deftest segment-test-revert-to-garbage-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-model-cleanup [:model/Revision]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Segment     {segment-id :id}      {}
                         :model/SegmentTest {segment-test-id :id} (merge revertible {:segment_id segment-id
                                                                                     :name       "Current"})]
            (let [revision-id (insert-revision! "SegmentTest" segment-test-id {:name 42})]
              (is (= 400 (revert-status! :model/SegmentTest segment-test-id revision-id)))
              (is (= "Current" (t2/select-one-fn :name :model/SegmentTest :id segment-test-id))))))))))

(deftest measure-test-revert-to-older-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-model-cleanup [:model/Revision]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Measure     {measure-id :id}      (data-testing.test-util/measure-on (mt/id :people) "A measure")
                         :model/MeasureTest {measure-test-id :id} (merge revertible {:measure_id measure-id
                                                                                     :now        (t/offset-date-time "2026-10-13T00:00:00Z")})]
            (let [revision-id (insert-revision! "MeasureTest" measure-test-id (merge revertible {:measure_id measure-id
                                                                                                 :name       "Older"
                                                                                                 :creator_id (mt/user->id :rasta)}))]
              (is (= 200 (revert-status! :model/MeasureTest measure-test-id revision-id)))
              (testing "a snapshot recorded before tests had `now` reads the real clock"
                (is (=? {:name "Older" :now nil}
                        (t2/select-one :model/MeasureTest :id measure-test-id)))))))))))

(deftest measure-test-revert-to-garbage-snapshot-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-test-features #{:transforms-testing}
      (mt/with-model-cleanup [:model/Revision]
        (mt/with-current-user (mt/user->id :crowberto)
          (mt/with-temp [:model/Measure     {measure-id :id}      (data-testing.test-util/measure-on (mt/id :people) "A measure")
                         :model/MeasureTest {measure-test-id :id} (merge revertible {:measure_id measure-id
                                                                                     :name       "Current"})]
            (let [revision-id (insert-revision! "MeasureTest" measure-test-id {:name 42})]
              (is (= 400 (revert-status! :model/MeasureTest measure-test-id revision-id)))
              (is (= "Current" (t2/select-one-fn :name :model/MeasureTest :id measure-test-id))))))))))
