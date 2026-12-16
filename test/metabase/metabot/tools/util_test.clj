(ns metabase.metabot.tools.util-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.collections.models.collection :as collection]
   [metabase.content-verification.models.moderation-review :as moderation-review]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.test-util :as tools.tu]
   [metabase.metabot.tools.util :as metabot.tools.util]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:parallel handle-agent-or-api-error-test
  (testing "an API check's refusal goes back to the agent as output"
    (doseq [status-code [400 403 404]]
      (is (= {:output "Refused." :status-code status-code}
             (metabot.tools.util/handle-agent-or-api-error (ex-info "Refused." {:status-code status-code}))))))
  (testing "an agent error keeps its flags"
    (is (= {:output "No access." :status-code 403 :terminal-error? true}
           (metabot.tools.util/handle-agent-or-api-error
            (ex-info "No access." {:agent-error? true :status-code 403 :terminal-error? true})))))
  (testing "anything else is rethrown"
    (doseq [data [{} {:status-code 500}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (metabot.tools.util/handle-agent-or-api-error (ex-info "boom" data)))))))

(deftest ^:parallel schedule->schedule-map-test
  (testing "hourly schedule"
    (is (= {:schedule_type  "hourly"
            :schedule_hour  nil
            :schedule_day   nil
            :schedule_frame nil}
           (metabot.tools.util/schedule->schedule-map
            {:frequency :hourly}))))
  (testing "daily schedule"
    (is (= {:schedule_type  "daily"
            :schedule_hour  9
            :schedule_day   nil
            :schedule_frame nil}
           (metabot.tools.util/schedule->schedule-map
            {:frequency :daily
             :hour      9}))))
  (testing "weekly schedule"
    (is (= {:schedule_type  "weekly"
            :schedule_hour  8
            :schedule_day   "mon"
            :schedule_frame nil}
           (metabot.tools.util/schedule->schedule-map
            {:frequency   :weekly
             :hour        8
             :day-of-week :monday}))))
  (testing "weekly schedule truncates day name to 3 chars"
    (is (= "wed"
           (:schedule_day
            (metabot.tools.util/schedule->schedule-map
             {:frequency   :weekly
              :hour        10
              :day-of-week :wednesday})))))
  (testing "monthly schedule with first-mon"
    (is (= {:schedule_type  "monthly"
            :schedule_hour  6
            :schedule_day   "mon"
            :schedule_frame "first"}
           (metabot.tools.util/schedule->schedule-map
            {:frequency    :monthly
             :hour         6
             :day-of-month :first-mon}))))
  (testing "monthly schedule with last-fri"
    (is (= {:schedule_type  "monthly"
            :schedule_hour  17
            :schedule_day   "fri"
            :schedule_frame "last"}
           (metabot.tools.util/schedule->schedule-map
            {:frequency    :monthly
             :hour         17
             :day-of-month :last-fri}))))
  (testing "monthly schedule with mid"
    (is (= {:schedule_type  "monthly"
            :schedule_hour  12
            :schedule_day   nil
            :schedule_frame "mid"}
           (metabot.tools.util/schedule->schedule-map
            {:frequency    :monthly
             :hour         12
             :day-of-month :mid})))))

(deftest ^:parallel schedule->schedule-map-drops-unknown-days-test
  (is (= [nil nil]
         (for [day ["" "mo"]]
           (:schedule_day
            (metabot.tools.util/schedule->schedule-map
             {:frequency   :daily
              :hour        9
              :day-of-week day}))))))

(deftest ^:parallel schedule->schedule-map-snake-case-string-values-test
  (testing "snake_case keys and string values normalize to the same result as kebab-case keywords"
    (are [kebab snake] (= (metabot.tools.util/schedule->schedule-map kebab)
                          (metabot.tools.util/schedule->schedule-map snake))
      ;; weekly, keyed by day of week
      {:frequency :weekly,   :hour 8, :day-of-week  :monday}
      {:frequency "weekly",  :hour 8, :day_of_week  "monday"}
      ;; monthly, keyed by day of month
      {:frequency :monthly,  :hour 6, :day-of-month :first-monday}
      {:frequency "monthly", :hour 6, :day_of_month "first-monday"})))

(deftest metabot-scope-query-test
  (testing "metabot-scope-query with collection hierarchy"
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                       :model/PermissionsGroupMembership _ {:user_id (mt/user->id :rasta)
                                                            :group_id group-id}
                       :model/Collection container-coll {:name "container coll"}
                       :model/Collection metabot-coll   {:name "mb coll"
                                                         :location (collection/location-path container-coll)}
                       :model/Collection mb-child-coll1 {:name "mbc1"
                                                         :location (collection/location-path container-coll metabot-coll)}
                       :model/Collection mb-child-coll2 {:name "mbc2"
                                                         :location (collection/location-path container-coll metabot-coll)}
                       :model/Collection non-mb-coll    {:name "non-mbc"
                                                         :location (collection/location-path container-coll)}
                       :model/Card mb-model1  {:type :model,  :collection_id (:id metabot-coll)}
                       :model/Card mb-model2  {:type :model,  :collection_id (:id mb-child-coll1)}
                       :model/Card mb-metric1 {:type :metric, :collection_id (:id metabot-coll)}
                       :model/Card mb-metric2 {:type :metric, :collection_id (:id mb-child-coll2)}
                       :model/Card outside-model {:type :model, :collection_id (:id non-mb-coll)}
                       :model/Card outside-metric {:type :metric, :collection_id (:id non-mb-coll)}
                       :model/Metabot metabot {:name "metabot"
                                               :collection_id (:id metabot-coll)
                                               :use_verified_content false}]
          (perms/grant-collection-read-permissions! group-id metabot-coll)
          (perms/grant-collection-read-permissions! group-id mb-child-coll1)
          (perms/grant-collection-read-permissions! group-id mb-child-coll2)
          (testing "admin can see all cards in metabot collection and subcollections"
            (let [admin-result (mt/with-test-user :crowberto
                                 (metabot.tools.util/get-metrics-and-models (:id metabot)))
                  card-ids (set (map :id admin-result))]
              (is (contains? card-ids (:id mb-model1)))
              (is (contains? card-ids (:id mb-model2)))
              (is (contains? card-ids (:id mb-metric1)))
              (is (contains? card-ids (:id mb-metric2)))
              (is (not (contains? card-ids (:id outside-model))))
              (is (not (contains? card-ids (:id outside-metric))))))
          (testing "normal user sees only permitted cards"
            (let [user-result (mt/with-test-user :rasta
                                (metabot.tools.util/get-metrics-and-models (:id metabot)))
                  card-ids (set (map :id user-result))]
              (is (contains? card-ids (:id mb-model1)))
              (is (contains? card-ids (:id mb-model2)))
              (is (contains? card-ids (:id mb-metric1)))
              (is (contains? card-ids (:id mb-metric2))))))))))

(deftest metabot-scope-query-root-collection-test
  (testing "metabot-scope-query with root collection (null collection_id)"
    (mt/dataset test-data
      (mt/with-temp [:model/Card root-model  {:type :model, :collection_id nil}
                     :model/Card root-metric {:type :metric, :collection_id nil}
                     :model/Collection some-coll {:name "some collection"}
                     :model/Card coll-model {:type :model, :collection_id (:id some-coll)}
                     :model/Metabot metabot {:name "root metabot"
                                             :collection_id nil
                                             :use_verified_content false}]
        (testing "metabot with root collection sees all content"
          (let [result (mt/with-test-user :crowberto
                         (metabot.tools.util/get-metrics-and-models (:id metabot)))
                card-ids (set (map :id result))]
            (is (contains? card-ids (:id root-model)))
            (is (contains? card-ids (:id root-metric)))
            (is (contains? card-ids (:id coll-model)))))))))

(deftest metabot-scope-query-excludes-destination-database-cards-test
  (testing "get-metrics-and-models excludes cards backed by a destination (routed) database -- destinations
            are routing internals reachable only through their router database"
    (mt/dataset test-data
      (mt/with-temp [:model/Database router-db      {}
                     :model/Database destination-db {:router_database_id (:id router-db)}
                     :model/Card     destination-model {:type :model, :collection_id nil
                                                        :database_id (:id destination-db)}
                     :model/Card     open-model        {:type :model, :collection_id nil
                                                        :database_id (mt/id)}
                     :model/Metabot  metabot {:name "root metabot"
                                              :collection_id nil
                                              :use_verified_content false}]
        (let [result (mt/with-test-user :crowberto
                       (metabot.tools.util/get-metrics-and-models (:id metabot)))
              card-ids (set (map :id result))]
          (is (contains? card-ids (:id open-model)))
          (is (not (contains? card-ids (:id destination-model)))))))))

(deftest ^:parallel result-column-table-reference-test
  (testing "result columns name the FK that an implicitly joined column is reached through"
    (let [mp           (lib-be/application-database-metadata-provider (mt/id))
          orders-query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
      (is (=? {(mt/id :people :name)    "User"
               (mt/id :products :title) "Product"
               (mt/id :orders :total)   nil}
              (into {}
                    (map (comp (juxt :field_id :table_reference)
                               #(metabot.tools.util/->result-column orders-query %)))
                    (lib/visible-columns orders-query)))))))

(deftest metabot-verified-content-test
  (testing "metabot-scope-query with verified content filtering"
    (mt/dataset test-data
      (mt/with-premium-features #{:content-verification}
        (mt/with-temp [:model/Collection metabot-coll {:name "mb coll"}
                       :model/Card verified-model {:type :model, :collection_id (:id metabot-coll)}
                       :model/Card unverified-model {:type :model, :collection_id (:id metabot-coll)}
                       :model/Card verified-metric {:type :metric, :collection_id (:id metabot-coll)}
                       :model/Card unverified-metric {:type :metric, :collection_id (:id metabot-coll)}
                       :model/Metabot verified-metabot {:name "verified metabot"
                                                        :collection_id (:id metabot-coll)
                                                        :use_verified_content true}
                       :model/Metabot unverified-metabot {:name "unverified metabot"
                                                          :collection_id (:id metabot-coll)
                                                          :use_verified_content false}]
          ;; Mark some content as verified
          (moderation-review/create-moderation-reviews! [{:moderated_item_id (:id verified-model)
                                                          :moderated_item_type "card"
                                                          :moderator_id (mt/user->id :crowberto)
                                                          :status "verified"
                                                          :text "This is verified"}])
          (moderation-review/create-moderation-reviews! [{:moderated_item_id (:id verified-metric)
                                                          :moderated_item_type "card"
                                                          :moderator_id (mt/user->id :crowberto)
                                                          :status "verified"
                                                          :text "This is verified"}])
          (testing "metabot with use_verified_content=true sees only verified content"
            (let [result (mt/with-test-user :crowberto
                           (metabot.tools.util/get-metrics-and-models (:id verified-metabot)))
                  card-ids (set (map :id result))]
              (is (contains? card-ids (:id verified-model)))
              (is (contains? card-ids (:id verified-metric)))
              (is (not (contains? card-ids (:id unverified-model))))
              (is (not (contains? card-ids (:id unverified-metric))))))
          (testing "metabot with use_verified_content=false sees all content"
            (let [result (mt/with-test-user :crowberto
                           (metabot.tools.util/get-metrics-and-models (:id unverified-metabot)))
                  card-ids (set (map :id result))]
              (is (contains? card-ids (:id verified-model)))
              (is (contains? card-ids (:id verified-metric)))
              (is (contains? card-ids (:id unverified-model)))
              (is (contains? card-ids (:id unverified-metric)))
              (testing "Verified content comes first"
                (let [ordered-ids (map :id result)
                      verified-ids #{(:id verified-model) (:id verified-metric)}
                      unverified-ids #{(:id unverified-model) (:id unverified-metric)}]
                  (is (every? verified-ids (take 2 ordered-ids)))
                  (is (every? unverified-ids (drop 2 ordered-ids))))))))))))

(deftest metabot-verified-content-library-test
  (testing "with the :library feature, use_verified_content=true includes library-published metrics/models
            (BOT-1570), matching collections.curation/curated?"
    (mt/with-premium-features #{:library}
      (mt/with-temp [:model/Collection lib  {:type "library-metrics" :name "libcoll"}
                     :model/Collection norm {:name "normcoll"}
                     :model/Card lib-metric   {:type :metric :collection_id (:id lib)}
                     :model/Card plain-metric {:type :metric :collection_id (:id norm)}
                     :model/Metabot metabot {:name "mb" :use_verified_content true}]
        (let [ids (set (map :id (mt/with-test-user :crowberto
                                  (metabot.tools.util/get-metrics-and-models (:id metabot)))))]
          (is (contains? ids (:id lib-metric))       "library-published metric is curated")
          (is (not (contains? ids (:id plain-metric))) "plain metric is not curated"))))))

(deftest metabot-verified-content-no-feature-test
  (testing "use_verified_content=true with no curation features active returns nothing, rather than falling
            through unfiltered to uncurated content"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Collection metabot-coll {:name "mb coll"}
                     :model/Card _model  {:type :model  :collection_id (:id metabot-coll)}
                     :model/Card _metric {:type :metric :collection_id (:id metabot-coll)}
                     :model/Metabot metabot {:name "verified metabot"
                                             :collection_id (:id metabot-coll)
                                             :use_verified_content true}]
        (is (empty? (mt/with-test-user :crowberto
                      (metabot.tools.util/get-metrics-and-models (:id metabot)))))))))

(deftest get-table-filters-inactive-test
  (testing "get-table only returns active tables"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table {active-table-id :id} {:db_id db-id, :name "active_table", :active true}
                   :model/Table {inactive-table-id :id} {:db_id db-id, :name "inactive_table", :active false}]
      (mt/with-current-user (mt/user->id :crowberto)
        (is (= active-table-id (:id (metabot.tools.util/get-table active-table-id :db_id))))
        (is (thrown? clojure.lang.ExceptionInfo
                     (metabot.tools.util/get-table inactive-table-id :db_id)))))))

(deftest ^:parallel find-column-by-field-id-test
  (let [columns [{:id 301 :name "ID"}
                 {:id 302 :name "NAME"}
                 {:name "bird_count" :lib/desired-column-alias "Bird count"}
                 {:name "wing_count" :lib/source-column-alias "Wing count"}
                 {:name "number" :lib/desired-column-alias "303"}
                 {:name "id_count" :lib/desired-column-alias "301"}]]
    (are [field-id col-index] (= (get columns col-index)
                                 (metabot.tools.util/find-column-by-field-id field-id columns))
      301          0
      "302"        1
      "Bird count" 2
      "Wing count" 3
      "303"        4
      303          4
      "301"        5)
    (are [field-id] (nil? (metabot.tools.util/find-column-by-field-id field-id columns))
      999 nil "missing")))

(deftest ^:parallel column-field-ids-of-one-physical-field-test
  (testing "Later columns of one physical field get their alias, so each column has its own field ID"
    (let [columns [{:id 14 :lib/desired-column-alias "CREATED_AT"}
                   {:id 14 :lib/desired-column-alias "CREATED_AT_2"}
                   {:id 14 :lib/source-column-alias "CREATED_AT_3"}
                   {:name "count" :lib/desired-column-alias "count"}
                   {:id 15}
                   {:id 15}]]
      (is (= [14 "CREATED_AT_2" "CREATED_AT_3" "count" 15 15]
             (metabot.tools.util/column-field-ids columns)))
      (testing "and the lookup finds each column by its own field ID"
        (are [field-id col-index] (= (get columns col-index)
                                     (metabot.tools.util/find-column-by-field-id field-id columns))
          14             0
          "14"           0
          "CREATED_AT_2" 1
          "CREATED_AT_3" 2
          "count"        3
          15             4)))))

(defn- venues-name-columns
  "The columns of `card-query` that come from the VENUES `NAME` field: the first copy, then the joined copy."
  [card-query]
  (filter #(= (mt/id :venues :name) (:id %)) (lib/returned-columns card-query)))

(deftest result-column-renamed-card-column-test
  (testing "a renamed copy of a joined column gets its output name as field_id and no portable FK"
    (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query (tools.tu/venues-self-join-query)}]
      (let [mp         (mt/metadata-provider)
            card-query (lib/query mp (lib.metadata/card mp card-id))
            db-name    (t2/select-one-fn :name :model/Database :id (mt/id))
            [first-copy joined-copy] (map #(metabot.tools.util/->result-column card-query %)
                                          (venues-name-columns card-query))]
        (testing "the first copy keeps its field id and the physical path"
          (is (=? {:field_id    (mt/id :venues :name)
                   :portable_fk [db-name "PUBLIC" "VENUES" "NAME"]}
                  first-copy)))
        (testing "the joined copy is referenced by its output name"
          (is (= "NAME_2" (:field_id joined-copy)))
          (is (nil? (:portable_fk joined-copy))))))))

(deftest find-column-by-field-id-output-alias-test
  (testing "the output name of a renamed copy finds that copy, and the field id still finds the first copy"
    (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query (tools.tu/venues-self-join-query)}]
      (let [mp         (mt/metadata-provider)
            card-query (lib/query mp (lib.metadata/card mp card-id))
            columns    (lib/returned-columns card-query)
            name-of    #(:name (metabot.tools.util/find-column-by-field-id card-query % columns))]
        (is (= "NAME_2" (name-of "NAME_2")))
        (is (= "NAME" (name-of (mt/id :venues :name))))
        (is (= "NAME" (name-of (str (mt/id :venues :name)))))
        (testing "the name of a field that is not renamed is not an id"
          (is (nil? (name-of "NAME"))))))))

(deftest metric-dimensions-duplicate-fk-row-without-clause-test
  (testing "a duplicate-FK row whose field clause cannot be built keeps its Source table but gets no Reference"
    ;; Check that a duplicate-FK row without a field clause drops its portable FK and keeps its Source table.
    ;; The vars resolve at run time, so a renamed or removed var fails this test, not the namespace load.
    (let [clause-var (resolve 'metabase.metabot.tools.util/multi-fk-field-clause)
          dimensions (resolve 'metabase.metabot.tools.util/metric-dimensions)]
      (is (and clause-var dimensions) "metric-dimensions and multi-fk-field-clause exist")
      (when (and clause-var dimensions)
        (mt/with-temp [:model/Card {card-id :id} {:type :question :dataset_query (tools.tu/venues-self-join-query)}]
          (let [mp         (mt/metadata-provider)
                card-query (lib/query mp (lib.metadata/card mp card-id))
                db-name    (t2/select-one-fn :name :model/Database :id (mt/id))
                categories #(filter (fn [row] (= (mt/id :categories :name) (:field_id row))) %)]
            (doseq [[failure clause-fn] {"nil clause"       (constantly nil)
                                         "throwing clause" (fn [& _] (throw (ex-info "no path" {})))}]
              (testing failure
                (with-redefs-fn {clause-var clause-fn}
                  (fn []
                    (let [columns (lib/filterable-columns card-query)
                          rows    (categories (dimensions card-query columns columns))]
                      (is (= 2 (count rows)))
                      (is (every? #(and (nil? (:reference %)) (nil? (:portable_fk %))) rows))
                      (is (every? #(= [db-name "PUBLIC" "CATEGORIES"] (:source_table %)) rows)))))))))))))

;;; ---------------------------------------- metric sources ----------------------------------------

(deftest ^:parallel metric-required-source-classifies-definition-shapes-test
  (testing "Metric sources follow the query processor's compatibility rules"
    (are [expected stages] (= expected
                              (metabot.tools.util/metric-required-source {:dataset_query {:stages stages}}))
      {:kind :table, :table-id 5, :bare-table-only? false} [{:source-table 5}]
      {:kind :card,  :card-id 42}                          [{:source-card 42}]
      {:kind :table, :table-id 5, :bare-table-only? true}  [{:source-table 5} {}])))

(deftest ^:parallel metric-required-source-unreadable-definition-test
  (testing "A blank or unconvertible metric definition has no usable source"
    (are [card] (nil? (metabot.tools.util/metric-required-source card))
      {:dataset_query {} :table_id 5}
      ;; legacy, but unconvertible
      {:dataset_query {:type :bogus} :table_id 5}))
  (testing "A missing definition has no usable source"
    (is (nil? (metabot.tools.util/metric-required-source {:table_id 5})))))

(deftest ^:parallel metric-required-source-legacy-definition-test
  (testing "Legacy definitions are converted before classifying the source"
    (are [expected query] (= expected (metabot.tools.util/metric-required-source
                                       {:dataset_query (assoc query :database 1 :type :query)}))
      {:kind :table, :table-id 5, :bare-table-only? false} {:query {:source-table 5}}
      {:kind :card, :card-id 12}                           {:query {:source-table "card__12"
                                                                    :aggregation  [[:count]]}}
      ;; a nested `:source-query` is two stages, so the base table is the one to use
      {:kind :table, :table-id 5, :bare-table-only? true}  {:query {:source-query {:source-table 5}
                                                                    :aggregation  [[:count]]}})))

(deftest ^:parallel metric-compatible-with-stage?-test
  (testing "a single-stage table metric accepts a card over its table"
    (let [required {:kind :table, :table-id 5, :bare-table-only? false}]
      (is (true?  (metabot.tools.util/metric-compatible-with-stage? required {:stage-table-id 5})))
      (is (true?  (metabot.tools.util/metric-compatible-with-stage?
                   required {:stage-table-id 5 :stage-card-id 7})))
      (is (false? (metabot.tools.util/metric-compatible-with-stage? required {:stage-table-id 9})))))
  (testing "a multi-stage definition requires a stage directly on its base table"
    (let [required {:kind :table, :table-id 5, :bare-table-only? true}]
      (is (true?  (metabot.tools.util/metric-compatible-with-stage? required {:stage-table-id 5})))
      (is (false? (metabot.tools.util/metric-compatible-with-stage?
                   required {:stage-table-id 5 :stage-card-id 7})))))
  (testing "a nil table ID cannot identify a usable table source"
    (is (false? (metabot.tools.util/metric-compatible-with-stage?
                 {:kind :table, :table-id nil, :bare-table-only? false} {:stage-table-id nil}))))
  (testing "an unrecognized source kind throws an exception"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unrecognized metric source kind"
                          (metabot.tools.util/metric-compatible-with-stage? {:kind :bogus} {}))))
  (testing "a single-stage card metric requires the exact source card"
    (let [required {:kind :card, :card-id 42}]
      (is (true?  (metabot.tools.util/metric-compatible-with-stage? required {:stage-card-id 42})))
      (is (false? (metabot.tools.util/metric-compatible-with-stage?
                   required {:stage-card-id 43 :stage-table-id 5})))
      (is (false? (metabot.tools.util/metric-compatible-with-stage? required {:stage-table-id 5}))))))

(deftest metric-required-source-reads-both-card-shapes-test
  (testing "Toucan rows and lib metadata cards produce the same required source"
    (mt/with-temp [:model/Card {question-id :id}
                   {:name "Products question" :type :question
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :products)}}}
                   :model/Card {metric-id :id}
                   {:name "Card metric" :type :metric
                    :dataset_query {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (str "card__" question-id)
                                               :aggregation  [[:count]]}}}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [mp        (lib-be/application-database-metadata-provider (mt/id))
              t2-row    (t2/select-one :model/Card :id metric-id)
              lib-card  (lib.metadata/card mp metric-id)]
          (is (= {:kind :card, :card-id question-id}
                 (metabot.tools.util/metric-required-source t2-row)))
          (is (= {:kind :card, :card-id question-id}
                 (metabot.tools.util/metric-required-source lib-card))
              "lib metadata is read without snake_case access"))))))

(deftest ^:parallel metric-source-fields-test
  (testing "exactly one group of fields, card first, `source_unavailable` when neither source is usable"
    (are [expected input] (= expected (metabot.tools.util/metric-source-fields input))
      {:source_card_id 7, :source_card_name "Q", :source_card_portable_entity_id "eid"}
      {:source-card {:id 7, :name "Q", :entity_id "eid", :collection_id 3}, :database-name "Sample"}

      {:base_table_id 5, :base_table_name "ORDERS", :base_table_schema "PUBLIC"
       :base_table_portable_fk ["Sample" "PUBLIC" "ORDERS"]}
      {:source-table {:id 5, :schema "PUBLIC", :name "ORDERS"}, :database-name "Sample"}

      ;; no database name, no portable FK
      {:base_table_id 5, :base_table_name "ORDERS", :base_table_schema "PUBLIC"}
      {:source-table {:id 5, :schema "PUBLIC", :name "ORDERS"}}

      {:source_unavailable true}
      {:database-name "Sample"})))

(deftest declared-errors-keep-their-recovery-test
  (let [error (try
                (metabot.tools.util/wrong-source-type! {:id 1 :expected-type :metric :actual-type :question})
                (catch clojure.lang.ExceptionInfo e e))]
    (doseq [handle-error [metabot.tools.util/handle-agent-error metabot.tools.util/handle-agent-or-api-error]]
      (is (identical? error (is (thrown? clojure.lang.ExceptionInfo (handle-error error))))))))

(deftest get-metrics-and-models-follows-mark-official-test
  (mt/with-premium-features #{:content-verification :official-collections :remote-sync}
    (mt/with-temp [:model/Collection {official-id :id}   {:authority_level "official"}
                   :model/Collection {synced-id :id}     {:is_remote_synced true}
                   :model/Collection {plain-id :id}      {}
                   :model/Card       {official-card :id} {:type :model :collection_id official-id}
                   :model/Card       {synced-card :id}   {:type :model :collection_id synced-id}
                   :model/Card       {verified-card :id} {:type :model :collection_id plain-id}
                   :model/Card       {plain-card :id}    {:type :model :collection_id plain-id}
                   :model/ModerationReview _             {:moderated_item_id   verified-card
                                                          :moderated_item_type "card"
                                                          :moderator_id        (mt/user->id :crowberto)
                                                          :status              "verified"
                                                          :most_recent         true}
                   :model/Metabot    {metabot-id :id}    {:name "Curated Metabot" :use_verified_content true}]
      (let [label   {official-card :official, synced-card :synced, verified-card :verified, plain-card :plain}
            curated #(into #{} (keep (comp label :id)) (metabot.tools.util/get-metrics-and-models metabot-id))]
        (testing "while synced content is official, a curated Metabot's metrics and models are the synced ones"
          (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly true)]
            (is (= #{:synced} (curated)))))
        (testing "while synced content isn't official, they are the verified ones and those in Official collections"
          (mt/with-dynamic-fn-redefs [remote-sync/synced-content-official? (constantly false)]
            (is (= #{:official :verified} (curated)))))))))

(deftest table-metric-models-skips-a-model-that-cannot-run-test
  (testing "A model on the table that the query processor refuses is passed over for one that it runs"
    (let [mp         (mt/metadata-provider)
          venues-q   (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          model-card (fn [card-name]
                       {:name card-name :type :model :database_id (mt/id) :table_id (mt/id :venues)
                        :dataset_query venues-q})]
      ;; the refused model is created first, so it has the lower ID
      (mt/with-temp [:model/Card {refused-id :id} (model-card "Refused venues")
                     :model/Card {plain-id :id}   (model-card "Venues")]
        ;; a bare model that the user may view is not refused by the query processor, so the refusal is stubbed
        (with-redefs-fn {#'metabot.tools.util/model-runnable? (fn [_mp model-id] (not= refused-id model-id))}
          (fn []
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (mt/with-test-user :rasta
                (is (= plain-id
                       (get-in (metabot.tools.util/table-metric-models [(mt/id :venues)])
                               [(mt/id :venues) :id])))))))))))

(deftest table-metric-models-offers-only-a-model-of-every-row-test
  (testing "A model that drops or combines rows of the table is never a table metric's source"
    (let [mp         (mt/metadata-provider)
          venues-q   (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          price      (lib.metadata/field mp (mt/id :venues :price))
          model-card (fn [card-name query]
                       {:name card-name :type :model :database_id (mt/id) :table_id (mt/id :venues)
                        :dataset_query query})
          offered    #(get-in (metabot.tools.util/table-metric-models [(mt/id :venues)]) [(mt/id :venues) :id])]
      (mt/with-no-data-perms-for-all-users!
        (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        ;; the models that change rows are created first, so they have the lower IDs
        (mt/with-temp [:model/Card _ (model-card "Cheap venues" (lib/filter venues-q (lib/= price 1)))
                       :model/Card _ (model-card "Ten venues" (lib/limit venues-q 10))
                       :model/Card _ (model-card "Venues by price"
                                                 (-> venues-q (lib/aggregate (lib/count)) (lib/breakout price)))
                       :model/Card _ (model-card "Venues, then cheap ones"
                                                 (-> venues-q lib/append-stage (lib/filter (lib/= price 1))))
                       :model/Card _ (model-card "Venues with categories"
                                                 (lib/join venues-q
                                                           (lib/join-clause
                                                            (lib.metadata/table mp (mt/id :categories))
                                                            [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                    (lib.metadata/field mp (mt/id :categories :id)))])))
                       :model/Card _ (model-card "Venues with double price"
                                                 (lib/expression venues-q "Double price" (lib/* price 2)))]
          (mt/with-test-user :rasta
            (is (nil? (offered)) "no model returns every row of VENUES"))
          (testing "a model that drops a column of the table is not offered, and one that only orders the rows is"
            ;; "Venue prices" is created first, so it has the lower ID
            (mt/with-temp [:model/Card _                (model-card "Venue prices"
                                                                    (-> venues-q
                                                                        (lib/with-fields [price])
                                                                        (lib/order-by price)))
                           :model/Card {ordered-id :id} (model-card "Venues by price, ascending"
                                                                    (lib/order-by venues-q price))]
              (mt/with-test-user :rasta
                (is (= ordered-id (offered)))))))))))

(defn- venues-model-card
  "Return the row of a model on VENUES named `card-name` with the query `query`."
  [card-name query]
  {:name card-name :type :model :database_id (mt/id) :table_id (mt/id :venues) :dataset_query query})

(defn- venues-metric-card
  "Return the row of a metric on VENUES named `card-name` with the query `query`."
  [card-name query]
  {:name card-name :type :metric :database_id (mt/id) :table_id (mt/id :venues) :dataset_query query})

(defn- offered-venues-model-id
  "Return the ID of the model that [[metabot.tools.util/table-metric-models]] offers for VENUES, or nil."
  []
  (get-in (metabot.tools.util/table-metric-models [(mt/id :venues)]) [(mt/id :venues) :id]))

(defn- run-metric-on-model
  "Return the status of the metric with `metric-id` run on the model with `model-id`, or `[:failed message]`."
  [metric-id model-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (try
      (:status (qp/process-query
                (metabot.tools.util/metric-on-card-query mp model-id (lib.metadata/metric mp metric-id))))
      (catch Throwable e
        [:failed (ex-message e)]))))

(defn- with-venues-view-only!
  "Call `thunk` as rasta, who can view every table of the test database and query none, except the tables that
  `queryable-tables` names."
  [queryable-tables thunk]
  (mt/with-no-data-perms-for-all-users!
    (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
    (doseq [table queryable-tables]
      (perms/set-table-permission! (perms-group/all-users) (mt/id table) :perms/create-queries :query-builder))
    (mt/with-test-user :rasta
      (thunk))))

(defn- metric-offer
  "Return `{:offered? boolean, :on-model status}`: whether [[metabot.tools.util/metric-models]] offers the model with
  `model-id` for the metric with `metric-id` on VENUES, and the status of the metric run on that model."
  [metric-id model-id]
  {:offered? (= model-id (get-in (metabot.tools.util/metric-models {metric-id (mt/id :venues)}) [metric-id :id]))
   :on-model (run-metric-on-model metric-id model-id)})

(def ^:private latitude-not-found
  "The run status of a metric on LATITUDE on a model that does not return LATITUDE."
  [:failed #"(?s).*LATITUDE.* not found.*"])

(deftest metric-models-offers-no-model-that-leaves-out-a-column-test
  (testing "A model that leaves out a column of the table is not offered for a metric on that column"
    (let [mp       (mt/metadata-provider)
          venues-q (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          latitude (lib/sum (lib.metadata/field mp (mt/id :venues :latitude)))]
      (mt/with-temp [:model/Card {model-id :id}  (venues-model-card "Venue prices"
                                                                    (lib/with-fields venues-q
                                                                      [(lib.metadata/field mp (mt/id :venues :price))]))
                     :model/Card {metric-id :id} (venues-metric-card "Venues latitude sum"
                                                                     (lib/aggregate venues-q latitude))]
        (with-venues-view-only! []
          #(is (=? {:offered? false, :on-model latitude-not-found} (metric-offer metric-id model-id))))))))

(deftest metric-models-offers-no-model-without-a-sensitive-column-test
  (testing "A bare model leaves out a sensitive column, so it is not offered for a metric on that column"
    (let [mp       (mt/metadata-provider)
          venues-q (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          latitude (lib/sum (lib.metadata/field mp (mt/id :venues :latitude)))]
      ;; the cards are saved before the column becomes sensitive
      (mt/with-temp [:model/Card {model-id :id}  (venues-model-card "Venues" venues-q)
                     :model/Card {metric-id :id} (venues-metric-card "Venues latitude sum"
                                                                     (lib/aggregate venues-q latitude))]
        (mt/with-temp-vals-in-db :model/Field (mt/id :venues :latitude) {:visibility_type :sensitive}
          (testing "control: an admin runs the metric on the table"
            (let [fresh-mp (lib-be/application-database-metadata-provider (mt/id))
                  on-table (lib/aggregate (lib/query fresh-mp (lib.metadata/table fresh-mp (mt/id :venues)))
                                          (lib.metadata/metric fresh-mp metric-id))]
              (mt/with-test-user :crowberto
                (is (= :completed (:status (qp/process-query on-table)))))))
          (with-venues-view-only! []
            #(is (=? {:offered? false, :on-model latitude-not-found} (metric-offer metric-id model-id)))))))))

(deftest metric-models-offers-a-model-that-runs-a-joined-metric-test
  (testing "A bare model is offered for a metric that reads another table, and the metric runs on it"
    (let [mp         (mt/metadata-provider)
          venues-q   (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          categories (lib.metadata/table mp (mt/id :categories))
          ;; the category name through the implicit join on VENUES.CATEGORY_ID
          category   (m/find-first #(and (= (mt/id :venues :category_id) (:fk-field-id %))
                                         (= (mt/id :categories :name) (:id %)))
                                   (lib/filterable-columns venues-q))
          condition  (lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                            (lib.metadata/field mp (mt/id :categories :id)))
          joined-q   (lib/join venues-q (lib/with-join-fields (lib/join-clause categories [condition]) :none))
          joined-cat (m/find-first #(and (= (mt/id :categories :name) (:id %))
                                         (= :source/joins (:lib/source %)))
                                   (lib/visible-columns joined-q))]
      (mt/with-temp [:model/Card {model-id :id}    (venues-model-card "Venues" venues-q)
                     :model/Card {implicit-id :id} (venues-metric-card "Burger venues"
                                                                       (-> venues-q
                                                                           (lib/filter (lib/= category "Burger"))
                                                                           (lib/aggregate (lib/count))))
                     :model/Card {explicit-id :id} (venues-metric-card
                                                    "Venue categories"
                                                    (lib/aggregate joined-q (lib/distinct joined-cat)))]
        (is (some? category) "precondition: VENUES has an implicitly joined category name")
        (is (some? joined-cat) "precondition: the join returns the category name")
        (with-venues-view-only! [:categories]
          #(doseq [[desc metric-id] {"implicit join" implicit-id, "explicit join" explicit-id}]
             (testing desc
               (is (= {:offered? true, :on-model :completed} (metric-offer metric-id model-id))))))))))

(deftest table-metric-models-offers-no-model-with-fields-test
  (testing "A model that lists its columns is not offered, even when it lists every column of the table"
    (let [mp         (mt/metadata-provider)
          checkins-q (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
          date-id    (mt/id :checkins :date)
          columns    (lib/returned-columns checkins-q)
          model-card (fn [card-name query]
                       {:name card-name :type :model :database_id (mt/id) :table_id (mt/id :checkins)
                        :dataset_query query})
          offered    #(get-in (metabot.tools.util/table-metric-models [(mt/id :checkins)]) [(mt/id :checkins) :id])]
      (doseq [[desc query] {"every column, DATE by month" (lib/with-fields checkins-q
                                                            (mapv #(cond-> %
                                                                     (= date-id (:id %)) (lib/with-temporal-bucket :month))
                                                                  columns))
                            "every column as it is"       (lib/with-fields checkins-q columns)}]
        (testing desc
          (mt/with-temp [:model/Card _ (model-card "Checkins" query)]
            (mt/with-no-data-perms-for-all-users!
              (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
              (mt/with-test-user :rasta
                (is (nil? (offered)))))))))))

(deftest table-metric-models-guards-test
  (testing "Each guard of the model offer refuses the model by itself, when the query processor would run it"
    (let [mp       (mt/metadata-provider)
          venues-q (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
      ;; the query processor check is stubbed, so that only the guard under test can refuse the model
      (with-redefs-fn {#'metabot.tools.util/model-runnable? (constantly true)}
        (fn []
          (mt/with-non-admin-groups-no-root-collection-perms
            (mt/with-temp [:model/Collection {readable-id :id}   {}
                           :model/Collection {unreadable-id :id} {}
                           :model/Card       {model-id :id}      (assoc (venues-model-card "Venues" venues-q)
                                                                        :collection_id readable-id)]
              (perms/grant-collection-read-permissions! (perms-group/all-users) readable-id)
              (testing "control: the model is offered"
                (with-venues-view-only! []
                  #(is (= model-id (offered-venues-model-id)))))
              (testing "in curated-only mode"
                (with-venues-view-only! []
                  #(mt/with-dynamic-fn-redefs [shared/curated-only? (constantly true)]
                     (is (nil? (offered-venues-model-id))))))
              (testing "with view-data :legacy-no-self-service on the database"
                (mt/with-no-data-perms-for-all-users!
                  (perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data
                                                  :legacy-no-self-service)
                  (mt/with-test-user :rasta
                    (is (nil? (offered-venues-model-id))))))
              ;; last, since it moves the model
              (testing "with the model in a collection that the user cannot read"
                (t2/update! :model/Card :id model-id {:collection_id unreadable-id})
                (with-venues-view-only! []
                  #(is (nil? (offered-venues-model-id))))))))))))

(deftest table-metric-models-offers-a-model-stored-as-a-legacy-query-test
  (testing "A bare model whose query is a legacy MBQL map is offered"
    (mt/with-temp [:model/Card {model-id :id} (venues-model-card "Venues" {:database (mt/id)
                                                                           :type     :query
                                                                           :query    {:source-table (mt/id :venues)}})]
      (with-venues-view-only! []
        #(is (= model-id (offered-venues-model-id)))))))
