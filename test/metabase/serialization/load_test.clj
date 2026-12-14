(ns metabase.serialization.load-test
  (:require
   [clojure.test :refer :all]
   [metabase.config.core :as config]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.load :as serialization.load]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (clojure.lang MultiFn)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- export-all [model objects]
  (into [] (serialization/export model objects)))

(defn- read-batch
  "A `read-batch` that returns the entity of each key among `entities`."
  [entities]
  (partial mapv (into {} (map (juxt serialization/key-of identity)) entities)))

(defn- load-all [entities & opts]
  (apply serialization/load-all (map serialization/key-of entities) (read-batch entities) opts))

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

(defn- lint-entities
  "The lint errors of `entities`, a map from key to entity, read in the order of their keys."
  [entities]
  (serialization/lint-all (vec (keys entities))
                          (fn [ks] (mapv #(if (= :unreadable %) (throw (ex-info "unreadable" {})) (entities %)) ks))))

(def ^:private no-model-message
  "The entity names no model: the last item of its serdes/meta needs a model, such as `model: Collection`")

(deftest lint-all-test
  (testing (str "returns the error of each key whose entity fails to read, is empty, names no model or one that "
                "serialization does not support, is a Setting, or doesn't match its model's schema, and none for an "
                "HTTP action, which an import leaves out")
    (is (=? [{:key :invalid :type :invalid-entity :error #(= {:name ["should be a string" "non-blank string"]}
                                                             (:error (ex-data %)))}
             {:key :empty :type :unreadable-entity :error #(= "The file holds no entity: it is empty or holds only comments"
                                                              (ex-message %))}
             {:key :no-model :type :unreadable-entity :error #(= no-model-message (ex-message %))}
             {:key :bad-meta :type :unreadable-entity :error #(= no-model-message (ex-message %))}
             {:key :unknown :type :invalid-entity :error #(= "serdes/meta names the model NoSuchModel, which serialization does not support"
                                                             (ex-message %))}
             {:key :setting :type :invalid-entity :error #(= "A Setting belongs in settings.yaml: an import skips a Setting in an entity file"
                                                             (ex-message %))}
             {:key :unreadable :type :unreadable-entity :error #(= "unreadable" (ex-message %))}]
            (lint-entities (array-map
                            :valid      {:serdes/meta [{:model "Collection"}] :entity_id (eid \a) :name "coll"}
                            :invalid    {:serdes/meta [{:model "Collection"}] :entity_id (eid \b) :name 42}
                            :http       {:serdes/meta [{:model "Action"}] :entity_id (eid \c) :type "http" :name 42}
                            :empty      nil
                            :no-model   {:entity_id (eid \d) :name "coll"}
                            :bad-meta   {:serdes/meta [{:model 42}] :entity_id (eid \e) :name "coll"}
                            :unknown    {:serdes/meta [{:model "NoSuchModel"}] :entity_id (eid \f) :name "coll"}
                            :setting    {:serdes/meta [{:model "Setting"}] :key "site-name" :value "Settings file"}
                            :unreadable nil))))))

(deftest lint-all-entity-id-test
  (testing "returns an error for each entity of a model found by entity_id that has none, or one not 21 characters long"
    (let [fix "give it a unique one of 21 characters, so that the next import updates the entity this one creates"]
      (is (=? [{:key :none :type :missing-entity-id :error #(= (str "The entity has no entity_id: " fix) (ex-message %))}
               {:key :short :type :missing-entity-id :error #(= (str "The entity_id \"" (subs (eid \b) 1) "\" is not 21 characters long: " fix)
                                                                (ex-message %))}]
              (lint-entities (array-map
                              :none  {:serdes/meta [{:model "Collection"}] :name "coll"}
                              :short {:serdes/meta [{:model "Collection"}] :entity_id (subs (eid \b) 1) :name "coll"}
                              :valid {:serdes/meta [{:model "Collection"}] :entity_id (eid \c) :name "coll"}
                              :named {:serdes/meta [{:model "Database"}] :name "db" :engine "h2"
                                      :created_at "2025-01-01T00:00:00.000000Z"})))))))

(deftest lint-all-duplicate-entity-test
  (testing "returns an error for each key whose entity another key also holds, naming the other keys"
    (let [coll   {:serdes/meta [{:model "Collection"}] :entity_id (eid \a) :name "coll"}
          other  (assoc coll :entity_id (eid \b))
          broken (assoc coll :name 42)
          fix    ": an import loads only one of them, so keep one file for each entity"]
      (is (=? [{:key "a.yaml" :type :duplicate-entity :error #(= (str "The entity is also in b.yaml, d.yaml" fix) (ex-message %))}
               {:key "b.yaml" :type :duplicate-entity :error #(= (str "The entity is also in a.yaml, d.yaml" fix) (ex-message %))}
               {:key "c.yaml" :type :invalid-entity}
               {:key "d.yaml" :type :duplicate-entity :error #(= (str "The entity is also in a.yaml, b.yaml" fix) (ex-message %))}]
              (lint-entities (array-map "a.yaml" coll
                                        "b.yaml" coll
                                        "c.yaml" broken
                                        "d.yaml" coll
                                        "e.yaml" other)))))))

(deftest lint-all-keeps-unknown-models-out-of-the-spec-cache-test
  (testing "linting an entity of an unknown model leaves the model out of the method cache of the spec lookup"
    (let [model   (keyword "model" (str "NoSuchModel" (random-uuid)))
          cache   (doto (.getDeclaredField MultiFn "methodCache") (.setAccessible true))
          entity  {:serdes/meta [{:model (name model)}] :entity_id (eid \a) :name "coll"}]
      (serialization/lint-all [:unknown] (fn [ks] (mapv (constantly entity) ks)))
      (is (not (contains? (.get cache serialization.spec/spec) model))))))

(defn- normalize-all [entities]
  (serialization/normalize-all (map serialization/key-of entities) (read-batch entities)))

(defn- file-contents [files]
  (into {} (map (juxt :path :content)) files))

(defn- exported-collection-files
  "The `{path content}` of the YAML files an export writes for the Collections with the entity ids `eids`."
  [eids]
  (let [entities (export-all :model/Collection (t2/select :model/Collection :entity_id [:in eids]))]
    (zipmap (serialization/entity-file-paths (serialization/file-namer) entities)
            (map serialization/entity-yaml entities))))

(deftest normalize-all-test
  (let [parent                 {:serdes/meta [{:model "Collection"}] :entity_id (eid \p) :name "Normalized parent"}
        child                  {:serdes/meta [{:model "Collection"}] :entity_id (eid \q) :name "Normalized child"
                                :parent_id   (eid \p)}
        {:keys [files errors]} (normalize-all [child parent])]
    (testing "imports nothing"
      (is (= [] errors))
      (is (not (t2/exists? :model/Collection :entity_id [:in [(eid \p) (eid \q)]]))))
    (testing "returns the files an export writes once the entities are imported, with the columns the import derives"
      (is (=? {"collections/main/normalized_parent.yaml"                  #"(?ms).*^slug: normalized_parent$.*"
               "collections/main/normalized_parent/normalized_child.yaml" #"(?ms).*^slug: normalized_child$.*"}
              (file-contents files)))
      (try
        (load-all [child parent])
        (is (= (exported-collection-files [(eid \p) (eid \q)])
               (file-contents files)))
        (finally
          (t2/delete! :model/Collection :entity_id [:in [(eid \q) (eid \p)]])))))
  (testing "returns the error of each entity that fails to load, by its key"
    (let [orphan {:serdes/meta [{:model "Collection"}] :entity_id (eid \o) :name "orphan" :parent_id (eid \x)}]
      (is (=? {:files  []
               :errors [{:key   [:model/Collection (eid \o)]
                         :type  :unloadable-entity
                         :error #(re-find #"Collection \"x+\" was not found" (ex-message (ex-cause %)))}]}
              (normalize-all [orphan])))))
  (testing "returns an error for each entity the import skips"
    (let [http-action {:serdes/meta [{:model "Action"}] :entity_id (eid \h) :type "http" :name "skipped"}]
      (is (=? {:files  []
               :errors [{:key   [:model/Action (eid \h)]
                         :type  :unloadable-entity
                         :error #(= (str "The import skips this entity, so there is no file for it: this version of "
                                         "Metabase does not load entities of this kind, such as HTTP actions")
                                    (ex-message %))}]}
              (normalize-all [http-action])))))
  (testing "returns an error for each entity that loads without a row to export"
    (let [coll {:serdes/meta [{:model "Collection"}] :entity_id (eid \n) :name "no row"}]
      (mt/with-dynamic-fn-redefs [serialization.load/export-loaded (constantly [])]
        (is (=? {:files  []
                 :errors [{:key   [:model/Collection (eid \n)]
                           :type  :unloadable-entity
                           :error #(= "The import finds no row for this entity once it loads it, so there is no file for it"
                                      (ex-message %))}]}
                (normalize-all [coll])))))))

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
