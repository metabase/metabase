(ns metabase-enterprise.serialization.v2.e2e-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.serialization.v2.e2e-test]}}}}}}
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.serialization.cmd :as cmd]
   [metabase-enterprise.serialization.dump :as dump]
   [metabase-enterprise.serialization.test-util :as ts]
   [metabase-enterprise.serialization.v2.extract :as extract]
   [metabase-enterprise.serialization.v2.ingest :as ingest]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase-enterprise.serialization.v2.select :as select]
   [metabase-enterprise.serialization.v2.storage :as storage]
   [metabase-enterprise.serialization.v2.storage.files :as storage.files]
   [metabase.collections.core :as collections]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.events.core :as events]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.model-persistence.settings :as model-persistence.settings]
   [metabase.queries.card-schema :as card-schema]
   [metabase.queries.models.card :as queries.card]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.search.core :as search]
   [metabase.serialization.core :as serialization]
   [metabase.settings.core :as setting]
   [metabase.sync.core :as sync]
   [metabase.sync.sync :as sync.sync]
   [metabase.test :as mt]
   [metabase.test.generate :as test-gen]
   [metabase.users.models.user]
   [metabase.util.malli.registry :as mr]
   [metabase.util.yaml :as yaml]
   [metabase.warehouses.serialization :as warehouses.serialization]
   [reifyhealth.specmonstah.core :as rs]
   [toucan2.core :as t2])
  (:import
   (java.io File)
   (java.nio.file Path)))

(set! *warn-on-reflection* true)

(comment metabase.users.models.user/keep-me)

;; `reindex!` below is ok in a parallel test since it's not actually executing anything.
;; Many tests here rely on the H2 test-data database via Card defaults, so we keep the H2 guard
;; off and extract with `:include-h2?` (production keeps it filtered).
(use-fixtures :each (fn [thunk]
                      (mt/with-dynamic-fn-redefs [search/reindex! (constantly nil)
                                                  warehouses.serialization/assert-not-h2! (constantly nil)]
                        (thunk))))

(defn- dir->contents-set [p ^File dir]
  (->> dir
       .listFiles
       (filter p)
       (map #(.getName ^File %))
       set))

(defn- dir->file-set [^File dir]
  (dir->contents-set #(.isFile ^File %) dir))

(defn- dir->dir-set [^File dir]
  (dir->contents-set #(.isDirectory ^File %) dir))

(defn- subdirs [^File dir]
  (->> dir
       .listFiles
       (remove #(.isFile ^File %))))

(defn- by-model [entities model-name]
  (filter #(-> % :serdes/meta last :model (= model-name))
          entities))

(defn- yaml-model-at
  "Read a YAML file and return its serdes model name."
  [^File base-dir path-vec]
  (-> (apply io/file base-dir path-vec) yaml/from-file :serdes/meta last :model))

(defn- file-set [^File dir]
  (let [^Path base (.toPath dir)]
    (set (for [^File file (file-seq dir)
               :when (.isFile file)
               :let [rel (.relativize base (.toPath file))]]
           (mapv str rel)))))

(defn- random-keyword
  ([prefix n] (random-keyword prefix n 0))
  ([prefix n floor] (keyword (str (name prefix) (+ floor (rand-int n))))))

(defn- random-fks
  "Generates a specmonstah query with the :refs populated with the randomized bindings.
  `(random-fks {:spec-gen {:foo :bar}}
               {:creator_id [:u 10]
                :db_id      [:db 20 15]})`
  this will return a query like:
  `{:spec-gen {:foo :bar}
    :refs {:creator_id :u6  :db_id 17}}`

  The bindings map has the same keys as `:refs`, but the values are `[base-keyword width]` pairs or
  `[base-keyword width floor]` triples. These are passed to [[random-keyword]]."
  [base bindings]
  (update base :refs merge (m/map-vals #(apply random-keyword %) bindings)))

(defn- many-random-fks [n base bindings]
  (vec (repeatedly n #(vector 1 (random-fks base bindings)))))

(defn- table->db [{:keys [table_id] :as refs}]
  (let [table-number (-> table_id
                         name
                         (subs 1)
                         (Integer/parseInt))]
    (assoc refs :database_id (keyword (str "db" (quot table-number 10))))))

(defn- clean-entity
  "Removes any comparison-confounding fields, like `:created_at`."
  [entity]
  (dissoc entity :created_at :result_metadata))

;; one generated random dump feeds all storage+ingestion assertions; splitting regenerates it per test
#_{:clj-kondo/ignore [:metabase/i-like-making-cams-eyes-bleed-with-horrifically-long-tests]}
(deftest e2e-storage-ingestion-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (let [extraction (atom nil)
          entities   (atom nil)]
      (ts/with-dbs [source-db dest-db]
        ;; TODO Generating some nested collections would make these tests more robust, but that's difficult.
        ;; There are handwritten tests for storage and ingestion that check out the nesting, at least.
        (ts/with-db source-db
          (testing "insert"
            (test-gen/insert!
             {;; Actions are special case where there is a 1:1 relationship between an action and an action subtype (query or implicit)
              ;; We generate 10 actions for each subtype, and 10 of each subtype.
              ;; actions 0-9 are query actions, and 10-19 are implicit actions.
              :action                  (apply concat
                                              (for [type [:query :implicit]]
                                                (many-random-fks 10
                                                                 {:spec-gen {:type type}}
                                                                 {:model_id   [:sm 10]
                                                                  :creator_id [:u 10]})))
              :query-action            (map-indexed
                                        (fn [idx x]
                                          (assoc-in x [1 :refs :action_id] (keyword (str "action" idx))))
                                        (many-random-fks 10 {} {:database_id [:db 10]}))
              :implicit-action         (map-indexed
                                        (fn [idx x]
                                          (update-in x [1 :refs]
                                                     (fn [refs]
                                                       (assoc refs :action_id (keyword (str "action" (+ 10 idx)))))))
                                        (many-random-fks 10 {} {}))
              :collection              [[100 {:refs     {:personal_owner_id ::rs/omit}}]
                                        [10  {:refs     {:personal_owner_id ::rs/omit}
                                              :spec-gen {:namespace :snippets}}]]
              ;; serdes skips H2 databases at extract, so force :postgres here
              :database                [[10 {:spec-gen {:engine :postgres}}]]
              ;; Tables are special - we define table 0-9 under db0, 10-19 under db1, etc. The :card spec below
              ;; depends on this relationship.
              :table                   (into [] (for [db [:db0 :db1 :db2 :db3 :db4 :db5 :db6 :db7 :db8 :db9]]
                                                  [10 {:refs {:db_id db}}]))
              :field                   (many-random-fks 1000 {} {:table_id [:t 100]})
              :core-user               [[100]]
              :card                    (mapv #(update-in % [1 :refs] table->db)
                                             (many-random-fks
                                              100
                                              {:spec-gen {:dataset_query {:database 1
                                                                          :type     :native
                                                                          :native   {:query "SELECT * FROM whatever;"}}
                                                          :type          :model}}
                                              {:table_id      [:t    100]
                                               :collection_id [:coll 100]
                                               :creator_id    [:u    10]}))
              ;; Simple model is primary used for actions.
              ;; We can't use :card for actions because implicit actions require the model's query to contain
              ;; nothing but a source table
              :simple-model            (mapv #(update-in % [1 :refs] table->db)
                                             (many-random-fks
                                              10
                                              {:spec-gen {:dataset_query {:database 1
                                                                          :query {:source-table 3}
                                                                          :type :query}
                                                          :type          :model}}
                                              {:table_id      [:t    10]
                                               :collection_id [:coll 10]
                                               :creator_id    [:u    10]}))
              :dashboard               (concat (many-random-fks 100 {} {:collection_id [:coll 100]
                                                                        :creator_id    [:u    10]})
                                               ;; create some root collection dashboards
                                               (many-random-fks 50 {} {:creator_id    [:u 10]}))
              :dashboard-card          (many-random-fks 300 {} {:card_id      [:c 100]
                                                                :dashboard_id [:d 100]})
              :dimension               (vec (concat
                                             (vec (repeatedly 20 #(let [f (random-keyword :field 1000)]
                                                                    [1 {:refs {:field_id                f
                                                                               :human_readable_field_id f}}])))
                                             ;; 20 with just :field_id
                                             (many-random-fks 20 {:refs {:human_readable_field_id ::rs/omit}}
                                                              {:field_id [:field 1000]})))
              :segment                 (many-random-fks 30 {:spec-gen {:definition {:lib/type :mbql/query
                                                                                    :database 1
                                                                                    :stages   [{:lib/type     :mbql.stage/mbql
                                                                                                :source-table 4
                                                                                                :filters      [[:!= {:lib/uuid "00000000-0000-0000-0000-000000000000"}
                                                                                                                [:field {:lib/uuid "00000000-0000-0000-0000-000000000001"} 60]
                                                                                                                50]]}]}}}
                                                        {:creator_id [:u 10]})
              :measure                  (many-random-fks 30 {:spec-gen {:definition {:lib/type :mbql/query
                                                                                     :database 1
                                                                                     :stages   [{:lib/type     :mbql.stage/mbql
                                                                                                 :source-table 4
                                                                                                 :aggregation  [[:count {:lib/uuid "00000000-0000-0000-0000-000000000000"}]]}]}}}
                                                         {:table_id   [:t 100]
                                                          :creator_id [:u 10]})
              :native-query-snippet    (many-random-fks 10 {} {:creator_id    [:u 10]
                                                               :collection_id [:coll 10 100]})
              :timeline                (many-random-fks 10 {} {:creator_id    [:u 10]
                                                               :collection_id [:coll 100]})
              :timeline-event          (many-random-fks 90 {} {:timeline_id   [:timeline 10]})}))
          (is (= 101 (count (t2/select-fn-set :email 'User)))) ; +1 for the internal user

          (testing "extraction"
            (reset! extraction (into [] (extract/extract {:include-h2? true})))
            (reset! entities   (reduce (fn [m entity]
                                         (update m (-> entity :serdes/meta last :model)
                                                 (fnil conj []) entity))
                                       {} @extraction))
            ;; +1 for the Trash collection
            (is (= 110 (-> @entities (get "Collection") count))))
          (testing "storage"
            (storage/store! (seq @extraction) (storage.files/file-writer dump-dir))
            (testing "for Actions"
              (let [main-dir (io/file dump-dir "collections" "main")]
                (is (= 20 (count (for [f (file-set main-dir)
                                       :when (= "Action" (yaml-model-at main-dir f))]
                                   f))))))
            (testing "for Collections"
              ;; +1 for the Trash collection
              (let [colls-dir  (io/file dump-dir "collections")
                    coll-count (count (for [f (file-set colls-dir)
                                            :when (= "Collection" (yaml-model-at colls-dir f))]
                                        f))]
                ;; +1 for Trash collection; exact count may vary by 1 depending on naming collisions
                (is (<= 109 coll-count 111)
                    "which all go in collections/, even the snippets ones")))
            (testing "for Databases"
              (is (= 10 (count (dir->dir-set (io/file dump-dir "databases"))))))
            (testing "for Tables"
              (is (= 100
                     (reduce + (for [db    (dir->dir-set (io/file dump-dir "databases"))
                                     :let  [tables-dir (io/file dump-dir "databases" db "tables")]
                                     :when (.exists tables-dir)]
                                 (count (dir->dir-set tables-dir)))))
                  "Tables are scattered, so the directories are harder to count"))
            (testing "for Fields"
              (is (= 1000
                     (reduce + (for [db    (dir->dir-set (io/file dump-dir "databases"))
                                     table (subdirs (io/file dump-dir "databases" db "tables"))
                                     :let  [fields-dir (io/file table "fields")]
                                     :when (.exists fields-dir)]
                                 (count (remove #(str/includes? % "___") (dir->file-set fields-dir))))))
                  "Fields are scattered, so the directories are harder to count"))
            (testing "for cards, dashboards, and timelines"
              ;; In the new storage format, cards/dashboards/timelines are stored directly
              ;; in collection directories (no per-type subfolders).
              ;; 100 cards + 10 simple-models + 150 dashboards + 10 timelines = 270
              ;; We count all yaml files under collections/main/ that are NOT collection definitions.
              ;; exact count may vary by 1 depending on naming collisions with collection names
              (let [main-dir (io/file dump-dir "collections" "main")]
                (is (<= 269 (count (for [f (file-set main-dir)
                                         :when (not (#{"Collection" "Action"} (yaml-model-at main-dir f)))]
                                     f)) 271))))
            (testing "for segments"
              (is (= 30 (reduce + (for [db    (dir->dir-set (io/file dump-dir "databases"))
                                        table (dir->dir-set (io/file dump-dir "databases" db "tables"))
                                        :let [segments-dir (io/file dump-dir "databases" db "tables" table "segments")]
                                        :when (.exists segments-dir)]
                                    (count (dir->file-set segments-dir)))))))
            (testing "for native query snippets"
              ;; Snippets are now under collections/snippets/ (not a top-level snippets/ dir).
              ;; Count non-collection yaml files under collections/snippets/.
              (let [snippets-dir (io/file dump-dir "collections" "snippets")]
                (is (= 10 (count (for [f (file-set snippets-dir)
                                       :when (not= "Collection" (yaml-model-at snippets-dir f))]
                                   f))))))
            (testing "for settings"
              (is (.exists (io/file dump-dir "settings.yaml")))))
          (testing "ingest and load"
            (ts/with-db dest-db
              (testing "ingested set matches extracted set"
                (let [extracted-set (set (map serialization/key-of @extraction))]
                  (is (= (count extracted-set)
                         (count @extraction)))
                  (is (= extracted-set
                         (set (ingest/ingest-list (ingest/ingest-yaml dump-dir)))))))
              (testing "doing ingestion"
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                    "successful"))
              (testing "for Actions"
                (doseq [{:keys [entity_id] :as coll} (get @entities "Action")]
                  (is (= (clean-entity coll)
                         (-> (ts/extract-one "Action" entity_id)
                             clean-entity)))))
              (testing "for Collections"
                (doseq [{:keys [entity_id] :as coll} (get @entities "Collection")]
                  (is (= (clean-entity coll)
                         (-> (ts/extract-one "Collection" entity_id)
                             clean-entity)))))
              (testing "for Databases"
                (doseq [{:keys [name] :as db} (get @entities "Database")]
                  (is (= (clean-entity db)
                         (-> (ts/extract-one "Database" [:= :name name])
                             clean-entity)))))
              (testing "for Tables"
                (doseq [{:keys [db_id name] :as coll} (get @entities "Table")]
                  (is (= (clean-entity coll)
                         (-> (ts/extract-one "Table" [:and
                                                      [:= :name name]
                                                      [:= :db_id (t2/select-one-pk 'Database :name db_id)]])
                             clean-entity)))))
              (testing "for Fields"
                (doseq [{[db schema table] :table_id name :name :as coll} (get @entities "Field")]
                  (is (nil? schema))
                  (let [db (t2/select-one-pk 'Database :name db)
                        table (t2/select-one-fn :id 'Table :schema schema :name table :db_id db)]
                    (is (= (clean-entity coll)
                           (-> (ts/extract-one "Field" [:and [:= :name name] [:= :table_id table]])
                               clean-entity))))))
              (testing "for cards"
                (doseq [{:keys [entity_id] :as card} (get @entities "Card")]
                  (is (= (clean-entity card)
                         (-> (ts/extract-one "Card" entity_id)
                             clean-entity)))))
              (testing "for dashboards"
                (doseq [{:keys [entity_id] :as dash} (get @entities "Dashboard")]
                  (is (= (clean-entity dash)
                         (-> (ts/extract-one "Dashboard" entity_id)
                             clean-entity)))))
              (testing "for dimensions"
                (doseq [{:keys [entity_id] :as dim} (get @entities "Dimension")]
                  (is (= (clean-entity dim)
                         (-> (ts/extract-one "Dimension" entity_id)
                             clean-entity)))))
              (testing "for segments"
                (doseq [{:keys [entity_id] :as segment} (get @entities "Segment")]
                  (is (= (clean-entity segment)
                         (-> (ts/extract-one "Segment" entity_id)
                             clean-entity)))))
              (testing "for measures"
                (doseq [{:keys [entity_id] :as measure} (get @entities "Measure")]
                  (is (= (clean-entity measure)
                         (-> (ts/extract-one "Measure" entity_id)
                             clean-entity)))))
              (testing "for native query snippets"
                (doseq [{:keys [entity_id] :as snippet} (get @entities "NativeQuerySnippet")]
                  (is (= (clean-entity snippet)
                         (-> (ts/extract-one "NativeQuerySnippet" entity_id)
                             clean-entity)))))
              (testing "for timelines and events"
                (doseq [{:keys [entity_id] :as timeline} (get @entities "Timeline")]
                  (is (= (clean-entity timeline)
                         (-> (ts/extract-one "Timeline" entity_id)
                             clean-entity)))))
              (testing "for settings"
                (let [settings (get @entities "Setting")]
                  (is (every? setting/export?
                              (set (map (comp symbol :key) settings))))
                  (is (= (into {} (for [{:keys [key value]} settings]
                                    [(keyword key) value]))
                         (yaml/from-file (io/file dump-dir "settings.yaml")))))))))))))

;; This is a separate test instead of a `testing` block inside `e2e-storage-ingestion-test`
;; because it's quite tricky to set up the generative test to generate parameters with source is card
(deftest card-and-dashboard-has-parameter-with-source-is-card-test
  (testing "Dashboard and Card that has parameter with source is a card must be deserialized correctly"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          ;; preparation
          (mt/test-helpers-set-global-values!
            (mt/with-temp
              [:model/Database   db1s {:name "my-db" :engine :postgres}
               :model/Collection coll1s {:name "My Collection"}
               :model/Table      table1s {:name  "CUSTOMERS"
                                          :db_id (:id db1s)}
               :model/Field      field1s {:name     (mt/random-name)
                                          :table_id (:id table1s)}
               :model/Card       card1s  {:name (mt/random-name)}]
              (mt/with-model-cleanup [:model/Card :model/Dashboard]
                (let [card2s (first (queries.card/create-cards! [(merge (mt/with-temp-defaults :model/Card)
                                                                        {:name          "Card with parameter"
                                                                         :database_id   (:id db1s)
                                                                         :table_id      (:id table1s)
                                                                         :collection_id (:id coll1s)
                                                                         :parameters    [{:id                   "abc"
                                                                                          :type                 :category
                                                                                          :name                 "CATEGORY"
                                                                                          :values_source_type   :card
                                                                                          ;; card_id is in a different collection with dashboard's collection
                                                                                          :values_source_config {:card_id     (:id card1s)
                                                                                                                 :value_field [:field (:id field1s) nil]}}]})]))
                      dash1s (first (dashboard/create-dashboards! [(merge (dissoc (mt/with-temp-defaults :model/Dashboard) :created_at :updated_at)
                                                                          {:name          (mt/random-name)
                                                                           :collection_id (:id coll1s)
                                                                           :parameters    [{:id                   "abc"
                                                                                            :type                 :category
                                                                                            :name                 "CATEGORY"
                                                                                            :values_source_type   :card
                                                                                            ;; card_id is in a different collection with dashboard's collection
                                                                                            :values_source_config {:card_id     (:id card1s)
                                                                                                                   :value_field [:field (:id field1s) nil]}}]})]))]
                  (testing "make sure we insert ParameterCard when insert Dashboard/Card"
                    ;; one for parameter on card card2s, and one for parameter on dashboard dash1s
                    (is (= 2 (t2/count :model/ParameterCard))))
                  (testing "extract and store"
                    (let [extraction (into [] (extract/extract {:include-h2? true}))]
                      (is (= [{:id                   "abc",
                               :name                 "CATEGORY",
                               :type                 :category,
                               :values_source_config {:card_id     (:entity_id card1s),
                                                      :value_field [:field
                                                                    ["my-db" nil "CUSTOMERS" (:name field1s)]
                                                                    nil]},
                               :values_source_type   :card}]
                             (:parameters (first (by-model extraction "Dashboard")))))
                      ;; card1s has no parameters, card2s does.
                      (is (= #{[]
                               [{:id                   "abc",
                                 :name                 "CATEGORY",
                                 :type                 :category,
                                 :values_source_config {:card_id     (:entity_id card1s),
                                                        :value_field [:field
                                                                      ["my-db" nil "CUSTOMERS" (:name field1s)]
                                                                      nil]},
                                 :values_source_type   :card}]}
                             (set (map :parameters (by-model extraction "Card")))))
                      (storage/store! (seq extraction) (storage.files/file-writer dump-dir))))
                  (testing "ingest and load"
                    (ts/with-db dest-db
                      ;; ingest
                      (testing "doing ingestion"
                        (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                            "successful"))
                      (let [dash1d  (t2/select-one :model/Dashboard :name (:name dash1s))
                            card1d  (t2/select-one :model/Card :name (:name card1s))
                            card2d  (t2/select-one :model/Card :name (:name card2s))
                            field1d (t2/select-one :model/Field :name (:name field1s))]
                        (testing "parameter on dashboard is loaded correctly"
                          (is (= {:card_id     (:id card1d),
                                  :value_field [:field (:id field1d) nil]}
                                 (-> dash1d
                                     :parameters
                                     first
                                     :values_source_config)))
                          (is (some? (t2/select-one :model/ParameterCard :parameterized_object_type "dashboard" :parameterized_object_id (:id dash1d)))))
                        (testing "parameter on card is loaded correctly"
                          (is (= {:card_id     (:id card1d),
                                  :value_field [:field (:id field1d) nil]}
                                 (-> card2d
                                     :parameters
                                     first
                                     :values_source_config)))
                          (is (some? (t2/select-one :model/ParameterCard :parameterized_object_type "card" :parameterized_object_id (:id card2d)))))))))))))))))

(deftest dashcards-with-link-cards-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (let [link-card-viz-setting (fn [model id]
                                      {:virtual_card {:display "link"}
                                       :link         {:entity {:id    id
                                                               :model model}}})
              dashboard->link-cards (fn [dashboard]
                                      (map #(get-in % [:visualization_settings :link :entity]) (:dashcards dashboard)))]
          (mt/with-temp
            [:model/Collection    {coll-id   :id
                                   coll-name :name
                                   coll-eid  :entity_id}    {:name        "Link collection"
                                                             :description "Linked Collection"}
             :model/Database      {db-id   :id
                                   db-name :name}           {:name        "Linked database"
                                                             :description "Linked database desc"
                                                             :engine      :postgres}
             :model/Table         {table-id   :id
                                   table-name :name}        {:db_id        db-id
                                                             :schema      "Public"
                                                             :name        "Linked table"
                                                             :description "Linked table desc"}
             :model/Card          {card-id   :id
                                   card-name :name
                                   card-eid  :entity_id}    {:name          "Linked card"
                                                             :description   "Linked card desc"
                                                             :display       "bar"}

             :model/Card          {model-id   :id
                                   model-name :name
                                   model-eid  :entity_id}   {:type          :model
                                                             :name          "Linked model"
                                                             :description   "Linked model desc"
                                                             :display       "table"}

             :model/Dashboard     {dash-id   :id
                                   dash-name :name
                                   dash-eid  :entity_id}    {:name          "Linked Dashboard"
                                                             :collection_id coll-id
                                                             :description   "Linked Dashboard desc"}
             :model/Document      {document-id   :id
                                   document-name :name
                                   document-eid  :entity_id} {:name         "Linked document"
                                                              :document     {:type "doc" :content []}
                                                              :content_type "application/json+vnd.prose-mirror"}
             :model/Dashboard     {dashboard-id   :id
                                   dashboard-name :name}    {:name          "Test Dashboard"
                                                             :collection_id coll-id}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    0
                                                             :visualization_settings (link-card-viz-setting "collection" coll-id)}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    1
                                                             :visualization_settings (link-card-viz-setting "database" db-id)}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    2
                                                             :visualization_settings (link-card-viz-setting "table" table-id)}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    3
                                                             :visualization_settings (link-card-viz-setting "dashboard" dash-id)}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    4
                                                             :visualization_settings (link-card-viz-setting "card" card-id)}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    5
                                                             :visualization_settings (link-card-viz-setting "dataset" model-id)}
             :model/DashboardCard _                         {:dashboard_id           dashboard-id
                                                             :row                    6
                                                             :visualization_settings (link-card-viz-setting "document" document-id)}]
            (testing "extract and store"
              (let [extraction          (into [] (extract/extract {:include-h2? true}))
                    extracted-dashboard (first (filter #(= (:name %) "Test Dashboard") (by-model extraction "Dashboard")))]
                (is (= [{:model "collection" :id coll-eid}
                        {:model "database"   :id "Linked database"}
                        {:model "table"      :id ["Linked database" "Public" "Linked table"]}
                        {:model "dashboard"  :id dash-eid}
                        {:model "card"       :id card-eid}
                        {:model "dataset"    :id model-eid}
                        {:model "document"   :id document-eid}]
                       (dashboard->link-cards extracted-dashboard)))
                (is (= #{[:model/Dashboard dash-eid]
                         [:model/Collection coll-eid]
                         [:model/Document document-eid]
                         [:model/Card model-eid]
                         [:model/Card card-eid]
                         [:model/Database "Linked database"]
                         [:model/Table ["Linked database" "Public" "Linked table"]]}
                       (first (serialization/import-dependencies :model/Dashboard [extracted-dashboard]))))
                (storage/store! (seq extraction) (storage.files/file-writer dump-dir))))
            (testing "ingest and load"
              ;; ingest
              (ts/with-db dest-db
                (testing "doing ingestion"
                  (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                      "successful"))
                (doseq [[name model]
                        [[db-name    'Database]
                         [table-name 'Table]
                         [card-name  'Card]
                         [model-name 'Card]
                         [dash-name  'Dashboard]
                         [document-name 'Document]]]
                  (testing (format "model %s from link cards are loaded properly" model)
                    (is (some? (t2/select model :name name)))))
                (testing "linkcards are loaded with correct fk"
                  (let [new-db-id    (t2/select-one-pk :model/Database :name db-name)
                        new-table-id (t2/select-one-pk :model/Table :name table-name)
                        new-card-id  (t2/select-one-pk :model/Card :name card-name)
                        new-model-id (t2/select-one-pk :model/Card :name model-name)
                        new-dash-id  (t2/select-one-pk :model/Dashboard :name dash-name)
                        new-coll-id  (t2/select-one-pk :model/Collection :name coll-name)
                        new-doc-id   (t2/select-one-pk :model/Document :name document-name)]
                    (is (= [{:id new-coll-id  :model "collection"}
                            {:id new-db-id    :model "database"}
                            {:id new-table-id :model "table"}
                            {:id new-dash-id  :model "dashboard"}
                            {:id new-card-id  :model "card"}
                            {:id new-model-id :model "dataset"}
                            {:id new-doc-id   :model "document"}]
                           (-> (t2/select-one :model/Dashboard :name dashboard-name)
                               (t2/hydrate :dashcards)
                               dashboard->link-cards)))))))))))))

(deftest dashcards-with-series-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (mt/with-temp
          [:model/Collection {coll-id :id} {:name "Some Collection"}
           :model/Card {c1-id :id :as c1} {:name "Some Question", :collection_id coll-id}
           :model/Card {c2-id :id :as c2} {:name "Series Question A", :collection_id coll-id}
           :model/Card {c3-id :id :as c3} {:name "Series Question B", :collection_id coll-id}
           :model/Dashboard {dash-id :id :as dash} {:name "Shared Dashboard", :collection_id coll-id}
           :model/DashboardCard {dc1-id :id} {:card_id c1-id, :dashboard_id dash-id}
           :model/DashboardCard {dc2-id :id} {:card_id c2-id, :dashboard_id dash-id}
           :model/DashboardCardSeries _ {:card_id c3-id, :dashboardcard_id dc1-id, :position 1}
           :model/DashboardCardSeries _ {:card_id c2-id, :dashboardcard_id dc1-id, :position 0}]
          (testing "sense check what hydrated dashcards look like on the source DB"
            (let [hydrated-dashcards (-> (t2/select-one :model/Dashboard :name (:name dash))
                                         (t2/hydrate [:dashcards :series])
                                         :dashcards
                                         (->> (m/index-by :id)))]
              (is (=? {dc1-id {:series [{:id c2-id}
                                        {:id c3-id}]}
                       dc2-id {:series []}}
                      hydrated-dashcards))))
          (testing "extract and store"
            (let [extraction (into [] (extract/extract {:include-h2? true}))]
              (storage/store! (seq extraction) (storage.files/file-writer dump-dir))))
          (testing "ingest and load"
            (ts/with-db dest-db
              (testing "doing ingestion"
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                    "successful"))
              (testing "Series are loaded correctly"
                (let [new-c1-id  (t2/select-one-pk :model/Card :name (:name c1))
                      new-c2-id  (t2/select-one-pk :model/Card :name (:name c2))
                      new-c3-id  (t2/select-one-pk :model/Card :name (:name c3))
                      new-dc1-id (t2/select-one-pk :model/DashboardCard :card_id new-c1-id)
                      new-dc2-id (t2/select-one-pk :model/DashboardCard :card_id new-c2-id)
                      new-hydrated-dashcards (-> (t2/select-one :model/Dashboard :name (:name dash))
                                                 (t2/hydrate [:dashcards :series])
                                                 :dashcards
                                                 (->> (m/index-by :id)))]
                  (is (some? new-c1-id))
                  (is (some? new-c2-id))
                  (is (some? new-c3-id))
                  (is (some? new-dc1-id))
                  (is (some? new-dc2-id))
                  (testing "Series hydrate on the dashboard correctly"
                    (is (=? {new-dc1-id {:series [{:id new-c2-id}
                                                  {:id new-c3-id}]}
                             new-dc2-id {:series []}}
                            new-hydrated-dashcards))))))))))))

(deftest dashboard-with-tabs-test
  (testing "Dashboard with tabs must be deserialized correctly"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          ;; preparation
          (mt/with-temp
            [:model/Dashboard           {dashboard-id :id
                                         dashboard-eid :entity_id} {:name "Dashboard with tab"}
             :model/Card                {card-id-1 :id
                                         card-eid-1 :entity_id}    {:name "Card 1"}
             :model/Card                {card-id-2 :id
                                         card-eid-2 :entity_id}    {:name "Card 2"}
             :model/DashboardTab {tab-id-1 :id
                                  tab-eid-1 :entity_id}     {:name "Tab 1" :position 0 :dashboard_id dashboard-id}
             :model/DashboardTab {tab-id-2 :id
                                  tab-eid-2 :entity_id}     {:name "Tab 2" :position 1 :dashboard_id dashboard-id}
             :model/DashboardCard       _                          {:dashboard_id     dashboard-id
                                                                    :card_id          card-id-1
                                                                    :dashboard_tab_id tab-id-1
                                                                    :row              0}
             :model/DashboardCard       _                          {:dashboard_id     dashboard-id
                                                                    :card_id          card-id-2
                                                                    :dashboard_tab_id tab-id-1
                                                                    :row              1}
             :model/DashboardCard       _                          {:dashboard_id     dashboard-id
                                                                    :card_id          card-id-1
                                                                    :dashboard_tab_id tab-id-2
                                                                    :row              0}
             :model/DashboardCard       _                          {:dashboard_id     dashboard-id
                                                                    :card_id          card-id-2
                                                                    :dashboard_tab_id tab-id-2
                                                                    :row              1}]
            (let [extraction (into [] (extract/extract {:include-h2? true}))]
              (storage/store! (seq extraction) (storage.files/file-writer dump-dir)))
            (testing "ingest and load"
              (ts/with-db dest-db
                ;; ingest
                (testing "doing ingestion"
                  (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                      "successful"))
                (let [new-dashboard (-> (t2/select-one :model/Dashboard :entity_id dashboard-eid)
                                        (t2/hydrate :tabs :dashcards))
                      new-tab-id-1  (t2/select-one-pk :model/DashboardTab :entity_id tab-eid-1)
                      new-tab-id-2  (t2/select-one-pk :model/DashboardTab :entity_id tab-eid-2)
                      new-card-id-1 (t2/select-one-pk :model/Card :entity_id card-eid-1)
                      new-card-id-2 (t2/select-one-pk :model/Card :entity_id card-eid-2)]
                  (is (=? [{:id           new-tab-id-1
                            :dashboard_id (:id new-dashboard)
                            :name         "Tab 1"
                            :position     0}
                           {:id           new-tab-id-2
                            :dashboard_id (:id new-dashboard)
                            :name         "Tab 2"
                            :position     1}]
                          (:tabs new-dashboard)))
                  (is (=? [{:card_id          new-card-id-1
                            :dashboard_id     (:id new-dashboard)
                            :dashboard_tab_id new-tab-id-1}
                           {:card_id          new-card-id-2
                            :dashboard_id     (:id new-dashboard)
                            :dashboard_tab_id new-tab-id-1}
                           {:card_id          new-card-id-1
                            :dashboard_id     (:id new-dashboard)
                            :dashboard_tab_id new-tab-id-2}
                           {:card_id          new-card-id-2
                            :dashboard_id     (:id new-dashboard)
                            :dashboard_tab_id new-tab-id-2}]
                          (:dashcards new-dashboard))))))))))))

(deftest dashboard-questions-test
  (testing "Dashboard Questions are serialized correctly"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          ;; preparation
          (mt/with-temp
            [:model/Collection {coll-id  :id
                                coll-eid :entity_id}     {}
             :model/Dashboard {dashboard-id  :id
                               dashboard-eid :entity_id} {:name "Dashboard"
                                                          :collection_id coll-id}
             :model/Card      {card-eid :entity_id}    {:name         "Card on the Dashboard"
                                                        :dashboard_id dashboard-id}]
            (let [extraction (into [] (extract/extract {:include-h2? true}))]
              (storage/store! (seq extraction) (storage.files/file-writer dump-dir)))
            (testing "ingest and load"
              (ts/with-db dest-db
                ;; ingest
                (testing "doing ingestion"
                  (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                      "successful"))
                (testing "The loaded card is a dashboard question, same as before"
                  (let [new-dash-id (t2/select-one-pk :model/Dashboard :entity_id dashboard-eid)
                        new-coll-id (t2/select-one-pk :model/Collection :entity_id coll-eid)
                        new-card-id (t2/select-one-pk :model/Card :entity_id card-eid)]
                    (is (= new-dash-id (:dashboard_id
                                        (t2/select-one :model/Card :id new-card-id))))
                    (is (= new-coll-id (:collection_id
                                        (t2/select-one :model/Card :id new-card-id))))))))))))))

(deftest database-routing-test
  (testing "Destination Databases and Database Routers are excluded from serialization"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (mt/with-temp
            [:model/Database {router-db-id :id} {:name "Router" :engine :postgres}
             :model/DatabaseRouter _ {:database_id router-db-id :user_attribute "foobar"}
             :model/Database _ {:router_database_id router-db-id
                                :name "Destination"
                                :engine :postgres}]
            (let [extraction (into [] (extract/extract {:include-h2? true}))]
              (storage/store! (seq extraction) (storage.files/file-writer dump-dir)))
            (testing "ingest and load"
              (ts/with-db dest-db
                (testing "doing ingestion"
                  (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                      "successful"))
                (testing "only the router database was exported"
                  (is (t2/exists? :model/Database :name "Router"))
                  (is (not (t2/exists? :model/Database :name "Destination")))
                  (is (= 0 (t2/count :model/DatabaseRouter))))))))))))

(deftest premium-features-test
  (testing "with :serialization enabled on the token"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (mt/with-premium-features #{:serialization}
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            ;; preparation
            (mt/with-temp [:model/Dashboard _ {:name "some dashboard"}]
              (testing "export (v2-dump) command"
                (is (cmd/v2-dump! dump-dir {})
                    "works"))
              (testing "import (v2-load) command"
                (ts/with-db dest-db
                  (testing "doing ingestion"
                    (mt/with-temp [:model/User _ {}]
                      (is (cmd/v2-load! dump-dir {})
                          "works")))))))))))
  (testing "without :serialization feature enabled"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (mt/with-premium-features #{}
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            ;; preparation
            (mt/with-temp [:model/Dashboard _ {:name "some dashboard"}]
              (testing "export (v2-dump) command"
                (is (thrown-with-msg? Exception #"Please upgrade"
                                      (cmd/v2-dump! dump-dir {}))
                    "throws"))
              (testing "import (v2-load) command"
                (ts/with-db dest-db
                  (testing "doing ingestion"
                    (mt/with-temp [:model/User _ {}]
                      (is (thrown-with-msg? Exception #"Please upgrade"
                                            (cmd/v2-load! dump-dir {}))
                          "throws"))))))))))))

(deftest pivot-export-test
  (testing "Pivot table export and load correctly"
    (let [old-ids (atom nil)
          card1s  (atom nil)]
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (mt/dataset test-data
              ;; ensuring field ids are stable by loading dataset in db first
              (mt/db)
              (mt/$ids nil
                (mt/with-temp
                  [:model/Collection {coll-id :id}  {:name "Pivot Collection"}
                   :model/Card       card           {:name          "Pivot Card"
                                                     :collection_id coll-id
                                                     :dataset_query {:type     :query
                                                                     :database (mt/id)
                                                                     :query    {:source-table $$orders
                                                                                :aggregation  [:sum [:field %orders.id nil]]
                                                                                :breakout     [[:field %orders.user_id nil]]}}
                                                     :visualization_settings
                                                     {:pivot_table.column_split
                                                      {:rows    ["NAME"]
                                                       :columns ["TITLE"]
                                                       :values  ["sum"]}
                                                      :column_settings
                                                      {(format "[\"ref\",[\"field\",%s,null]]" %people.name)
                                                       {:pivot_table.column_sort_order "descending"}}}}]
                  (reset! old-ids {:people.name       %people.name
                                   :orders.user_id    %orders.user_id
                                   :products.title    %products.title
                                   :orders.product_id %orders.product_id})
                  (reset! card1s card)
                  (storage/store! (extract/extract {:include-h2? true}) (storage.files/file-writer dump-dir))))))
          (ts/with-db dest-db
            ;; ensure there is something in db so that test-data gets different field ids for sure
            (mt/dataset office-checkins
              (mt/db))
            (mt/dataset test-data
              ;; ensuring field ids are stable by loading dataset in db first
              (mt/db)
              (mt/$ids nil
                (testing "Column ids are different in different dbs"
                  (is (not= {:people.name       %people.name
                             :orders.user_id    %orders.user_id
                             :products.title    %products.title
                             :orders.product_id %orders.product_id}
                            @old-ids)))
                (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                (let [viz (t2/select-one-fn :visualization_settings :model/Card :entity_id (:entity_id @card1s))]
                  (testing "column names inside pivot table transferred"
                    (is (= ["NAME"]
                           (get-in viz [:pivot_table.column_split :rows])))
                    (is (= ["TITLE"]
                           (get-in viz [:pivot_table.column_split :columns]))))
                  (testing "column sort order restored"
                    (is (= "descending"
                           (get-in viz [:column_settings
                                        (format "[\"ref\",[\"field\",%s,null]]" %people.name)
                                        :pivot_table.column_sort_order])))))))))))))

(deftest extra-files-test
  (testing "Adding some extra files does not break deserialization"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (mt/with-empty-h2-app-db!
        (let [coll (ts/create! :model/Collection :name "coll")
              _    (ts/create! :model/Card :name "card" :collection_id (:id coll))]
          (storage/store! (extract/extract {:include-h2? true :no-settings   true
                                            :no-data-model true}) (storage.files/file-writer dump-dir))
          (spit (io/file dump-dir "collections" ".hidden.yaml") "serdes/meta: [{do-not: read}]")
          (testing "Hidden YAML files are still silently skipped"
            (let [{:keys [entities]} (#'ingest/ingest-all (io/file dump-dir))
                  files (->> entities
                             (map val)
                             (map #(.getName ^File %))
                             set)]
              (is (not (contains? files ".hidden.yaml")))))
          (testing "Unparseable non-hidden YAML files are collected as ingestion errors"
            (spit (io/file dump-dir "collections" "unreadable.yaml") "\0")
            (let [{:keys [errors]} (#'ingest/ingest-all (io/file dump-dir))]
              (is (= 1 (count errors))))))))))

(deftest ingestion-errors-fail-import-test
  (testing "Unparseable YAML files cause load-metabase! to fail by default"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (mt/with-empty-h2-app-db!
        (let [coll (ts/create! :model/Collection :name "coll")
              _    (ts/create! :model/Card :name "card" :collection_id (:id coll))]
          (storage/store! (extract/extract {:include-h2? true :no-settings   true
                                            :no-data-model true}) (storage.files/file-writer dump-dir))
          (spit (io/file dump-dir "collections" "corrupt.yaml") "\0")
          (testing "continue-on-error false (default) — throws on ingestion errors"
            (is (thrown-with-msg? Exception #"Failed to read 1 file\(s\) during ingestion: collections/corrupt\.yaml"
                                  (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))))
          (testing "continue-on-error true — collects ingestion errors without throwing"
            (let [result (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)
                                                     {:continue-on-error true})]
              (is (= 1 (count (:errors result)))
                  "Should have collected exactly 1 ingestion error")
              (is (seq (:seen result))
                  "Should have still loaded the valid entities"))))))))

(deftest channel-test
  (mt/test-helpers-set-global-values!
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (mt/with-temp
            [:model/Channel _ {:name "My HTTP channel"
                               :type :channel/http
                               :details {:url         "http://example.com"
                                         :auth-method :none}}]
            (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))
            (ts/with-db dest-db
              (testing "doing ingestion"
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                    "successful")
                (is (=? {:name    "My HTTP channel"
                         :type    :channel/http
                         :details {:url         "http://example.com"
                                   :auth-method "none"}}
                        (t2/select-one :model/Channel :name "My HTTP channel")))))))))))

(deftest metric-based-question-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (ts/with-dbs [source-db dest-db]
      (ts/with-db source-db
        (mt/with-temp
          [:model/Collection {coll-id :id}   {:name "Collection"}
           :model/Card       {metric-id :id} {:name "Metric Card"
                                              :collection_id coll-id
                                              :type :metric
                                              :dataset_query (mt/mbql-query orders
                                                               {:aggregation [[:count]]
                                                                :breakout    [$product_id->products.category $created_at]})}
           :model/Card       _card           {:name "Metric Consuming Question Card"
                                              :collection_id coll-id
                                              :dataset_query (mt/mbql-query orders
                                                               {:aggregation [[:metric metric-id]]
                                                                :breakout    [[:field %orders.user_id nil]]})}]
          (let [extraction (into [] (extract/extract {:include-h2? true}))]
            (storage/store! (seq extraction) (storage.files/file-writer dump-dir)))
          (testing "ingest and load"
            (ts/with-db dest-db
              (testing "doing ingestion"
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                    "successful")
                (let [new-coll-id (t2/select-one-pk :model/Collection :name "Collection")
                      new-metric (t2/select-one :model/Card :name "Metric Card")]
                  (is (int? new-coll-id))
                  (is (=? {:name "Metric Card"
                           :collection_id new-coll-id
                           :dataset_query {:stages [{:aggregation [[:count {}]]
                                                     :breakout    [[:field {} (mt/id :products :category)]
                                                                   [:field {} (mt/id :orders :created_at)]]}]}}
                          new-metric))
                  (is (=? {:name "Metric Consuming Question Card"
                           :collection_id new-coll-id
                           :dataset_query {:stages [{:aggregation [[:metric {} (:id new-metric)]]
                                                     :breakout    [[:field {} (mt/id :orders :user_id)]]}]}}
                          (t2/select-one :model/Card :name "Metric Consuming Question Card"))))))))))))

(deftest metric-dimensions-round-trip-test
  (testing "a metric's curated dimensions and mappings survive export to YAML files and import"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [dim-id "11111111-1111-4111-8111-111111111111"]
            (mt/with-temp
              [:model/Collection {coll-id :id} {:name "Collection"}
               :model/Card       _metric       {:name               "Metric With Dimensions"
                                                :collection_id      coll-id
                                                :type               :metric
                                                :dataset_query      (mt/mbql-query orders {:aggregation [[:count]]})
                                                :dimensions         [{:id             dim-id
                                                                      :name           "CATEGORY"
                                                                      :display-name   "Category"
                                                                      :effective-type :type/Text
                                                                      :status         :status/active
                                                                      :sources        [{:type     :field
                                                                                        :field-id (mt/id :products :category)}]}]
                                                :dimension_mappings [{:type         :table
                                                                      :table-id     (mt/id :products)
                                                                      :dimension-id dim-id
                                                                      :target       [:field
                                                                                     {:lib/uuid     "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                                                                                      :source-field (mt/id :orders :product_id)}
                                                                                     (mt/id :products :category)]}]}]
              (let [extraction (into [] (extract/extract {:include-h2? true}))]
                (storage/store! (seq extraction) (storage.files/file-writer dump-dir)))
              (ts/with-db dest-db
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                    "successful")
                (is (=? {:dimensions         [{:id             dim-id
                                               :effective-type :type/Text
                                               :status         :status/active
                                               :sources        [{:type     :field
                                                                 :field-id (mt/id :products :category)}]}]
                         :dimension_mappings [{:type         :table
                                               :table-id     (mt/id :products)
                                               :dimension-id dim-id
                                               :target       [:field
                                                              {:source-field (mt/id :orders :product_id)}
                                                              (mt/id :products :category)]}]}
                        (t2/select-one :model/Card :name "Metric With Dimensions")))))))))))

(deftest gui-question-joined-to-native-source-card-survives-roundtrip-test
  (testing "GUI question joining a native source-card should still run after serdes export+import (GHY-3801)"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (mt/with-temp
            [:model/Collection {coll-id :id}                {:name "GHY-3801"}
             :model/Card       {native-id :id
                                native-eid :entity_id}      {:name          "Native Products"
                                                             :collection_id coll-id
                                                             :type          :question
                                                             :display       :table
                                                             :dataset_query {:type     :native
                                                                             :database (mt/id)
                                                                             :native   {:query "SELECT * FROM PRODUCTS"}}}
             :model/Card       {gui-eid :entity_id}         {:name          "GUI Joins Native"
                                                             :collection_id coll-id
                                                             :type          :question
                                                             :display       :table
                                                             :dataset_query (mt/mbql-query nil
                                                                              {:source-table (str "card__" native-id)
                                                                               :joins        [{:fields       :all
                                                                                               :strategy     :left-join
                                                                                               :alias        "Products"
                                                                                               :source-table $$products
                                                                                               :condition    [:=
                                                                                                              [:field "CATEGORY" {:base-type :type/Text}]
                                                                                                              [:field %products.category {:join-alias "Products"}]]}]})}]
            ;; Populate the native source card's result_metadata the way the app does when a user runs and
            ;; saves the query. This is the state serdes must preserve across the round-trip.
            (let [source-cols  (-> (qp/process-query (t2/select-one-fn :dataset_query (card-schema/selection) :id native-id))
                                   (get-in [:data :results_metadata :columns]))
                  source-names (mapv :name source-cols)]
              (t2/update! :model/Card :id native-id {:result_metadata source-cols})
              (let [extraction (into [] (extract/extract {:include-h2? true}))]
                (storage/store! (seq extraction) (storage.files/file-writer dump-dir)))
              (ts/with-db dest-db
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
                    "serdes ingest succeeded")
                (let [imported-native (t2/select-one :model/Card :entity_id native-eid)
                      imported-gui    (t2/select-one :model/Card :entity_id gui-eid)]
                  (testing "imported native card preserves its result_metadata columns"
                    (is (= source-names (mapv :name (:result_metadata imported-native)))
                        "Native source card lost result_metadata columns during serdes round-trip"))
                  (testing "imported GUI question's query compiles without 'add alias info to join' errors"
                    ;; Compile (not execute): the bug surfaces in add-alias-info during compilation, and serdes
                    ;; strips warehouse connection details so the imported card can't actually be run here.
                    (let [result (try
                                   (qp.compile/compile (:dataset_query imported-gui))
                                   (catch Throwable e
                                     {:error (ex-message e)
                                      :data  (ex-data e)}))]
                      (is (not (and (map? result) (:error result)))
                          (str "Expected query to compile but got error: "
                               (when (map? result) (:error result)))))))))))))))

(deftest card-timeline-events-preserved-roundtrip-test
  (testing "questions preserve selected timelines and hidden events after import"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-random-dump-dir [timeline-dir "serdesv2-timeline-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (mt/with-temp [:model/Collection {collection-id :id} {:name "Bird sightings"}
                           :model/Timeline {timeline-id :id timeline-eid :entity_id}
                           {:name "Migration seasons" :collection_id collection-id}
                           :model/TimelineEvent {event-id :id}
                           {:name "Swallows return" :timeline_id timeline-id :timestamp #t "2027-04-20T00:00:00Z"}
                           :model/TimelineEvent _
                           {:name "Swifts return" :timeline_id timeline-id :timestamp #t "2027-05-01T00:00:00Z"}
                           :model/Card {card-eid :entity_id}
                           {:name "Sightings over time" :collection_id collection-id
                            :visualization_settings {:graph.show_values                    true
                                                     :timeline.selected_timeline_ids       [timeline-id]
                                                     :timeline.excluded_timeline_event_ids [event-id]}}]
              (-> (into [] (extract/extract {:include-h2? true :targets [[:model/Collection collection-id]]}))
                  (storage/store! (storage.files/file-writer dump-dir)))
              (-> (into [] (extract/extract {:include-h2? true :targets [[:model/Timeline timeline-eid]]}))
                  (storage/store! (storage.files/file-writer timeline-dir)))
              (ts/with-db dest-db
                (mt/with-temp [:model/Timeline {decoy-timeline-id :id} {:name "Nesting seasons"}
                               :model/TimelineEvent {decoy-event-id :id}
                               {:name "Sparrows nest" :timeline_id decoy-timeline-id
                                :timestamp #t "2027-04-20T00:00:00Z"}]
                  (is (= timeline-id decoy-timeline-id))
                  (is (= event-id decoy-event-id))
                  (let [archive (ingest/ingest-yaml dump-dir)]
                    (is (serdes.load/load-metabase! archive))
                    (let [imported-timeline-id (t2/select-one-pk :model/Timeline :entity_id timeline-eid)
                          imported-event-id    (t2/select-one-pk :model/TimelineEvent :timeline_id imported-timeline-id
                                                                 :name "Swallows return")
                          expected             {:graph.show_values                    true
                                                :timeline.selected_timeline_ids       [imported-timeline-id]
                                                :timeline.excluded_timeline_event_ids [imported-event-id]}]
                      (is (some? imported-timeline-id))
                      (is (some? imported-event-id))
                      (is (not= timeline-id imported-timeline-id))
                      (is (not= event-id imported-event-id))
                      (is (= expected
                             (t2/select-one-fn :visualization_settings :model/Card :entity_id card-eid)))
                      (testing "importing only the timeline again preserves the existing question's hidden event"
                        (is (serdes.load/load-metabase! (ingest/ingest-yaml timeline-dir)))
                        (is (= imported-event-id
                               (t2/select-one-pk :model/TimelineEvent :timeline_id imported-timeline-id
                                                 :name "Swallows return")))
                        (is (= expected
                               (t2/select-one-fn :visualization_settings :model/Card :entity_id card-eid)))))))))))))))

(deftest card-timeline-events-empty-selection-roundtrip-test
  (testing "an empty event selection stays empty and an unrecorded selection stays unrecorded after import"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (mt/with-temp [:model/Collection {collection-id :id} {:name "Bird sightings"}
                         :model/Card {empty-card-eid :entity_id}
                         {:name "Sightings without events" :collection_id collection-id
                          :visualization_settings {:graph.show_values                    true
                                                   :timeline.selected_timeline_ids       []
                                                   :timeline.excluded_timeline_event_ids []}}
                         :model/Card {unrecorded-card-eid :entity_id}
                         {:name "Sightings with default events" :collection_id collection-id
                          :visualization_settings {:graph.show_values true}}]
            (-> (into [] (extract/extract {:include-h2? true :targets [[:model/Collection collection-id]]}))
                (storage/store! (storage.files/file-writer dump-dir)))
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
              (is (= {:graph.show_values                    true
                      :timeline.selected_timeline_ids       []
                      :timeline.excluded_timeline_event_ids []}
                     (t2/select-one-fn :visualization_settings :model/Card :entity_id empty-card-eid)))
              (is (= {:graph.show_values true}
                     (t2/select-one-fn :visualization_settings :model/Card :entity_id unrecorded-card-eid))))))))))

(deftest card-timeline-events-missing-timeline-roundtrip-test
  (testing "a question imports with an empty event selection when its timeline is absent"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (mt/with-temp [:model/Timeline {timeline-id :id} {:name "Migration seasons"}
                         :model/TimelineEvent {event-id :id}
                         {:name "Swallows return" :timeline_id timeline-id :timestamp #t "2027-04-20T00:00:00Z"}
                         :model/Card {card-eid :entity_id}
                         {:name "Sightings over time"
                          :visualization_settings {:graph.show_values                    true
                                                   :timeline.selected_timeline_ids       [timeline-id]
                                                   :timeline.excluded_timeline_event_ids [event-id]}}]
            (-> (into [] (extract/extract {:include-h2? true :targets [[:model/Card card-eid]]}))
                (storage/store! (storage.files/file-writer dump-dir)))
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
              (is (= {:graph.show_values                    true
                      :timeline.selected_timeline_ids       []
                      :timeline.excluded_timeline_event_ids []}
                     (t2/select-one-fn :visualization_settings :model/Card :entity_id card-eid))))))))))

(deftest card-timeline-events-existing-timeline-roundtrip-test
  (testing "a question-only archive preserves available timeline choices and ignores a deleted hidden event"
    (ts/with-random-dump-dir [timeline-dir "serdesv2-timeline-"]
      (ts/with-random-dump-dir [question-dir "serdesv2-question-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (mt/with-temp [:model/Timeline {timeline-id :id timeline-eid :entity_id} {:name "Migration seasons"}
                           :model/TimelineEvent {event-id :id}
                           {:name "Swallows return" :timeline_id timeline-id :timestamp #t "2027-04-20T00:00:00Z"}
                           :model/TimelineEvent {deleted-event-id :id}
                           {:name "Swifts return" :timeline_id timeline-id :timestamp #t "2027-05-01T00:00:00Z"}
                           :model/Card {card-eid :entity_id}
                           {:name                   "Sightings over time"
                            :visualization_settings {:graph.show_values                    true
                                                     :timeline.selected_timeline_ids       [timeline-id]
                                                     :timeline.excluded_timeline_event_ids [event-id
                                                                                            deleted-event-id]}}]
              (-> (into [] (extract/extract {:include-h2? true :targets [[:model/Timeline timeline-eid]]}))
                  (storage/store! (storage.files/file-writer timeline-dir)))
              (-> (into [] (extract/extract {:include-h2? true :targets [[:model/Card card-eid]]}))
                  (storage/store! (storage.files/file-writer question-dir)))
              (ts/with-db dest-db
                (is (serdes.load/load-metabase! (ingest/ingest-yaml timeline-dir)))
                (let [imported-timeline-id (t2/select-one-pk :model/Timeline :entity_id timeline-eid)
                      imported-event-id    (t2/select-one-pk :model/TimelineEvent :timeline_id imported-timeline-id
                                                             :name "Swallows return")]
                  (is (some? imported-event-id))
                  (t2/delete! :model/TimelineEvent :timeline_id imported-timeline-id :name "Swifts return")
                  (is (serdes.load/load-metabase! (ingest/ingest-yaml question-dir)))
                  (is (= {:graph.show_values                    true
                          :timeline.selected_timeline_ids       [imported-timeline-id]
                          :timeline.excluded_timeline_event_ids [imported-event-id]}
                         (t2/select-one-fn :visualization_settings :model/Card :entity_id card-eid))))))))))))

(deftest schema-coercion-test
  (ts/with-random-dump-dir [dump-dir "serdesv2-"]
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/Dashboard _dash {:name       "Dash"
                                             :parameters [{:id             "abcd"
                                                           :type           :temporal-unit
                                                           :temporal_units [:month]}]}]
        (testing "extracts well"
          (-> (extract/extract {:include-h2? true :no-settings   true
                                :no-data-model true})
              (storage/store! (storage.files/file-writer dump-dir))))
        (testing "loads well too"
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))
              "ingested successfully"))))))

(deftest old-format-paths-import-test
  (testing "serdes can import content stored at old-format paths (entity_id in name, per-type subfolders)"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (mt/with-empty-h2-app-db!
        ;; Write YAML files using the OLD path format (entity_id_slug, cards/ subfolder)
        (let [coll-eid   "old-test-coll-xxxxxxx"
              coll-dir   (io/file dump-dir "collections" (str coll-eid "_test_collection"))
              coll-yaml  {:serdes/meta [{:model "Collection" :id coll-eid :label "test_collection"}]
                          :name "Test Collection" :entity_id coll-eid :namespace nil
                          :slug "test_collection" :archived false}]
          ;; Old format: collections/entityid_slug/entityid_slug.yaml
          (dump/spit-yaml! (io/file coll-dir (str coll-eid "_test_collection.yaml")) coll-yaml)
          ;; Write settings.yaml (required)
          (dump/spit-yaml! (io/file dump-dir "settings.yaml") {})
          (testing "old-format files can be ingested and loaded"
            (let [ingestable (ingest/ingest-yaml dump-dir)]
              (is (serdes.load/load-metabase! ingestable)
                  "ingestion should succeed")
              (is (t2/exists? :model/Collection :entity_id coll-eid)
                  "collection should have been imported from old-format path"))))))))

(deftest query-with-missing-table-and-field-test
  (testing "An exported query whose table/field have been deleted re-imports by synthesizing inactive rows"
    (mt/with-temp
      [:model/Database {db-id :id} {}
       :model/Table    {table-id :id, table-name :name, table-schema :schema} {:db_id db-id}
       :model/Field    {field-id :id, field-name :name} {:table_id table-id :base_type :type/Text}]
      (let [mp       (lib-be/application-database-metadata-provider db-id)
            query    (-> (lib/query mp (lib.metadata/table mp table-id))
                         (lib/with-fields [(lib.metadata/field mp field-id)]))
            exported (first (serialization/export-mbql serialization/app-db-store [query]))
            _        (t2/delete! :model/Field :id field-id)
            _        (t2/delete! :model/Table :id table-id)
            imported (first (serialization/import-mbql serialization/app-db-store [exported] {:create-missing? true}))
            table    (t2/select-one :model/Table :db_id db-id :schema table-schema :name table-name)
            field    (t2/select-one :model/Field :table_id (:id table) :name field-name)]
        (is (=? {:db_id db-id :schema table-schema :name table-name :active false} table))
        (is (=? {:table_id (:id table) :name field-name :active false}             field))
        (is (= (:id table) (lib/primary-source-table-id imported)))
        (is (=? [[:field {} (:id field)]] (lib/fields imported)))))))

(deftest card-on-missing-database-imports-into-stub-database-test
  (testing "Importing a Card whose database is absent from the export and the target creates a stub database"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "source-only-db" :engine :h2)
                table (ts/create! :model/Table :name "customers" :schema "PUBLIC" :db_id (:id db))
                coll  (ts/create! :model/Collection :name "coll")
                mp    (lib-be/application-database-metadata-provider (:id db))]
            (ts/create! :model/Card
                        :name          "Customers"
                        :collection_id (:id coll)
                        :database_id   (:id db)
                        :table_id      (:id table)
                        :dataset_query (lib/query mp (lib.metadata/table mp (:id table))))
            (storage/store! (into [] (extract/extract {:include-h2? true :no-settings   true
                                                       :no-data-model true}))
                            (storage.files/file-writer dump-dir))))
        (ts/with-db dest-db
          (is (not (t2/exists? :model/Database :name "source-only-db")))
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (let [stub  (t2/select-one :model/Database :name "source-only-db")
                table (t2/select-one :model/Table :db_id (:id stub) :name "customers")]
            (is (=? {:engine  :postgres
                     :details {}
                     :is_stub true}
                    stub))
            (is (=? {:schema "PUBLIC" :active false} table))
            (is (=? {:database_id (:id stub)
                     :table_id    (:id table)}
                    (t2/select-one :model/Card :name "Customers")))))))))

(deftest card-collection-preview-yaml-round-trip-test
  (testing "Cards export without collection_preview, and older exports that still carry it load"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db    (ts/create! :model/Database :name "my-db" :engine :h2)
                table (ts/create! :model/Table :name "customers" :schema "PUBLIC" :db_id (:id db))
                coll  (ts/create! :model/Collection :name "coll")
                mp    (lib-be/application-database-metadata-provider (:id db))]
            (ts/create! :model/Card
                        :name          "Preview Card"
                        :collection_id (:id coll)
                        :database_id   (:id db)
                        :table_id      (:id table)
                        :dataset_query (lib/query mp (lib.metadata/table mp (:id table))))
            (storage/store! (into [] (extract/extract {:include-h2? true :no-settings true}))
                            (storage.files/file-writer dump-dir))))
        (let [^File file (m/find-first #(str/ends-with? (.getName ^File %) "preview_card.yaml") (file-seq (io/file dump-dir)))
              exported   (yaml/from-file file)]
          (is (=? {:name "Preview Card"} exported))
          (is (not (contains? exported :collection_preview)))
          (dump/spit-yaml! file (assoc exported :collection_preview false)))
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (is (t2/exists? :model/Card :name "Preview Card")))))))

(deftest table-transform-id-yaml-round-trip-test
  (testing "Tables export without transform_id, and older exports that still carry it load"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db (ts/create! :model/Database :name "my-db" :engine :h2)]
            (ts/create! :model/Table :name "customers" :schema "PUBLIC" :db_id (:id db))
            (storage/store! (into [] (extract/extract {:include-h2? true :no-settings true}))
                            (storage.files/file-writer dump-dir))))
        (let [^File file (m/find-first #(str/ends-with? (.getName ^File %) "customers.yaml") (file-seq (io/file dump-dir)))
              exported   (yaml/from-file file)]
          (is (=? {:name "customers"} exported))
          (is (not (contains? exported :transform_id)))
          (dump/spit-yaml! file (assoc exported :transform_id "TransformEntityId0001")))
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (is (t2/exists? :model/Table :name "customers")))))))

(defn- create-native-transform!
  "Create, in the current app DB, a Transform named `transform-name` in the collection `collection-id`, by the User
  `creator`, that selects `1 AS ID` from Database `db` into the table `PUBLIC`.`target-name`."
  [db creator collection-id transform-name target-name]
  (ts/create! :model/Transform
              :name          transform-name
              :collection_id collection-id
              :creator_id    (:id creator)
              :source        {:type  :query
                              :query (lib/native-query (lib-be/application-database-metadata-provider (:id db)) "SELECT 1 AS ID")}
              :target        {:database (:id db) :type "table" :schema "PUBLIC" :name target-name}))

(deftest transform-test-round-trip-test
  (testing "A transform test is exported under its transform's path and imported with its transform"
    (mt/with-premium-features #{:transforms-basic}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (let [db        (ts/create! :model/Database :name "my-db")
                  coll      (ts/create! :model/Collection :name "ETL" :namespace :transforms)
                  creator   (ts/create! :model/User :email "creator@example.com")
                  transform (create-native-transform! db creator (:id coll) "Orders Summary" "orders_summary")]
              (ts/create! :model/TransformTest
                          :transform_id (:id transform)
                          :creator_id   (:id creator)
                          :name         "My test"
                          :inputs       [{:table   {:schema "PUBLIC" :name "ORDERS"}
                                          :format  :rows
                                          :columns [{:name "ID" :cast_type "INTEGER"}]
                                          :rows    [{"ID" 1}]}]
                          :expectations [{:type :equals :name "one row" :format :sql :sql "SELECT 1 AS ID"}
                                         {:type :empty :name "no nulls" :sql "SELECT * FROM PUBLIC.orders_summary WHERE ID IS NULL"}])
              (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
          (testing "the file sits under the transform's path, with keywords written as strings"
            (is (=? {:transform_id string?
                     :creator_id   "creator@example.com"
                     :inputs       [{:format "rows" :columns [{:cast_type "INTEGER"}]}]
                     :expectations [{:type "equals" :format "sql"} {:type "empty"}]}
                    (yaml/parse-string
                     (slurp (io/file dump-dir "collections" "transforms" "etl" "orders_summary" "my_test.yaml"))))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (is (=? {:name         "My test"
                     :transform_id (t2/select-one-pk :model/Transform :name "Orders Summary")
                     :creator_id   (t2/select-one-pk :model/User :email "creator@example.com")
                     :inputs       [{:table   {:schema "PUBLIC" :name "ORDERS"}
                                     :format  :rows
                                     :columns [{:name "ID" :cast_type "INTEGER"}]
                                     :rows    [{"ID" 1}]}]
                     :expectations [{:type :equals :name "one row" :format :sql :sql "SELECT 1 AS ID"}
                                    {:type :empty :name "no nulls" :sql "SELECT * FROM PUBLIC.orders_summary WHERE ID IS NULL"}]}
                    (t2/select-one :model/TransformTest :name "My test")))))))))

;;; ---------------------------------- Transform test expectations round trip ----------------------------------
;;; Companion to transform-test-round-trip-test above, which covers the `equals`/`sql` and `empty` shapes. This
;;; one covers the `equals`/`rows` payload -- the only one carrying author-named columns and row maps -- and the
;;; claim that import normalizes and validates it the way a POST does.

(def ^:private round-trip-expectations
  "An `equals` whose column names are the hazardous ones -- `2024` would come back a number from YAML and a keyword
  from a JSON column, `order-id` a kebab-case keyword -- plus an `empty`."
  [{:type    :equals
    :name    "rows match"
    :format  :rows
    :columns [{:name "2024" :cast_type "INTEGER"}
              {:name "order-id" :cast_type "VARCHAR"}]
    :rows    [{"2024" 7 "order-id" "A-1"}
              {"2024" nil "order-id" "B-2"}]}
   {:type :empty
    :name "no nulls"
    :sql  "SELECT * FROM PUBLIC.revenue WHERE \"order-id\" IS NULL"}])

(deftest library-collection-name-round-trip-test
  (testing "Library collections export and load with their stored names, not their translated ones"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (collections/create-library-collection!)
          (mt/with-mock-i18n-bundles! {"zz" {:messages {"Library" "LIBRARY" "Data" "DATA" "Metrics" "METRICS"}}}
            (mt/with-user-locale "zz"
              (storage/store! (into [] (extract/extract {:include-h2? true :no-settings true}))
                              (storage.files/file-writer dump-dir)))))
        (let [^File file (m/find-first #(= "library.yaml" (.getName ^File %)) (file-seq (io/file dump-dir)))]
          (is (=? {:name "Library"} (yaml/from-file file))))
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (is (= #{"Library" "Data" "Metrics"}
                 (t2/select-fn-set :name (t2/table-name :model/Collection) :entity_id [:in ["librarylibrarylibrary"
                                                                                            "librarylibrarydatadat"
                                                                                            "librarylibrarymetrics"]]))))))))

(deftest translated-library-collection-name-import-test
  (testing "Library collection exported with its translated name loads with its stored name"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (collections/create-library-collection!)
          (storage/store! (into [] (extract/extract {:include-h2? true :no-settings true}))
                          (storage.files/file-writer dump-dir)))
        (let [^File file (m/find-first #(= "library.yaml" (.getName ^File %)) (file-seq (io/file dump-dir)))]
          (spit file (yaml/generate-string (assoc (yaml/from-file file) :name "LIBRARY"))))
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (is (= "Library"
                 (t2/select-one-fn :name (t2/table-name :model/Collection) :entity_id "librarylibrarylibrary"))))))))

(deftest transform-test-expectations-round-trip-test
  (testing "A transform test's expectations come back from an import as validated records, payload intact"
    (mt/with-premium-features #{:transforms-basic}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (let [transform-eid
                (ts/with-db source-db
                  (let [db        (ts/create! :model/Database :name "my-db")
                        coll      (ts/create! :model/Collection :name "ETL" :namespace :transforms)
                        creator   (ts/create! :model/User :email "creator@example.com")
                        transform (create-native-transform! db creator (:id coll) "Revenue Report" "revenue")]
                    (ts/create! :model/TransformTest
                                :transform_id (:id transform)
                                :creator_id   (:id creator)
                                :name         "Revenue by year"
                                :inputs       []
                                :expectations round-trip-expectations)
                    (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))
                    (:entity_id transform)))
                ;; Pins the storage path: a transform test is stored under its transform's serdes path.
                exported (yaml/parse-string
                          (slurp (io/file dump-dir "collections" "transforms" "etl" "revenue_report" "revenue_by_year.yaml")))]
            (testing "the transform is referenced by entity id, not by primary key"
              (is (= transform-eid (:transform_id exported))))
            (testing "row keys are written as YAML strings -- `2024:` unquoted would read back as a number"
              (is (= [#{(keyword "2024") :order-id} #{(keyword "2024") :order-id}]
                     (mapv (comp set keys) (get-in exported [:expectations 0 :rows])))))
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
              (let [imported     (t2/select-one :model/TransformTest :name "Revenue by year")
                    expectations (:expectations imported)]
                (testing "the transform reference resolves"
                  (is (= (t2/select-one-pk :model/Transform :name "Revenue Report")
                         (:transform_id imported))))
                (testing "serdes import gets the same validation as a POST: what it stored satisfies the schema"
                  (is (mr/validate ::data-testing.schema/expectations expectations))
                  (testing "and normalization ran, so a type arrives as a keyword rather than the YAML's string"
                    (is (= [:equals :empty] (mapv :type expectations)))))
                (testing "the payload is unchanged, row keys still strings"
                  (is (= round-trip-expectations expectations)))))))))))

;;; ------------------------------------------------- Card tests -------------------------------------------------

(def ^:private card-test-inputs
  [{:table   {:schema "PUBLIC" :name "ORDERS"}
    :format  :rows
    :columns [{:name "ID" :cast_type "INTEGER"}]
    :rows    [{"ID" 1}]}])

(def ^:private card-test-expectations
  [{:type :equals :name "one row" :format :rows :columns [{:name "ID" :cast_type "INTEGER"}] :rows [{"ID" 1}]}
   {:type :empty :name "no nulls" :sql "SELECT * FROM {{output}} WHERE ID IS NULL"}])

(defn- create-card-with-test!
  "Create, in the current app DB, a native Card on Database `db` with `card-props`, and a test of it named `test-name`
  by the User `creator`. Returns the Card."
  [db creator test-name & {:as card-props}]
  (let [card (ts/create! :model/Card
                         (merge {:database_id   (:id db)
                                 :creator_id    (:id creator)
                                 :dataset_query (lib/native-query (lib-be/application-database-metadata-provider (:id db))
                                                                  "SELECT 1 AS ID")}
                                card-props))]
    (ts/create! :model/CardTest
                :card_id      (:id card)
                :creator_id   (:id creator)
                :name         test-name
                :description  "Checks the card"
                :inputs       card-test-inputs
                :expectations card-test-expectations)
    card))

(defn- imported-card-test-is-the-exported-one
  "Assert that the CardTest named `test-name` in the current app DB is the one [[create-card-with-test!]] made, of the
  Card named `card-name`, created by `creator-email`."
  [test-name card-name creator-email]
  (is (=? {:name         test-name
           :description  "Checks the card"
           :card_id      (t2/select-one-pk :model/Card :name card-name)
           :creator_id   (t2/select-one-pk :model/User :email creator-email)
           :inputs       card-test-inputs
           :expectations card-test-expectations}
          (t2/select-one :model/CardTest :name test-name))))

(deftest card-test-of-a-card-in-a-collection-round-trip-test
  (testing "A card test is exported next to its card, and imported with its card"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (let [[card-eid test-eid]
              (ts/with-db source-db
                (let [db      (ts/create! :model/Database :name "my-db")
                      coll    (ts/create! :model/Collection :name "Finance")
                      creator (ts/create! :model/User :email "creator@example.com")
                      card    (create-card-with-test! db creator "Revenue ignores refunds"
                                                      :name "Revenue" :collection_id (:id coll))]
                  (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))
                  [(:entity_id card) (t2/select-one-fn :entity_id :model/CardTest :card_id (:id card))]))]
          (testing "the card's file, and the test's file in the directory named like it"
            (is (.isFile (io/file dump-dir "collections" "main" "finance" "revenue.yaml")))
            (is (=? {:entity_id    test-eid
                     :card_id      card-eid
                     :creator_id   "creator@example.com"
                     :inputs       [{:format "rows" :columns [{:cast_type "INTEGER"}]}]
                     :expectations [{:type "equals" :format "rows"} {:type "empty"}]
                     :serdes/meta  [{:model "CardTest"}]}
                    (yaml/parse-string
                     (slurp (io/file dump-dir "collections" "main" "finance" "revenue" "revenue_ignores_refunds.yaml"))))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (imported-card-test-is-the-exported-one "Revenue ignores refunds" "Revenue" "creator@example.com")
            (is (= test-eid (t2/select-one-fn :entity_id :model/CardTest :name "Revenue ignores refunds")))))))))

(deftest saved-test-now-round-trip-test
  (testing "A test's `now` is exported as an ISO-8601 date-time and imported as the same moment"
    (mt/with-premium-features #{:transforms-basic}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (let [now (t/offset-date-time "2026-10-13T09:00:00+09:00")]
            (ts/with-db source-db
              (let [db        (ts/create! :model/Database :name "my-db")
                    creator   (ts/create! :model/User :email "creator@example.com")
                    coll      (ts/create! :model/Collection :name "Finance")
                    card      (create-card-with-test! db creator "Pinned card test" :name "Revenue" :collection_id (:id coll))
                    etl       (ts/create! :model/Collection :name "ETL" :namespace :transforms)
                    transform (create-native-transform! db creator (:id etl) "Revenue Report" "revenue")]
                (t2/update! :model/CardTest :card_id (:id card) {:now now})
                (ts/create! :model/TransformTest
                            :transform_id (:id transform)
                            :creator_id   (:id creator)
                            :name         "Pinned transform test"
                            :now          now
                            :inputs       []
                            :expectations card-test-expectations)
                (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
            (testing "the file holds the moment, in UTC whatever offset it was set with"
              (is (= "2026-10-13T00:00:00Z"
                     (:now (yaml/parse-string
                            (slurp (io/file dump-dir "collections" "main" "finance" "revenue" "pinned_card_test.yaml")))))))
            (ts/with-db dest-db
              (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
              (doseq [[model test-name] [[:model/CardTest "Pinned card test"] [:model/TransformTest "Pinned transform test"]]]
                (testing model
                  (is (= (t/instant now)
                         (t/instant (t2/select-one-fn :now model :name test-name)))))))))))))

(deftest card-test-of-a-card-in-a-dashboard-round-trip-test
  (testing "A test of a card saved in a dashboard is exported next to the card, under the dashboard"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "my-db")
                coll    (ts/create! :model/Collection :name "Finance")
                dash    (ts/create! :model/Dashboard :name "Monthly" :collection_id (:id coll))
                creator (ts/create! :model/User :email "creator@example.com")
                card    (create-card-with-test! db creator "Revenue ignores refunds"
                                                :name "Revenue" :collection_id (:id coll) :dashboard_id (:id dash))]
            (ts/create! :model/DashboardCard :dashboard_id (:id dash) :card_id (:id card))
            (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
        (testing "the card's file, and the test's file in the directory named like it"
          (is (.isFile (io/file dump-dir "collections" "main" "finance" "monthly" "revenue.yaml")))
          (is (.isFile (io/file dump-dir "collections" "main" "finance" "monthly" "revenue" "revenue_ignores_refunds.yaml"))))
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (testing "premise: the card is in its dashboard"
            (is (= (t2/select-one-pk :model/Dashboard :name "Monthly")
                   (t2/select-one-fn :dashboard_id :model/Card :name "Revenue"))))
          (imported-card-test-is-the-exported-one "Revenue ignores refunds" "Revenue" "creator@example.com"))))))

(defn- exported-card-eids
  "The entity ids of the Cards in `entities`, and the entity ids of the Cards their CardTests test."
  [entities]
  (let [eids (fn [model k] (into #{} (comp (filter #(= model (-> % :serdes/meta last :model))) (map k)) entities))]
    {:cards  (eids "Card" :entity_id)
     :tested (eids "CardTest" :card_id)}))

(deftest selective-export-takes-the-tests-of-exported-cards-test
  (testing "An export takes the tests of the cards it exports, and no others"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (let [db       (ts/create! :model/Database :name "my-db")
              finance  (ts/create! :model/Collection :name "Finance")
              sales    (ts/create! :model/Collection :name "Sales")
              creator  (ts/create! :model/User :email "creator@example.com")
              revenue  (create-card-with-test! db creator "Revenue ignores refunds"
                                               :name "Revenue" :collection_id (:id finance))
              orders   (create-card-with-test! db creator "Orders are positive"
                                               :name "Orders" :collection_id (:id sales))
              tested   (fn [opts] (:tested (exported-card-eids (extract/extract (assoc opts :include-h2? true)))))]
          (testing "the collection's card test, through its card"
            (is (= #{(:entity_id revenue)}
                   (tested {:targets [[:model/Collection (:id finance)]]}))))
          (testing "a card targeted directly brings its test"
            (is (= #{(:entity_id revenue)}
                   (tested {:targets [[:model/Card (:id revenue)]]}))))
          (testing "a full export takes every card test"
            (is (= #{(:entity_id revenue) (:entity_id orders)}
                   (tested {}))))
          (testing "an export with no collections takes no card tests"
            (is (= #{} (tested {:no-collections true})))))))))

(deftest export-takes-no-test-of-a-card-it-leaves-out-test
  (testing "An export of a targeted card takes no test of the card when it leaves the card out"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (let [{:keys [current-eid current archived exploration]}
              (ts/with-db source-db
                (let [db       (ts/create! :model/Database :name "my-db")
                      finance  (ts/create! :model/Collection :name "Finance")
                      creator  (ts/create! :model/User :email "creator@example.com")
                      current  (create-card-with-test! db creator "Revenue ignores refunds"
                                                       :name "Revenue" :collection_id (:id finance))
                      old      (create-card-with-test! db creator "Old revenue ignores refunds"
                                                       :name "Old revenue" :collection_id (:id finance) :archived true)
                      expl     (ts/create! :model/Exploration :name "Exploration")
                      summary  (ts/create! :model/Document :name "Summary" :collection_id (:id finance)
                                           :creator_id (:id creator) :exploration_id (:id expl))
                      explored (create-card-with-test! db creator "Explored revenue ignores refunds"
                                                       :name "Explored revenue" :collection_id (:id finance)
                                                       :document_id (:id summary))
                      export   (fn [card opts]
                                 (into [] (extract/extract (merge {:targets [[:model/Card (:id card)]] :include-h2? true}
                                                                  opts))))
                      archived (export old {:skip-archived true})]
                  (storage/store! (seq archived) (storage.files/file-writer dump-dir))
                  {:current-eid (:entity_id current)
                   :current     (exported-card-eids (export current {:skip-archived true}))
                   :archived    (exported-card-eids archived)
                   :exploration (exported-card-eids (export explored {}))}))]
          (testing "control: a targeted card the export writes brings its test"
            (is (= {:cards #{current-eid} :tested #{current-eid}} current)))
          (testing "an archived targeted card under skip-archived"
            (testing "premise: the export leaves out the card"
              (is (= #{} (:cards archived))))
            (testing "the export takes no test of the card"
              (is (= #{} (:tested archived))))
            (testing "the dump loads"
              (ts/with-db dest-db
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))))))
          (testing "a targeted card of an exploration document"
            (testing "premise: the export leaves out the card"
              (is (= #{} (:cards exploration))))
            (testing "the export takes no test of the card"
              (is (= #{} (:tested exploration))))))))))

(deftest import-publishes-no-card-test-events-test
  (testing "An import writes no CardTest revision and no CardTest audit row"
    (mt/with-premium-features #{:audit-app}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (let [db      (ts/create! :model/Database :name "my-db")
                  coll    (ts/create! :model/Collection :name "Finance")
                  creator (ts/create! :model/User :email "creator@example.com")]
              (create-card-with-test! db creator "Revenue ignores refunds" :name "Revenue" :collection_id (:id coll))
              (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (testing "premise: the test is imported"
              (is (t2/exists? :model/CardTest :name "Revenue ignores refunds")))
            (is (zero? (t2/count :model/Revision :model "CardTest")))
            (is (zero? (t2/count :model/AuditLog :model "CardTest")))
            (testing "control: an edit through the write function writes both"
              (mt/with-current-user (t2/select-one-pk :model/User :email "creator@example.com")
                (data-testing.models.card-test/update-card-tests! [{:id (t2/select-one-pk :model/CardTest :name "Revenue ignores refunds") :description "Edited"}]))
              (is (= 1 (t2/count :model/Revision :model "CardTest")))
              (is (= 1 (t2/count :model/AuditLog :model "CardTest"))))))))))

(deftest card-test-of-a-card-in-a-document-round-trip-test
  (testing "A test of a card saved in a document is exported next to the card, under the document"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "my-db")
                coll    (ts/create! :model/Collection :name "Finance")
                creator (ts/create! :model/User :email "creator@example.com")
                doc     (ts/create! :model/Document :name "Summary" :collection_id (:id coll) :creator_id (:id creator))]
            (create-card-with-test! db creator "Revenue ignores refunds"
                                    :name "Revenue" :collection_id (:id coll) :document_id (:id doc))
            (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
        (testing "the card's file, and the test's file in the directory named like it"
          (is (.isFile (io/file dump-dir "collections" "main" "finance" "summary" "revenue.yaml")))
          (is (.isFile (io/file dump-dir "collections" "main" "finance" "summary" "revenue" "revenue_ignores_refunds.yaml"))))
        (ts/with-db dest-db
          (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
          (testing "premise: the card is in its document"
            (is (= (t2/select-one-pk :model/Document :name "Summary")
                   (t2/select-one-fn :document_id :model/Card :name "Revenue"))))
          (imported-card-test-is-the-exported-one "Revenue ignores refunds" "Revenue" "creator@example.com"))))))

(deftest card-test-of-a-card-in-the-root-collection-is-exported-next-to-the-card-test
  (testing "A test of a card in the root collection is exported in the directory named like the card's file"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "my-db")
                creator (ts/create! :model/User :email "creator@example.com")]
            (create-card-with-test! db creator "Revenue ignores refunds" :name "Revenue" :collection_id nil)
            (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
        (is (.isFile (io/file dump-dir "collections" "main" "revenue.yaml")))
        (is (.isFile (io/file dump-dir "collections" "main" "revenue" "revenue_ignores_refunds.yaml")))))))

(deftest card-tests-of-cards-with-the-same-name-are-exported-next-to-their-own-cards-test
  (testing "Tests of two cards with the same name are each exported in the directory named like their own card's file"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db]
        (ts/with-db source-db
          (let [db      (ts/create! :model/Database :name "my-db")
                coll    (ts/create! :model/Collection :name "Finance")
                creator (ts/create! :model/User :email "creator@example.com")
                cards   (mapv #(create-card-with-test! db creator % :name "Revenue" :collection_id (:id coll))
                              ["Revenue ignores refunds" "Revenue counts sales"])
                exported (into [] (extract/extract {:include-h2? true}))]
            (storage/store! (seq exported) (storage.files/file-writer dump-dir))
            (let [card-file (into {} (for [file ["revenue.yaml" "revenue_2.yaml"]]
                                       [(:entity_id (yaml/from-file (io/file dump-dir "collections" "main" "finance" file)))
                                        (str/replace file #"\.yaml$" "")]))]
              (testing "premise: the two cards have files of different names"
                (is (= (set (map :entity_id cards)) (set (keys card-file)))))
              (doseq [{card-eid :card_id test-name :name} (by-model exported "CardTest")]
                (testing test-name
                  (is (.isFile (io/file dump-dir "collections" "main" "finance" (card-file card-eid)
                                        ({"Revenue ignores refunds" "revenue_ignores_refunds.yaml"
                                          "Revenue counts sales"    "revenue_counts_sales.yaml"} test-name)))))))))))))

(deftest reimport-publishes-no-card-test-update-event-test
  (testing "A re-import that updates a card test publishes no CardTest event and writes no CardTest audit row"
    (mt/with-premium-features #{:audit-app}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (let [db      (ts/create! :model/Database :name "my-db")
                  coll    (ts/create! :model/Collection :name "Finance")
                  creator (ts/create! :model/User :email "creator@example.com")]
              (create-card-with-test! db creator "Revenue ignores refunds" :name "Revenue" :collection_id (:id coll))
              (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (mt/with-current-user (t2/select-one-pk :model/User :email "creator@example.com")
              (t2/update! :model/CardTest :name "Revenue ignores refunds" {:description "Edited"}))
            (let [audit-rows (t2/count :model/AuditLog :model "CardTest")
                  published  (atom [])
                  publish    events/publish-event!]
              (with-redefs [events/publish-event! (fn [topic event]
                                                    (swap! published conj [topic (:user-id event)])
                                                    (publish topic event))]
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))))
              (testing "premise: the re-import updated the test"
                (is (= "Checks the card"
                       (t2/select-one-fn :description :model/CardTest :name "Revenue ignores refunds"))))
              (testing "no CardTest event is published"
                (is (= [] (filter #{:event/card-test-create :event/card-test-update :event/card-test-delete}
                                  @published))))
              (testing "no CardTest audit row is written"
                (is (= audit-rows (t2/count :model/AuditLog :model "CardTest")))))))))))

(defn- export-cards-dashboard-and-model!
  "Create, in the current app DB, two questions, a model and a Dashboard on a new Database, and a second Database, and
  dump them to `dump-dir`."
  [dump-dir]
  (let [db      (ts/create! :model/Database :name "my-db" :settings {:persist-models-enabled true})
        _       (ts/create! :model/Database :name "other-db")
        coll    (ts/create! :model/Collection :name "Finance")
        creator (ts/create! :model/User :email "creator@example.com")
        card    (fn [card-name card-type]
                  (ts/create! :model/Card
                              :name          card-name
                              :type          card-type
                              :database_id   (:id db)
                              :creator_id    (:id creator)
                              :collection_id (:id coll)
                              :dataset_query (lib/native-query (lib-be/application-database-metadata-provider (:id db))
                                                               "SELECT 1 AS ID")))
        orders  (card "Orders" :question)
        _       (card "Refunds" :question)
        _       (card "Revenue model" :model)
        dash    (ts/create! :model/Dashboard :name "Finance" :creator_id (:id creator) :collection_id (:id coll))]
    (ts/create! :model/DashboardCard :dashboard_id (:id dash) :card_id (:id orders))
    (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))

(defn- records-of-import!
  "What the import of `dump-dir`, run as `user-id`, records in the current app DB: the Revisions and audit rows of its
  Cards and Dashboards by model and the PersistedInfos of its Cards, and how many database syncs it started."
  [dump-dir user-id]
  (let [syncs (atom 0)
        count-sync (fn [& _] (swap! syncs inc) nil)]
    (mt/with-dynamic-fn-redefs [sync/start-initial-sync!      count-sync
                                sync.sync/start-initial-sync! count-sync]
      (let [load! #(is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))]
        (if user-id
          (mt/with-current-user user-id (load!))
          (load!))))
    {:revisions     (frequencies (map (juxt :model :is_creation :user_id)
                                      (t2/query {:select [:model :is_creation :user_id]
                                                 :from   [(t2/table-name :model/Revision)]
                                                 :where  [:in :model ["Card" "Dashboard"]]})))
     :audit         (frequencies (map (juxt :topic :user_id)
                                      (t2/query {:select [:topic :user_id]
                                                 :from   [(t2/table-name :model/AuditLog)]
                                                 :where  [:in :model ["Card" "Dashboard"]]})))
     :persisted     (set (t2/select-fn-vec :card_id :model/PersistedInfo))
     :syncs         @syncs}))

(deftest import-by-user-records-as-user-edits-test
  (testing "An import started by a user records its Cards and Dashboards as that user's creations, a Dashboard's parts as its update, and starts no sync"
    (mt/with-premium-features #{:audit-app}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (export-cards-dashboard-and-model! dump-dir))
          (ts/with-db dest-db
            (mt/with-dynamic-fn-redefs [model-persistence.settings/persisted-models-enabled (constantly true)]
              (let [importer (:id (ts/create! :model/User :email "importer@example.com"))
                    _        (ts/create! :model/Database :name "my-db" :settings {:persist-models-enabled true})
                    records  (records-of-import! dump-dir importer)
                    model-id (t2/select-one-pk :model/Card :name "Revenue model")]
                (is (= {["Card" true importer]       3
                        ["Dashboard" true importer]  1
                        ["Dashboard" false importer] 1}
                       (:revisions records)))
                (is (= {["card-create" importer]      3
                        ["dashboard-create" importer] 1}
                       (:audit records)))
                (is (= 0 (:syncs records)))
                (is (= #{model-id} (:persisted records)))))))))))

(deftest import-without-user-records-nothing-test
  (testing "An import that no user started records no Revision, audit row or PersistedInfo, and starts no sync"
    (mt/with-premium-features #{:audit-app}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (export-cards-dashboard-and-model! dump-dir))
          (ts/with-db dest-db
            (mt/with-dynamic-fn-redefs [model-persistence.settings/persisted-models-enabled (constantly true)]
              (ts/create! :model/Database :name "my-db" :settings {:persist-models-enabled true})
              (is (= {:revisions {} :audit {} :persisted #{} :syncs 0}
                     (records-of-import! dump-dir nil))))))))))

(deftest first-import-publishes-no-saved-test-event-test
  (testing "An import that inserts a card test and a transform test publishes no event and writes no audit or revision row for them"
    (mt/with-premium-features #{:audit-app :transforms-basic}
      (ts/with-random-dump-dir [dump-dir "serdesv2-"]
        (ts/with-dbs [source-db dest-db]
          (ts/with-db source-db
            (let [db        (ts/create! :model/Database :name "my-db")
                  coll      (ts/create! :model/Collection :name "Finance")
                  etl       (ts/create! :model/Collection :name "ETL" :namespace :transforms)
                  creator   (ts/create! :model/User :email "creator@example.com")
                  transform (ts/create! :model/Transform
                                        :name          "Orders Summary"
                                        :collection_id (:id etl)
                                        :creator_id    (:id creator)
                                        :source        {:type  :query
                                                        :query (lib/native-query (lib-be/application-database-metadata-provider (:id db)) "SELECT 1 AS ID")}
                                        :target        {:database (:id db) :type "table" :schema "PUBLIC" :name "orders_summary"})]
              (create-card-with-test! db creator "Revenue ignores refunds" :name "Revenue" :collection_id (:id coll))
              (ts/create! :model/TransformTest
                          :transform_id (:id transform)
                          :creator_id   (:id creator)
                          :name         "My test"
                          :inputs       card-test-inputs
                          :expectations [{:type :empty :name "no nulls" :sql "SELECT 1 WHERE 1 = 0"}])
              (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))))
          (ts/with-db dest-db
            (let [published (atom [])
                  publish   events/publish-event!]
              (with-redefs [events/publish-event! (fn [topic event]
                                                    (swap! published conj [topic (:user-id event)])
                                                    (publish topic event))]
                (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir))))
              (testing "premise: the import inserted both tests"
                (imported-card-test-is-the-exported-one "Revenue ignores refunds" "Revenue" "creator@example.com")
                (is (=? {:transform_id (t2/select-one-pk :model/Transform :name "Orders Summary")
                         :creator_id   (t2/select-one-pk :model/User :email "creator@example.com")}
                        (t2/select-one :model/TransformTest :name "My test"))))
              (testing "the saved-test events name no user"
                (is (= #{nil} (into #{} (comp (filter (comp #{:event/card-test-create :event/card-test-update :event/card-test-delete
                                                              :event/transform-test-create :event/transform-test-update
                                                              :event/transform-test-delete}
                                                            first))
                                              (map second))
                                    @published))))
              (testing "no audit or revision row is written for the tests"
                (is (zero? (t2/count :model/AuditLog :model [:in ["CardTest" "TransformTest"]])))
                (is (zero? (t2/count :model/Revision :model [:in ["CardTest" "TransformTest"]])))))))))))

;;; ------------------------------------------------ Segment tests ------------------------------------------------

(def ^:private segment-test-expectations
  [{:type :empty :name "no adults" :sql "SELECT * FROM {{output}} WHERE AGE >= 18"}])

(defn- create-segment-with-test!
  "Create, in the current app DB, the Database `my-db` with the table `customers`, a segment \"Minors\" on it with
  `segment-props`, and a test named `test-name` of the segment, created by the User `creator`. Returns the Segment."
  [creator test-name & {:as segment-props}]
  (let [db      (ts/create! :model/Database :name "my-db")
        table   (ts/create! :model/Table :name "customers" :db_id (:id db))
        field   (ts/create! :model/Field :name "AGE" :table_id (:id table))
        mp      (lib-be/application-database-metadata-provider (:id db))
        segment (ts/create! :model/Segment
                            (merge {:table_id   (:id table)
                                    :name       "Minors"
                                    :creator_id (:id creator)
                                    :definition (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                    (lib/filter (lib/< (lib.metadata/field mp (:id field)) 18)))}
                                   segment-props))]
    (ts/create! :model/SegmentTest
                :segment_id   (:id segment)
                :creator_id   (:id creator)
                :name         test-name
                :description  "Checks the segment"
                :inputs       [{:table   {:name "customers"}
                                :format  :rows
                                :columns [{:name "AGE" :cast_type "INTEGER"}]
                                :rows    [{"AGE" 12}]}]
                :expectations segment-test-expectations)
    segment))

(deftest segment-test-round-trip-test
  (testing "A segment test is exported next to its segment, and imported with it"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (let [[segment-eid test-eid]
              (ts/with-db source-db
                (let [creator (ts/create! :model/User :email "creator@example.com")
                      segment (create-segment-with-test! creator "Minors are under 18")]
                  (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))
                  [(:entity_id segment) (t2/select-one-fn :entity_id :model/SegmentTest :segment_id (:id segment))]))
              segment-dir (io/file dump-dir "databases" "my_db" "tables" "customers" "segments")]
          (testing "the segment's file, and the test's file in the directory named like it"
            (is (.isFile (io/file segment-dir "minors.yaml")))
            (is (=? {:entity_id    test-eid
                     :segment_id   segment-eid
                     :creator_id   "creator@example.com"
                     :expectations [{:type "empty"}]
                     :serdes/meta  [{:model "SegmentTest"}]}
                    (yaml/parse-string (slurp (io/file segment-dir "minors" "minors_are_under_18.yaml"))))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (testing "an import with no user records no audit or revision row for the test"
              (is (zero? (t2/count :model/AuditLog :model "SegmentTest")))
              (is (zero? (t2/count :model/Revision :model "SegmentTest"))))
            (is (=? {:name         "Minors are under 18"
                     :description  "Checks the segment"
                     :entity_id    test-eid
                     :segment_id   (t2/select-one-pk :model/Segment :entity_id segment-eid)
                     :creator_id   (t2/select-one-pk :model/User :email "creator@example.com")
                     :expectations segment-test-expectations}
                    (t2/select-one :model/SegmentTest :entity_id test-eid)))))))))

(deftest export-takes-the-tests-of-the-segments-it-takes-test
  (testing "An export takes a segment's test with the data model, none without it, and none of an archived segment when it skips archived content"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (let [creator (ts/create! :model/User :email "creator@example.com")
              segment (create-segment-with-test! creator "Minors are under 18" :archived true)
              tested  (fn [opts]
                        (into #{}
                              (comp (filter #(= "SegmentTest" (-> % :serdes/meta last :model)))
                                    (map :segment_id))
                              (extract/extract (assoc opts :include-h2? true))))]
          (testing "control: an export of the data model takes the segment's test"
            (is (= #{(:entity_id segment)} (tested {}))))
          (testing "an export without the data model takes no segment test"
            (is (= #{} (tested {:no-data-model true}))))
          (testing "an export that skips archived content takes no test of an archived segment"
            (is (= #{} (tested {:skip-archived true})))))))))

(deftest export-of-a-collection-takes-the-tests-of-the-segments-of-its-published-tables-test
  (testing "An export of a collection takes the tests of the segments on its published tables, and no others"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (let [creator  (ts/create! :model/User :email "creator@example.com")
              library  (ts/create! :model/Collection :name "Library")
              segment  (create-segment-with-test! creator "Minors are under 18")
              db-id    (t2/select-one-fn :db_id :model/Table :id (:table_id segment))
              table    (ts/create! :model/Table :name "accounts" :db_id db-id)
              field    (ts/create! :model/Field :name "AGE" :table_id (:id table))
              mp       (lib-be/application-database-metadata-provider db-id)
              other    (ts/create! :model/Segment
                                   :table_id   (:id table)
                                   :name       "Elsewhere"
                                   :creator_id (:id creator)
                                   :definition (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                   (lib/filter (lib/< (lib.metadata/field mp (:id field)) 18))))
              _        (ts/create! :model/SegmentTest
                                   :segment_id   (:id other)
                                   :creator_id   (:id creator)
                                   :name         "Elsewhere is tested"
                                   :expectations segment-test-expectations)
              _        (ts/create! :model/TableUserSettings
                                   :table_id (:table_id segment) :is_published true :collection_id (:id library))
              exported (fn [opts model k]
                         (into #{}
                               (comp (filter #(= model (-> % :serdes/meta last :model)))
                                     (map k))
                               (extract/extract (assoc opts :include-h2? true))))
              targeted {:targets [[:model/Collection (:id library)]] :no-data-model true}]
          (testing "control: an export of the data model takes the tests of both segments"
            (is (= #{(:entity_id segment) (:entity_id other)}
                   (exported {} "SegmentTest" :segment_id))))
          (testing "premise: the export of the collection takes the segment on its published table, and not the other"
            (is (= #{(:entity_id segment)}
                   (exported targeted "Segment" :entity_id))))
          (testing "the export of the collection takes the test of that segment, and not the other test"
            (is (= #{(:entity_id segment)}
                   (exported targeted "SegmentTest" :segment_id)))))))))

(deftest selection-by-ids-takes-the-segment-tests-it-names-test
  (testing "A selection of segment tests by their ids takes those tests"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (dotimes [_ 2] (ts/create! :model/Segment))
        (let [creator (ts/create! :model/User :email "creator@example.com")
              segment (create-segment-with-test! creator "Minors are under 18")
              test-id (t2/select-one-pk :model/SegmentTest :segment_id (:id segment))
              row-ids (fn [opts] (into #{} (map :id) (select/select-rows :model/SegmentTest opts)))]
          (testing "premise: the test's id is not its segment's id"
            (is (not= (:id segment) test-id)))
          (testing "control: a selection without ids takes the test"
            (is (contains? (row-ids {}) test-id)))
          (testing "select-rows takes the test it names"
            (is (= #{test-id} (row-ids {:ids [test-id]}))))
          (testing "select-ids takes the test it names"
            (is (= #{test-id} (set (select/select-ids :model/SegmentTest {:ids [test-id]}))))))))))

;;; ------------------------------------------------ Measure tests ------------------------------------------------

(def ^:private measure-test-expectations
  [{:type :empty :name "counts no adults" :sql "SELECT * FROM {{output}} WHERE result <> 1"}])

(def ^:private measure-test-now
  (t/offset-date-time "2026-10-13T09:00:00+09:00"))

(defn- create-measure-with-test!
  "Create, in the current app DB, the Database `my-db` with the table `customers`, a measure \"Minors\" on it with
  `measure-props`, and a test named `test-name` of the measure, created by the User `creator`. Returns the Measure."
  [creator test-name & {:as measure-props}]
  (let [db      (ts/create! :model/Database :name "my-db")
        table   (ts/create! :model/Table :name "customers" :db_id (:id db))
        field   (ts/create! :model/Field :name "AGE" :table_id (:id table))
        mp      (lib-be/application-database-metadata-provider (:id db))
        measure (ts/create! :model/Measure
                            (merge {:table_id   (:id table)
                                    :name       "Minors"
                                    :creator_id (:id creator)
                                    :definition (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                    (lib/aggregate (lib/count-where (lib/< (lib.metadata/field mp (:id field)) 18))))}
                                   measure-props))]
    (ts/create! :model/MeasureTest
                :measure_id   (:id measure)
                :creator_id   (:id creator)
                :name         test-name
                :description  "Checks the measure"
                :inputs       [{:table   {:name "customers"}
                                :format  :rows
                                :columns [{:name "AGE" :cast_type "INTEGER"}]
                                :rows    [{"AGE" 12}]}]
                :expectations measure-test-expectations
                :now          measure-test-now)
    measure))

(deftest measure-test-round-trip-test
  (testing "A measure test is exported next to its measure, and imported with it"
    (ts/with-random-dump-dir [dump-dir "serdesv2-"]
      (ts/with-dbs [source-db dest-db]
        (let [[measure-eid test-eid]
              (ts/with-db source-db
                (let [creator (ts/create! :model/User :email "creator@example.com")
                      measure (create-measure-with-test! creator "Minors are under 18")]
                  (storage/store! (seq (into [] (extract/extract {:include-h2? true}))) (storage.files/file-writer dump-dir))
                  [(:entity_id measure) (t2/select-one-fn :entity_id :model/MeasureTest :measure_id (:id measure))]))
              measure-dir (io/file dump-dir "databases" "my_db" "tables" "customers" "measures")]
          (testing "the measure's file, and the test's file in the directory named like it"
            (is (.isFile (io/file measure-dir "minors.yaml")))
            (is (=? {:entity_id    test-eid
                     :measure_id   measure-eid
                     :creator_id   "creator@example.com"
                     :expectations [{:type "empty"}]
                     :now          "2026-10-13T00:00:00Z"
                     :serdes/meta  [{:model "MeasureTest"}]}
                    (yaml/parse-string (slurp (io/file measure-dir "minors" "minors_are_under_18.yaml"))))))
          (ts/with-db dest-db
            (is (serdes.load/load-metabase! (ingest/ingest-yaml dump-dir)))
            (testing "an import with no user records no audit or revision row for the test"
              (is (zero? (t2/count :model/AuditLog :model "MeasureTest")))
              (is (zero? (t2/count :model/Revision :model "MeasureTest"))))
            (is (=? {:name         "Minors are under 18"
                     :description  "Checks the measure"
                     :entity_id    test-eid
                     :measure_id   (t2/select-one-pk :model/Measure :entity_id measure-eid)
                     :creator_id   (t2/select-one-pk :model/User :email "creator@example.com")
                     :expectations measure-test-expectations}
                    (t2/select-one :model/MeasureTest :entity_id test-eid)))
            (testing "the test reads the same moment"
              (is (= (t/instant measure-test-now)
                     (t/instant (t2/select-one-fn :now :model/MeasureTest :entity_id test-eid)))))))))))

(deftest export-takes-the-tests-of-the-measures-it-takes-test
  (testing "An export takes a measure's test with the data model, and none of an archived measure when it skips archived content"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (let [creator (ts/create! :model/User :email "creator@example.com")
              measure (create-measure-with-test! creator "Minors are under 18" :archived true)
              tested  (fn [opts]
                        (into #{}
                              (comp (filter #(= "MeasureTest" (-> % :serdes/meta last :model)))
                                    (map :measure_id))
                              (extract/extract (assoc opts :include-h2? true))))]
          (testing "control: an export of the data model takes the measure's test"
            (is (= #{(:entity_id measure)} (tested {}))))
          (testing "an export that skips archived content takes no test of an archived measure"
            (is (= #{} (tested {:skip-archived true})))))))))

(deftest export-of-a-collection-takes-the-tests-of-the-measures-of-its-published-tables-test
  (testing "An export of a collection takes the tests of the measures on its published tables, and no others"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (let [creator  (ts/create! :model/User :email "creator@example.com")
              library  (ts/create! :model/Collection :name "Library")
              measure  (create-measure-with-test! creator "Minors are under 18")
              db-id    (t2/select-one-fn :db_id :model/Table :id (:table_id measure))
              table    (ts/create! :model/Table :name "accounts" :db_id db-id)
              field    (ts/create! :model/Field :name "AGE" :table_id (:id table))
              mp       (lib-be/application-database-metadata-provider db-id)
              other    (ts/create! :model/Measure
                                   :table_id   (:id table)
                                   :name       "Elsewhere"
                                   :creator_id (:id creator)
                                   :definition (-> (lib/query mp (lib.metadata/table mp (:id table)))
                                                   (lib/aggregate (lib/count-where (lib/< (lib.metadata/field mp (:id field)) 18)))))
              _        (ts/create! :model/MeasureTest
                                   :measure_id   (:id other)
                                   :creator_id   (:id creator)
                                   :name         "Elsewhere is tested"
                                   :expectations measure-test-expectations)
              _        (ts/create! :model/TableUserSettings
                                   :table_id (:table_id measure) :is_published true :collection_id (:id library))
              exported (fn [opts model k]
                         (into #{}
                               (comp (filter #(= model (-> % :serdes/meta last :model)))
                                     (map k))
                               (extract/extract (assoc opts :include-h2? true))))
              targeted {:targets [[:model/Collection (:id library)]] :no-data-model true}]
          (testing "control: an export of the data model takes the tests of both measures"
            (is (= #{(:entity_id measure) (:entity_id other)}
                   (exported {} "MeasureTest" :measure_id))))
          (testing "premise: the export of the collection takes the measure on its published table, and not the other"
            (is (= #{(:entity_id measure)}
                   (exported targeted "Measure" :entity_id))))
          (testing "the export of the collection takes the test of that measure, and not the other test"
            (is (= #{(:entity_id measure)}
                   (exported targeted "MeasureTest" :measure_id)))))))))

(deftest selection-by-ids-takes-the-measure-tests-it-names-test
  (testing "A selection of measure tests by their ids takes those tests"
    (ts/with-dbs [source-db]
      (ts/with-db source-db
        (dotimes [_ 2] (ts/create! :model/Measure))
        (let [creator (ts/create! :model/User :email "creator@example.com")
              measure (create-measure-with-test! creator "Minors are under 18")
              test-id (t2/select-one-pk :model/MeasureTest :measure_id (:id measure))
              row-ids (fn [opts] (into #{} (map :id) (select/select-rows :model/MeasureTest opts)))]
          (testing "premise: the test's id is not its measure's id"
            (is (not= (:id measure) test-id)))
          (testing "control: a selection without ids takes the test"
            (is (contains? (row-ids {}) test-id)))
          (testing "select-rows takes the test it names"
            (is (= #{test-id} (row-ids {:ids [test-id]}))))
          (testing "select-ids takes the test it names"
            (is (= #{test-id} (set (select/select-ids :model/MeasureTest {:ids [test-id]}))))))))))
