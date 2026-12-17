(ns metabase.serialization.load-test
  (:require
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.models.schema :as models.schema]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- export-all [model objects]
  (into [] (serialization/export model objects)))

(defn- load-all [entities & opts]
  (apply serialization/load-all
         (map serialization/key-of entities)
         (partial mapv (into {} (map (juxt serialization/key-of identity)) entities))
         opts))

(defn- eid [c]
  (apply str (repeat 21 c)))

(deftest import-order-test
  (testing "every entity loads after what it depends on, and a cycle loads stripped first"
    (let [coll      {:serdes/meta [{:model "Collection"}] :entity_id (eid \a)}
          dashboard {:serdes/meta   [{:model "Dashboard"}]
                     :entity_id     (eid \b)
                     :collection_id (eid \a)
                     :dashcards     [{:entity_id (eid \d) :card_id (eid \c)}]}
          card      {:serdes/meta   [{:model "Card"}]
                     :entity_id     (eid \c)
                     :collection_id (eid \a)
                     :dashboard_id  (eid \b)}
          by-key    (into {} (map (juxt serialization/key-of identity)) [card dashboard coll])
          order     (serialization/load-order (keys by-key) (partial mapv by-key))]
      (is (= :model/Collection (:model (first order))))
      (is (=? [{:model :model/Collection}
               {:model :model/Card :strip #{:dashboard_id :document_id :parameters}}
               {:model :model/Dashboard :strip nil}
               {:model :model/Card :strip nil}]
              order))
      (is (= [[:model/Card (eid \c)]] (:keys (second order)))))))

(deftest import-all-round-trip-test
  (testing "a collection with a dashboard and its card exports and imports back into one transaction"
    (mt/with-temp [:model/Collection    {coll-id :id :as coll} {:name "serdes load"}
                   :model/Card          {card-id :id :as card} {:collection_id coll-id :name "card"}
                   :model/Dashboard     {dash-id :id :as dash} {:collection_id coll-id :name "dash"}
                   :model/DashboardCard _                      {:dashboard_id dash-id :card_id card-id}]
      (let [exported (concat (export-all :model/Collection [coll])
                             (export-all :model/Card [card])
                             (export-all :model/Dashboard [dash]))]
        (t2/update! :model/Card :id card-id {:name "changed"})
        (t2/delete! :model/DashboardCard :dashboard_id dash-id)
        (is (= [] (load-all exported)))
        (is (= "card" (t2/select-one-fn :name :model/Card :id card-id)))
        (is (= [card-id] (t2/select-fn-vec :card_id :model/DashboardCard :dashboard_id dash-id)))))))

(deftest import-all-continue-on-error-test
  (testing "an entity that fails to load is left out with its error, and the rest loads"
    (mt/with-temp [:model/Collection {coll-id :id :as coll} {:name "serdes load"}
                   :model/Card       card                   {:collection_id coll-id :name "card"}]
      (let [[exported-card] (export-all :model/Card [card])
            broken          (-> exported-card
                                (assoc :entity_id (eid \x) :serdes/meta [{:model "Card"}])
                                (assoc :dataset_query {:lib/type :mbql/query :stages "not stages"}))]
        (t2/update! :model/Card :id (:id card) {:name "changed"})
        (let [errors (load-all [exported-card broken] :continue-on-error true)]
          (is (= 1 (count errors)))
          (is (= "card" (t2/select-one-fn :name :model/Card :id (:id card))))
          (is (not (t2/exists? :model/Card :entity_id (eid \x))))))
      (testing "and without continue-on-error, the whole import rolls back"
        (let [[exported-card] (export-all :model/Card [card])]
          (t2/update! :model/Card :id (:id card) {:name "changed again"})
          (is (thrown? Exception (load-all [exported-card (assoc exported-card :entity_id (eid \y)
                                                                 :serdes/meta [{:model "Card"}]
                                                                 :dataset_query {:lib/type :mbql/query
                                                                                 :stages   "x"})])))
          (is (= "changed again" (t2/select-one-fn :name :model/Card :id (:id card)))))
        (is (some? coll))))))

(deftest import-malformed-references-test
  (testing "an entity whose references can't be read is left out with its error, and the rest loads"
    (mt/with-temp [:model/Card card {:name "card"}]
      (let [[exported-card] (export-all :model/Card [card])]
        (doseq [[k malformed] {:dataset_query          {:lib/type :mbql/query, :stages "x"}
                               :parameters             "x"
                               :parameter_mappings     1
                               :visualization_settings "x"}]
          (testing k
            (t2/update! :model/Card :id (:id card) {:name "changed"})
            (is (= 1 (count (load-all [(assoc exported-card :entity_id (eid \x) k malformed) exported-card]
                                      :continue-on-error true))))
            (is (= "card" (t2/select-one-fn :name :model/Card :id (:id card))))
            (is (not (t2/exists? :model/Card :entity_id (eid \x))))))))))

(defn- max-id [table]
  (or (:id (t2/query-one {:select [[[:max :id] :id]] :from [table]})) 0))

(deftest continue-on-error-records-only-what-loads-test
  (testing "a batch that fails after writing rows and reloads one entity at a time records only the rows that stay"
    (mt/with-premium-features #{:change-log}
      (mt/with-temp [:model/Collection    {coll-id :id}          {:name "serdes load"}
                     :model/Dashboard     {dash-id :id :as dash} {:collection_id coll-id :name "dash"}
                     :model/DashboardCard _                      {:dashboard_id dash-id}]
        (let [[exported] (export-all :model/Dashboard [dash])
              good       (assoc exported :entity_id (eid \v) :name "serdes good" :dashcards [])
              broken     (-> exported
                             (assoc :entity_id (eid \w) :name "serdes broken")
                             (update :dashcards (partial mapv #(assoc % :entity_id (eid \u) :card_id (eid \m)))))
              top-log    (max-id (t2/table-name :model/ChangeLog))
              top-rev    (max-id (t2/table-name :model/Revision))]
          (try
            (mt/with-current-user (mt/user->id :crowberto)
              (is (= 1 (count (load-all [good broken] :continue-on-error true)))))
            (let [good-id (t2/select-one-pk :model/Dashboard :entity_id (eid \v))]
              (is (some? good-id))
              (is (not (t2/exists? :model/Dashboard :entity_id (eid \w))))
              (when config/ee-available?
                (is (= #{good-id}
                       (into #{} (map :row_id) (t2/query {:select [:row_id]
                                                          :from   [(t2/table-name :model/ChangeLog)]
                                                          :where  [:and [:> :id top-log] [:= :table_name "report_dashboard"]]})))))
              (is (= #{good-id}
                     (t2/select-fn-set :model_id :model/Revision :model "Dashboard" :id [:> top-rev]))))
            (finally
              (t2/delete! :model/Dashboard :entity_id [:in [(eid \v) (eid \w)]]))))))))

(deftest local-rows-test
  (testing "finds the local row each exported entity matches, without creating what it refers to"
    (mt/with-temp [:model/Collection {coll-id :id :as coll} {:name "serdes local rows"}]
      (let [[exported] (export-all :model/Collection [coll])
            missing    (assoc exported :entity_id (eid \z) :personal_owner_id "nobody@example.com")]
        (is (= [coll-id nil] (map :id (serialization/local-rows :model/Collection [exported missing]))))
        (is (not (t2/exists? :model/User :email "nobody@example.com")))))))

(deftest stripped-load-keeps-stripped-columns-test
  (testing "loading an entity without the keys that close a cycle leaves those columns of its local row as they are"
    (mt/with-temp [:model/Collection {coll-id :id :as coll} {:name "serdes stripped"}
                   :model/Dashboard  {dash-id :id :as dash} {:collection_id coll-id
                                                             :name          "dash"
                                                             :parameters    [{:id "p1" :name "Category" :slug "category"
                                                                              :type "string/="}]}]
      (let [[exported] (export-all :model/Dashboard [dash])
            stripped   (-> exported
                           (dissoc :parameters :dashcards)
                           (assoc :name "renamed" :serdes/stripped #{:parameters :dashcards}))]
        (serialization/load :model/Dashboard [stripped])
        (is (=? {:name "renamed" :parameters [{:id "p1"}]} (t2/select-one :model/Dashboard :id dash-id)))
        (is (some? coll))))))

(defn- dashboard-revisions
  "The objects of the Revisions of the Dashboard with `dash-id`, oldest first."
  [dash-id]
  (mapv :object (t2/select :model/Revision :model "Dashboard" :model_id dash-id {:order-by [[:id :asc]]})))

(deftest dashboard-import-writes-parts-with-dashboard-test
  (testing "importing a Dashboard writes its tabs, dashcards and series after it, then records an update of the Dashboard"
    (mt/with-temp [:model/Collection          {coll-id :id}          {:name "serdes parts"}
                   :model/Card                {card-id :id}          {:collection_id coll-id}
                   :model/Card                {series-id :id}        {:collection_id coll-id}
                   :model/Dashboard           {dash-id :id :as dash} {:collection_id coll-id :name "dash"}
                   :model/DashboardTab        {tab-id :id}           {:dashboard_id dash-id :name "Tab" :position 0}
                   :model/DashboardCard       {dashcard-id :id}      {:dashboard_id dash-id :card_id card-id
                                                                      :dashboard_tab_id tab-id :row 0 :col 0}
                   :model/DashboardCard       _                      {:dashboard_id dash-id :card_id card-id
                                                                      :dashboard_tab_id tab-id :row 1 :col 0}
                   :model/DashboardCardSeries _                      {:dashboardcard_id dashcard-id :card_id series-id
                                                                      :position 0}]
      (let [[exported] (export-all :model/Dashboard [dash])
            import!    (fn [entity]
                         (mt/with-current-user (mt/user->id :crowberto)
                           (serialization/load :model/Dashboard [entity])))]
        (testing "as a new Dashboard"
          (mt/with-model-cleanup [:model/Dashboard :model/Revision]
            (let [fresh    (-> exported
                               (assoc :entity_id (eid \n) :name "fresh")
                               (assoc-in [:tabs 0 :entity_id] (eid \t))
                               (update :dashcards #(mapv (fn [dashcard e]
                                                           (assoc dashcard :entity_id (eid e) :dashboard_tab_id (eid \t)))
                                                         % [\p \q])))
                  _        (import! fresh)
                  new-id   (t2/select-one-pk :model/Dashboard :entity_id (eid \n))
                  new-tab  (t2/select-one-pk :model/DashboardTab :dashboard_id new-id)]
              (is (=? [{:name "fresh" :tabs [] :cards []}
                       {:name  "fresh"
                        :tabs  [{:id new-tab :name "Tab"}]
                        :cards [{:dashboard_tab_id new-tab :row 0 :series [series-id]}
                                {:dashboard_tab_id new-tab :row 1 :series []}]}]
                      (dashboard-revisions new-id)))
              (is (= #{(eid \p) (eid \q)} (t2/select-fn-set :entity_id :model/DashboardCard :dashboard_id new-id))))))
        (testing "over the Dashboard"
          (mt/with-model-cleanup [:model/Revision]
            (testing "unchanged, recording nothing"
              (import! exported)
              (is (= [] (dashboard-revisions dash-id))))
            (testing "with only a dashcard changed, as one update of the Dashboard"
              (import! (assoc-in exported [:dashcards 1 :col] 4))
              (is (=? [{:cards [{:row 0 :col 0 :series [series-id]} {:row 1 :col 4}]}] (dashboard-revisions dash-id))))
            (testing "with a dashcard removed"
              (import! (update exported :dashcards (comp vec butlast)))
              (is (=? [{:cards [{:col 0} {:col 4}]} {:cards [{:id dashcard-id :series [series-id]}]}]
                      (dashboard-revisions dash-id)))
              (is (= [dashcard-id] (t2/select-pks-vec :model/DashboardCard :dashboard_id dash-id))))
            (testing "with a column and a dashcard changed, as two updates of the Dashboard"
              (import! (-> exported (assoc :name "renamed") (update :dashcards (comp vec butlast))
                           (assoc-in [:dashcards 0 :col] 2)))
              (is (=? [{} {} {:name "renamed" :cards [{:col 0}]} {:name "renamed" :cards [{:col 2}]}]
                      (dashboard-revisions dash-id))))))))))

(deftest dashboard-import-links-click-behavior-to-own-tab-test
  (testing "importing a dashcard whose click behaviour links to a tab of its Dashboard stores the id of that tab"
    (mt/with-temp [:model/Collection    {coll-id :id}          {:name "serdes tab link"}
                   :model/Card          {card-id :id}          {:collection_id coll-id}
                   :model/Dashboard     {dash-id :id :as dash} {:collection_id coll-id :name "dash"}
                   :model/DashboardCard _                      {:dashboard_id dash-id :card_id card-id :row 0 :col 0}]
      (let [[exported] (export-all :model/Dashboard [dash])
            with-link  (fn [entity dash-eid]
                         (-> entity
                             (assoc :tabs [{:serdes/meta [{:model "DashboardTab"}] :entity_id (eid \k) :name "New" :position 0}])
                             (update :dashcards (partial mapv #(assoc %
                                                                      :dashboard_tab_id (eid \k)
                                                                      :visualization_settings
                                                                      {:click_behavior {:type     "link"
                                                                                        :linkType "dashboard"
                                                                                        :targetId dash-eid
                                                                                        :tabId    (eid \k)}})))))
            link-of    (fn [dashboard-id]
                         (get-in (t2/select-one :model/DashboardCard :dashboard_id dashboard-id)
                                 [:visualization_settings :click_behavior]))]
        (testing "over the Dashboard"
          (serialization/load :model/Dashboard [(with-link exported (:entity_id dash))])
          (let [tab-id (t2/select-one-pk :model/DashboardTab :dashboard_id dash-id)]
            (is (pos-int? tab-id))
            (is (=? {:targetId dash-id :tabId tab-id} (link-of dash-id)))))
        (testing "as a new Dashboard linking to itself"
          (mt/with-model-cleanup [:model/Dashboard]
            (serialization/load :model/Dashboard [(-> (with-link exported (eid \j))
                                                      (assoc :entity_id (eid \j) :name "fresh")
                                                      (assoc-in [:tabs 0 :entity_id] (eid \i))
                                                      (update :dashcards (partial mapv #(-> %
                                                                                            (assoc :entity_id (eid \h) :dashboard_tab_id (eid \i))
                                                                                            (assoc-in [:visualization_settings :click_behavior :tabId] (eid \i))))))])
            (let [new-id (t2/select-one-pk :model/Dashboard :entity_id (eid \j))
                  tab-id (t2/select-one-pk :model/DashboardTab :dashboard_id new-id)]
              (is (=? {:targetId new-id :tabId tab-id} (link-of new-id))))))))))

(deftest dashboard-import-resolves-detail-dashcard-test
  (testing "importing a new Dashboard whose dashcard names another of its dashcards stores the id of that dashcard"
    (mt/with-temp [:model/Collection    {coll-id :id}              {:name "serdes detail dashcard"}
                   :model/Dashboard     {dash-id :id :as dash}     {:collection_id coll-id :name "dash"}
                   :model/DashboardCard {detail-id :id}            {:dashboard_id dash-id :entity_id (eid \b) :row 1}
                   :model/DashboardCard _                          {:dashboard_id dash-id
                                                                    :entity_id    (eid \a)
                                                                    :row          0
                                                                    :visualization_settings
                                                                    {:click_behavior {:type                   "action"
                                                                                      :actionType             "update"
                                                                                      :objectDetailDashCardId detail-id}}}]
      (let [[exported]  (export-all :model/Dashboard [dash])
            detail-of   #(t2/select-one-fn (comp :objectDetailDashCardId :click_behavior :visualization_settings)
                                           :model/DashboardCard :entity_id (eid \a))]
        (is (= (eid \b)
               (get-in exported [:dashcards 0 :visualization_settings :click_behavior :objectDetailDashCardId])))
        (t2/delete! :model/DashboardCard :dashboard_id dash-id)
        (is (= [] (load-all [(dissoc exported :collection_id)])))
        (is (= (t2/select-one-pk :model/DashboardCard :entity_id (eid \b))
               (detail-of)))
        (is (pos-int? (detail-of)))))))

(deftest import-without-creator-test
  (mt/with-temp [:model/Collection {coll-id :id} {:name "serdes creator"}
                 :model/Card       card          {:collection_id coll-id :name "card"}]
    (let [[exported] (export-all :model/Card [card])
          without    (fn [c] (-> exported (assoc :entity_id (eid c)) (dissoc :creator_id)))
          creator-of (fn [c] (t2/select-one-fn :creator_id :model/Card :entity_id (eid c)))]
      (mt/with-model-cleanup [:model/Card]
        (testing "an entity that names no creator is created by the user who imports it"
          (mt/with-current-user (mt/user->id :rasta)
            (is (= [] (load-all [(without \r)]))))
          (is (= (mt/user->id :rasta) (creator-of \r))))
        (testing "and by the internal user when no user imports it"
          (is (= [] (load-all [(without \i)])))
          (is (= config/internal-mb-user-id (creator-of \i))))
        (testing "or when an API key imports it, whose user is no person"
          (mt/with-temp [:model/User {api-key-user-id :id} {:type       :api-key
                                                            :email      "api-key-user-creator@api-key.invalid"
                                                            :first_name "Creator key"
                                                            :last_name  ""}]
            (mt/with-current-user api-key-user-id
              (is (= [] (load-all [(without \a)]))))
            (is (= config/internal-mb-user-id (creator-of \a)))))
        (testing "while an entity that names its creator keeps it"
          (mt/with-current-user (mt/user->id :rasta)
            (is (= [] (load-all [(-> exported (assoc :entity_id (eid \k)) (assoc :creator_id "crowberto@metabase.com"))]))))
          (is (= (mt/user->id :crowberto) (creator-of \k))))))))

(deftest reimport-keeps-creator-test
  (testing "importing an entity again keeps the creator of its row"
    (mt/with-temp [:model/Collection {coll-id :id} {:name "serdes creator kept"}
                   :model/Card       card          {:collection_id coll-id :name "card"}
                   :model/Segment    segment       {}]
      (mt/with-model-cleanup [:model/Card :model/Segment]
        (doseq [[model row c] [[:model/Card card \n] [:model/Segment segment \s]]]
          (testing model
            (let [[exported] (export-all model [row])
                  file       (-> exported (assoc :entity_id (eid c)) (dissoc :creator_id))
                  creator-of #(t2/select-one-fn :creator_id model :entity_id (eid c))]
              (mt/with-current-user (mt/user->id :rasta)
                (is (= [] (load-all [file]))))
              (is (= (mt/user->id :rasta) (creator-of)))
              (testing "when another user imports a file that names no creator"
                (mt/with-current-user (mt/user->id :lucky)
                  (is (= [] (load-all [file]))))
                (is (= (mt/user->id :rasta) (creator-of))))
              (testing "when the file names another creator"
                (is (= [] (load-all [(assoc file :creator_id "crowberto@metabase.com")])))
                (is (= (mt/user->id :rasta) (creator-of)))))))))))

(deftest creator-id-default-only-in-files-test
  (testing "a creator outside a file, a user id, takes no default"
    (mt/with-current-user (mt/user->id :rasta)
      (is (nil? (:creator_id (lib/normalize [:map [:creator_id ::models.schema/creator-id]] {:creator_id nil})))))))
