(ns ^:mb/driver-tests ^:mb/transforms-python-test metabase-enterprise.transforms.incremental-test
  "Tests for incremental transforms functionality."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.transforms.incremental-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase-enterprise.transforms-python.python-runner :as python-runner]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.canceling :as canceling]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.transforms.index-test-util :as index-util]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.transforms.test-dataset :as transforms-dataset]
   [metabase.transforms.test-util :as transforms.tu :refer [with-transform-cleanup!]]
   [metabase.util :as u]
   [next.jdbc :as next.jdbc]
   [next.jdbc.result-set :as jdbc.rs]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime)))

(def ^:private transforms-test
  "A private copy of [[transforms-dataset/transforms-test]]. The tests here insert rows into its `transforms_products`
  table and delete them afterwards. The shared dataset is static, and drivers like Snowflake, BigQuery and MotherDuck
  share static datasets between concurrent CI jobs, so tests elsewhere that read `transforms_products` would see the
  extra rows. With `:static false` each test run gets its own copy. It needs its own name too, because the app DB finds
  dataset databases by name."
  (-> transforms-dataset/transforms-test
      (assoc :database-name "transforms-incremental-test")
      (assoc-in [:options :static] false)))

(def checkpoint-configs
  {:integer {:field-name "id"
             :template-tag-type :number
             :expected-initial-checkpoint 16
             :expected-second-checkpoint 17}
   :float {:field-name "price"
           :template-tag-type :number
           :expected-initial-checkpoint 199.99
           :expected-second-checkpoint 379.99}
   :temporal {:field-name "created_at"
              :template-tag-type :text
              :expected-initial-checkpoint #t "2024-01-16T10:00:00Z"
              :expected-second-checkpoint #t "2024-01-20T10:00:00Z"}})

(defn- valid-checkpoint-transform-combo?
  "Check if a checkpoint type and transform type combination is valid.
   With table tag expansion, all combinations are now supported."
  [_checkpoint-type _transform-type]
  true)

(defn- build-table-query-with-order-by
  "Wraps the original build-table-query to add ORDER BY for deterministic test results."
  [original-fn table-id source-incremental-strategy transform-id limit checkpoint-field]
  (let [query (original-fn table-id source-incremental-strategy transform-id limit)
        db-id (t2/select-one-fn :db_id (t2/table-name :model/Table) :id table-id)
        metadata-provider (lib-be/application-database-metadata-provider db-id)
        ;; Find the checkpoint field in the table metadata
        checkpoint-col (->> (lib.metadata/fields metadata-provider table-id)
                            (filter #(= (:name %) checkpoint-field))
                            first)]
    (if checkpoint-col
      (lib/order-by query checkpoint-col)
      query)))

(defmacro with-python-order-by!
  "Execute body with python-runner/build-table-query redef'd to include ORDER BY for deterministic test results."
  [checkpoint-field & body]
  `(let [original-fn# @#'python-runner/build-table-query]
     (with-redefs [python-runner/build-table-query
                   (fn [table-id# source-incremental-strategy# transform-id# limit#]
                     (build-table-query-with-order-by original-fn# table-id# source-incremental-strategy# transform-id# limit# ~checkpoint-field))]
       ~@body)))

(defn- execute-transform-with-ordering!
  "Execute a transform, wrapping Python transforms with ORDER BY redefinition for deterministic results."
  [transform transform-type checkpoint-field run-opts]
  (if (= transform-type :python)
    (with-python-order-by! checkpoint-field
      (transforms.execute/execute! transform run-opts))
    (transforms.execute/execute! transform run-opts)))

(defn- native-query-with-table-tag
  "Create a native query with a `source_table` table tag."
  [sql table-id]
  (lib/with-template-tags
    (lib/native-query (mt/metadata-provider) sql)
    {"source_table" {:id           "source_table"
                     :name         "source_table"
                     :display-name "Source Table"
                     :type         :table
                     :table-id     table-id
                     :required     true}}))

(defn- make-incremental-source-query-with-table-tag
  "Create a native query with a table tag for testing subquery expansion."
  [checkpoint-config]
  (let [{:keys [field-name]} checkpoint-config
        table-id (mt/id :transforms_products)
        timestamp-sql (first (sql/format (sql.qp/current-datetime-honeysql-form driver/*driver*)))
        quoted (fn [field] (sql.u/quote-name driver/*driver* :field field))
        query (format "SELECT %s, %s, %s, %s, %s AS %s FROM {{source_table}} AS %s ORDER BY %s"
                      (quoted "name") (quoted "category") (quoted "price") (quoted "created_at")
                      timestamp-sql (quoted "load_timestamp") (quoted "source_table")
                      (quoted field-name))]
    (native-query-with-table-tag query table-id)))

(defn- make-incremental-mbql-query
  "Create an MBQL query for incremental transforms. "

  [checkpoint-config]
  (let [{:keys [field-name]} checkpoint-config
        mp    (mt/metadata-provider)
        query (-> (lib/query mp (lib.metadata/table mp (mt/id :transforms_products)))
                  (lib/expression "load_timestamp" (lib/now)))
        col   #(lib.metadata/field mp (mt/id :transforms_products %))]
    (-> query
        (lib/with-fields [(col :name) (col :category) (col :price) (col :created_at)
                          (lib/expression-ref query "load_timestamp")])
        (lib/order-by (col (keyword field-name))))))

(def incremental-python-body
  (str "import pandas as pd\n"
       "from datetime import datetime\n"
       "\n"
       "def transform(transforms_products):\n"
       "    transforms_products['load_timestamp'] = datetime.now()\n"
       "    return transforms_products"))

(defn- make-incremental-transform-payload
  "Create a transform payload for incremental transform testing.

  transform-type can be :native, :mbql, or :python
  checkpoint-config should be from checkpoint-configs"
  [transform-name target-table transform-type checkpoint-config]
  (let [{:keys [field-name]} checkpoint-config
        checkpoint-filter-field (fn [] (t2/select-one-pk :model/Field :name field-name :table_id (mt/id :transforms_products)))]
    {:name transform-name
     :source_database_id (mt/id)
     :source (case transform-type
               ;; Native queries now use table tags with checkpoint-filter-field-id
               :native {:type :query
                        :query (make-incremental-source-query-with-table-tag checkpoint-config)
                        :source-incremental-strategy {:type "checkpoint"
                                                      :checkpoint-filter-field-id (checkpoint-filter-field)}}
               :mbql {:type :query
                      :query (make-incremental-mbql-query checkpoint-config)
                      :source-incremental-strategy {:type "checkpoint"
                                                    :checkpoint-filter-field-id (checkpoint-filter-field)}}
               :python {:type :python
                        :source-tables [(transforms.tu/source-table-entry "transforms_products" (mt/id :transforms_products))]
                        :body incremental-python-body
                        :source-incremental-strategy {:type "checkpoint"
                                                      :checkpoint-filter-field-id (checkpoint-filter-field)}})
     :target (merge target-table {:type                        "table-incremental"
                                  :target-incremental-strategy {:type "append"}})}))

(defn- get-table-row-count
  "Get the row count of a table by name."
  [{table-name :name}]
  (let [table          (t2/select-one :model/Table :name table-name)
        mp             (mt/metadata-provider)
        table-metadata (lib.metadata/table mp (:id table))
        count-query    (lib/aggregate (lib/query mp table-metadata) (lib/count))
        result         (qp/process-query count-query)]
    (some-> result :data :rows first first bigint)))

(defn- get-distinct-timestamp-count
  "Get the count of distinct load_timestamp values in a table."
  [{table-name :name, :keys [schema database]}]
  (let [native-query (lib/native-query (lib-be/application-database-metadata-provider database)
                                       (format "SELECT COUNT(DISTINCT %s) FROM %s"
                                               (sql.u/quote-name driver/*driver* :field "load_timestamp")
                                               (sql.u/quote-name driver/*driver* :table schema table-name)))
        result       (qp/process-query native-query)]
    (some-> result :data :rows first first bigint)))

(defn- get-checkpoint-value [transform-id]
  (let [transform (t2/select-one :model/Transform :id transform-id)
        {:keys [last_checkpoint_value]} transform]
    (when last_checkpoint_value
      (let [source-incremental-strategy (get-in transform [:source :source-incremental-strategy])
            field-id (:checkpoint-filter-field-id source-incremental-strategy)
            field (t2/select-one :model/Field :id field-id)]
        (#'transforms-base.u/parse-checkpoint-value (:base_type field) last_checkpoint_value)))))

(defn- compare-checkpoint-values
  "Compare two checkpoint values with type-appropriate logic. "
  [checkpoint-type expected actual]
  (case checkpoint-type
    :integer (= (bigint expected) (bigint actual))
    :float (and (number? actual)
                (< (Math/abs (double (- expected actual))) 0.01))
    :temporal (= (t/local-date-time expected) (t/local-date-time actual))))

(defn- insert-test-products!
  "Insert new products into the transforms_products table."
  [products]
  (let [[schema source-table-name] (t2/select-one-fn (juxt :schema :name) :model/Table :id (mt/id :transforms_products))
        spec      (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
        table-sql (sql.u/quote-name driver/*driver* :table schema source-table-name)
        field-sql #(sql.u/quote-name driver/*driver* :field %)]
    (if (#{:clickhouse :snowflake} driver/*driver*)
      ;; ClickHouse has no auto-increment: a plain INSERT leaves `id` at the column default (0), which
      ;; falls below any existing integer checkpoint. Snowflake has AUTOINCREMENT, but the sequence does
      ;; not advance when rows are inserted with explicit ids (as the dataset loader does), so a plain
      ;; INSERT gets `id` 1, again below the checkpoint. Assign explicit ids continuing from the current max.
      (driver/execute-raw-queries!
       driver/*driver* spec
       (vec (for [{:keys [name category price created-at]} products]
              [(format "INSERT INTO %s (%s) SELECT max(%s) + 1, '%s', '%s', %s, '%s' FROM %s"
                       table-sql
                       (str/join "," (map field-sql ["id" "name" "category" "price" "created_at"]))
                       (field-sql "id")
                       name category price created-at
                       table-sql)])))
      (let [values-list (str/join ", "
                                  (map (fn [{:keys [name category price created-at]}]
                                         (format "('%s', '%s', %s, '%s')" name category price created-at))
                                       products))
            insert-sql (format "INSERT INTO %s (%s) VALUES %s"
                               table-sql
                               (str/join "," (map field-sql ["name" "category" "price" "created_at"]))
                               values-list)]
        (driver/execute-raw-queries! driver/*driver* spec [[insert-sql]])))))

(defn- delete-test-products!
  [products]
  (let [[schema source-table-name] (t2/select-one-fn (juxt :schema :name) :model/Table :id (mt/id :transforms_products))
        spec (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
        delete-sql (format "DELETE FROM %s WHERE %s IN (%s)"
                           (sql.u/quote-name driver/*driver* :table schema source-table-name)
                           (sql.u/quote-name driver/*driver* :field "name")
                           (str/join ", " (map (constantly "?") products)))]
    (driver/execute-raw-queries! driver/*driver* spec [[delete-sql (mapv :name products)]])))

(defmacro with-insert-test-products! [products & body]
  `(let [products# ~products]
     (try
       (insert-test-products! products#)
       ~@body
       (finally
         (delete-test-products! products#)))))

(set! *warn-on-reflection* true)

(defn- test-drivers []
  (mt/normal-drivers-with-feature :transforms/table))

(defn- target-table-gen [prefix]
  {:type     :table
   :name     prefix
   :schema   (t2/select-one-fn :schema :model/Table :id (mt/id :transforms_products))
   :database (mt/id)})

(deftest create-incremental-transform-test
  (testing "Creating an incremental transform with checkpoint strategy"
    (doseq [checkpoint-type [:integer :float]
            :let [transform-type :native]]
      (testing (format "with %s checkpoint on %s transform" (name checkpoint-type) (name transform-type))
        (mt/test-drivers (test-drivers)
          (mt/with-premium-features #{:transforms-basic :hosting}
            (mt/dataset transforms-test
              (with-transform-cleanup! [target-table (target-table-gen "incremental_test")]
                (let [checkpoint-config (get checkpoint-configs checkpoint-type)
                      {:keys [field-name]} checkpoint-config
                      expected-field-id (t2/select-one-pk :model/Field :name field-name :table_id (mt/id :transforms_products))
                      transform-payload (make-incremental-transform-payload "Test Incremental Transform" target-table :native checkpoint-config)]
                  (testing "Transform is created successfully"
                    (mt/with-temp [:model/Transform transform transform-payload]
                      (is (some? (:id transform)))
                      (is (= "Test Incremental Transform" (:name transform)))
                      (is (= "table-incremental" (-> transform :target :type)))
                      (is (= "checkpoint" (-> transform :source :source-incremental-strategy :type)))
                      (is (= expected-field-id (-> transform :source :source-incremental-strategy :checkpoint-filter-field-id)))
                      (testing "No checkpoint exists initially"
                        (is (nil? (get-checkpoint-value (:id transform)))))
                      (testing "Can retrieve transform via API"
                        (let [retrieved (mt/user-http-request :crowberto :get 200 (format "transform/%d" (:id transform)))]
                          (is (= (:id transform) (:id retrieved)))
                          (is (= "Test Incremental Transform" (:name retrieved)))))
                      (testing "Transform appears in list endpoint"
                        (let [transforms (mt/user-http-request :crowberto :get 200 "transform")
                              our-transform (first (filter #(= (:id transform) (:id %)) transforms))]
                          (is (some? our-transform))
                          (is (= "Test Incremental Transform" (:name our-transform))))))))))))))))

(deftest run-incremental-transform-twice-test
  (testing "Running an incremental transform twice processes only new data on second run"
    (doseq [checkpoint-type [:integer :float :temporal]
            transform-type [:native :mbql :python]
            :when (valid-checkpoint-transform-combo? checkpoint-type transform-type)]
      (testing (format "with %s checkpoint on %s transform" (name checkpoint-type) (name transform-type))
        (mt/test-drivers (test-drivers)
          (mt/with-premium-features #{:transforms-basic :transforms-python}
            (mt/dataset transforms-test
              (with-transform-cleanup! [target-table (target-table-gen "incremental_twice")]
                (let [checkpoint-config (get checkpoint-configs checkpoint-type)
                      {:keys [expected-initial-checkpoint expected-second-checkpoint]} checkpoint-config
                      transform-payload (make-incremental-transform-payload "Incremental Transform" target-table transform-type checkpoint-config)]
                  (mt/with-temp [:model/Transform transform transform-payload]
                    (testing "First run processes all data"
                      (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                      (transforms.tu/wait-for-table (:name target-table) 10000)
                      (let [row-count (get-table-row-count target-table)
                            distinct-timestamps (get-distinct-timestamp-count target-table)]
                        (is (= 16 row-count) "First run should process all 16 products")
                        (is (= 1 distinct-timestamps) "All rows should have the same timestamp from first run")
                        (testing "Checkpoint is created after first run"
                          (let [checkpoint (get-checkpoint-value (:id transform))]
                            (is (compare-checkpoint-values checkpoint-type expected-initial-checkpoint checkpoint)
                                (format "Checkpoint should be MAX(%s) from all 16 rows" (:field-name checkpoint-config)))))))
                    (testing "Second run with no new data adds nothing"
                      (let [transform (t2/select-one :model/Transform :id (:id transform))]
                        (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                        (let [row-count           (get-table-row-count target-table)
                              distinct-timestamps (get-distinct-timestamp-count target-table)]
                          (is (= 16 row-count) "Should still have 16 rows, no new data")
                          (is (= 1 distinct-timestamps) "Should still have 1 distinct timestamp"))))
                    (when (isa? driver/hierarchy driver/*driver* :sql-jdbc)
                      (testing "After inserting new data, incremental run appends only new rows"
                        (with-insert-test-products!
                          [{:name "Incremental Twice Product"
                            :category "Gadget"
                            :price 379.99
                            :created-at "2024-01-20T10:00:00"}]
                          (let [transform (t2/select-one :model/Transform :id (:id transform))]
                            (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                            (let [row-count           (get-table-row-count target-table)
                                  distinct-timestamps (get-distinct-timestamp-count target-table)
                                  checkpoint          (get-checkpoint-value (:id transform))]
                              (is (= 17 row-count) "Should append 1 new row (16 + 1 = 17)")
                              (is (= 2 distinct-timestamps) "Should have 2 distinct timestamps (one per incremental run)")
                              (if (= checkpoint-type :integer)
                                ;; Integer checkpoint uses auto-increment ID, just verify it advanced
                                (is (> checkpoint expected-initial-checkpoint)
                                    "Integer checkpoint should advance past initial value")
                                (is (compare-checkpoint-values checkpoint-type expected-second-checkpoint checkpoint)
                                    (format "Checkpoint should be MAX(%s) from all 17 rows" (:field-name checkpoint-config)))))))))))))))))))

(deftest run-after-canceled-append-appends-no-row-twice-test
  (testing "A run that is canceled or timed out after its rows were appended keeps its checkpoint"
    (doseq [ending [:cancel :timeout]]
      (testing (name ending)
        (mt/test-drivers (test-drivers)
          (mt/with-premium-features #{:transforms-basic}
            (mt/dataset transforms-test
              (with-transform-cleanup! [target-table (target-table-gen "canceled_append")]
                (let [checkpoint-config (get checkpoint-configs :integer)
                      field-name        (:field-name checkpoint-config)
                      run!              (fn [transform-id]
                                          (execute-transform-with-ordering!
                                           (t2/select-one :model/Transform :id transform-id)
                                           :mbql field-name {:run-method :manual}))]
                  (mt/with-temp [:model/Transform {transform-id :id}
                                 (make-incremental-transform-payload "Canceled Append" target-table :mbql
                                                                     checkpoint-config)]
                    (run! transform-id)
                    (transforms.tu/wait-for-table (:name target-table) 10000)
                    (is (= 16 (get-table-row-count target-table)))
                    (with-insert-test-products!
                      [{:name       "Canceled Append Product"
                        :category   "Gadget"
                        :price      379.99
                        :created-at "2024-01-20T10:00:00"}]
                      (let [checkpoint-before (get-checkpoint-value transform-id)
                            run-transform!    driver/run-transform!]
                        ;; the end arrives after the rows are written, before the run looks for it
                        (with-redefs [driver/run-transform!
                                      (fn [& args]
                                        ;; a driver can look up the method of its parent, so it must see the multimethod
                                        (u/prog1 (with-redefs [driver/run-transform! run-transform!]
                                                   (apply run-transform! args))
                                          (let [run (t2/select-one :model/TransformRun
                                                                   :transform_id transform-id :is_active true)]
                                            (case ending
                                              :cancel  (canceling/cancel-run! run (OffsetDateTime/now))
                                              :timeout (do (canceling/chan-signal-cancel! (:id run))
                                                           (transform-run/timeout-run! (:id run)))))))]
                          (is (thrown-with-msg? Exception #"cancelled after query execution"
                                                (run! transform-id))))
                        (is (= 17 (get-table-row-count target-table)) "the rows were written")
                        (is (< checkpoint-before (get-checkpoint-value transform-id))
                            "the checkpoint moved past the rows that were written")
                        (is (= (case ending :cancel :canceled :timeout :timeout)
                               (t2/select-one-fn :status :model/TransformRun
                                                 :transform_id transform-id {:order-by [[:id :desc]]}))
                            "the run ends as it was ended")
                        (run! transform-id)
                        (is (= 17 (get-table-row-count target-table))
                            "the next run does not append the rows again")))))))))))))

(deftest canceled-append-keeps-a-newer-checkpoint-test
  (testing "A run canceled after its append does not move back a checkpoint that a newer run saved meanwhile"
    (mt/test-drivers (test-drivers)
      (mt/with-premium-features #{:transforms-basic}
        (mt/dataset transforms-test
          (with-transform-cleanup! [target-table (target-table-gen "canceled_append_newer")]
            (let [checkpoint-config (get checkpoint-configs :integer)
                  field-name        (:field-name checkpoint-config)
                  run!              (fn [transform-id]
                                      (execute-transform-with-ordering!
                                       (t2/select-one :model/Transform :id transform-id)
                                       :mbql field-name {:run-method :manual}))]
              (mt/with-temp [:model/Transform {transform-id :id}
                             (make-incremental-transform-payload "Canceled Append Newer" target-table :mbql
                                                                 checkpoint-config)]
                (run! transform-id)
                (transforms.tu/wait-for-table (:name target-table) 10000)
                (with-insert-test-products!
                  [{:name       "Canceled Append Newer Product"
                    :category   "Gadget"
                    :price      379.99
                    :created-at "2024-01-20T10:00:00"}]
                  (let [run-transform! driver/run-transform!
                        newer          "1000000"]
                    (with-redefs [driver/run-transform!
                                  (fn [& args]
                                    (u/prog1 (with-redefs [driver/run-transform! run-transform!]
                                               (apply run-transform! args))
                                      (let [run (t2/select-one :model/TransformRun
                                                               :transform_id transform-id :is_active true)]
                                        (canceling/cancel-run! run (OffsetDateTime/now))
                                        ;; a newer run starts once this one is no longer active, and saves its
                                        ;; checkpoint before this one looks for the cancel
                                        (t2/update! :model/Transform :id transform-id {:last_checkpoint_value newer}))))]
                      (is (thrown-with-msg? Exception #"cancelled after query execution"
                                            (run! transform-id))))
                    (is (= newer (t2/select-one-fn :last_checkpoint_value :model/Transform :id transform-id)))))))))))))

(deftest canceled-run-that-wrote-no-row-keeps-its-checkpoint-test
  (testing "A run that is canceled while its write fails does not move its checkpoint"
    (mt/test-drivers (test-drivers)
      (mt/with-premium-features #{:transforms-basic}
        (mt/dataset transforms-test
          (with-transform-cleanup! [target-table (target-table-gen "canceled_no_write")]
            (let [checkpoint-config (get checkpoint-configs :integer)
                  field-name        (:field-name checkpoint-config)
                  run!              (fn [transform-id]
                                      (execute-transform-with-ordering!
                                       (t2/select-one :model/Transform :id transform-id)
                                       :mbql field-name {:run-method :manual}))]
              (mt/with-temp [:model/Transform {transform-id :id}
                             (make-incremental-transform-payload "Canceled No Write" target-table :mbql
                                                                 checkpoint-config)]
                (run! transform-id)
                (transforms.tu/wait-for-table (:name target-table) 10000)
                (with-insert-test-products!
                  [{:name       "Canceled No Write Product"
                    :category   "Gadget"
                    :price      379.99
                    :created-at "2024-01-20T10:00:00"}]
                  (let [checkpoint-before (get-checkpoint-value transform-id)]
                    (with-redefs [driver/run-transform! (fn [& _]
                                                          (let [run (t2/select-one :model/TransformRun
                                                                                   :transform_id transform-id
                                                                                   :is_active true)]
                                                            (canceling/cancel-run! run (OffsetDateTime/now)))
                                                          (throw (ex-info "the write failed" {})))]
                      (is (thrown-with-msg? Exception #"the write failed" (run! transform-id))))
                    (is (= 16 (get-table-row-count target-table)))
                    (is (= checkpoint-before (get-checkpoint-value transform-id)))
                    (run! transform-id)
                    (is (= 17 (get-table-row-count target-table))
                        "the next run appends the rows that were not written")))))))))))

(deftest reset-checkpoint-endpoint-test
  (testing "POST /api/transform/:id/reset-checkpoint clears the checkpoint and forces a full reprocess"
    (mt/test-drivers (test-drivers)
      (mt/with-premium-features #{:transforms-basic :hosting}
        (mt/dataset transforms-test
          (with-transform-cleanup! [target-table (target-table-gen "reset_checkpoint")]
            (let [checkpoint-config (get checkpoint-configs :integer)
                  transform-payload (make-incremental-transform-payload "Reset Checkpoint Transform" target-table :mbql checkpoint-config)]
              (mt/with-temp [:model/Transform transform transform-payload]
                (testing "first run processes all 16 rows and sets a checkpoint"
                  (execute-transform-with-ordering! transform :mbql (:field-name checkpoint-config) {:run-method :manual})
                  (transforms.tu/wait-for-table (:name target-table) 10000)
                  (is (= 16 (get-table-row-count target-table)))
                  (is (some? (get-checkpoint-value (:id transform)))))
                (with-insert-test-products!
                  [{:name "Reset Checkpoint Extra" :category "Gadget" :price 379.99 :created-at "2024-01-20T10:00:00"}]
                  (testing "resetting the checkpoint clears the persisted value"
                    (is (nil? (mt/user-http-request :crowberto :post 204 (format "transform/%s/reset-checkpoint" (:id transform)))))
                    (is (nil? (get-checkpoint-value (:id transform)))))
                  (testing "the next run reprocesses the full source table, not just the tail"
                    (let [transform (t2/select-one :model/Transform :id (:id transform))]
                      (execute-transform-with-ordering! transform :mbql (:field-name checkpoint-config) {:run-method :manual})
                      (is (= 17 (get-table-row-count target-table))
                          "full reload replaces the target with all 17 source rows"))))))))))))

(deftest switch-incremental-to-non-incremental-test
  (testing "Switching an incremental transform to non-incremental overwrites data"
    (doseq [checkpoint-type [:integer :float :temporal]
            transform-type [:native :mbql :python]
            :when (valid-checkpoint-transform-combo? checkpoint-type transform-type)]
      (testing (format "with %s checkpoint on %s transform" (name checkpoint-type) (name transform-type))
        (mt/test-drivers (test-drivers)
          (mt/with-premium-features #{:transforms-basic :transforms-python :hosting}
            (mt/dataset transforms-test
              (with-transform-cleanup! [target-table (target-table-gen "switch_incr_to_non_incr")]
                (let [checkpoint-config (get checkpoint-configs checkpoint-type)
                      {:keys [expected-initial-checkpoint]} checkpoint-config
                      initial-payload (make-incremental-transform-payload "Switch Transform" target-table transform-type checkpoint-config)]
                  (mt/with-temp [:model/Transform transform initial-payload]
                    (let [get-transform #(t2/select-one :model/Transform :id (:id transform))]
                      (testing "Initial incremental run processes all data"
                        (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                        (transforms.tu/wait-for-table (:name target-table) 10000)
                        (let [row-count           (get-table-row-count target-table)
                              distinct-timestamps (get-distinct-timestamp-count target-table)
                              checkpoint          (get-checkpoint-value (:id transform))]
                          (is (= 16 row-count) "Initial run should process all 16 products")
                          (is (= 1 distinct-timestamps) "All rows should have the same timestamp from first run")
                          (is (compare-checkpoint-values checkpoint-type expected-initial-checkpoint checkpoint) "Checkpoint should be created")))
                      (testing "Second incremental run with no new data"
                        (execute-transform-with-ordering! (get-transform) transform-type (:field-name checkpoint-config) {:run-method :manual})
                        (let [row-count           (get-table-row-count target-table)
                              distinct-timestamps (get-distinct-timestamp-count target-table)]
                          (is (= 16 row-count) "Should still have 16 rows, no new data")
                          (is (= 1 distinct-timestamps) "Should still have 1 distinct timestamp")))
                      (testing "Switch to non-incremental via PUT API"
                        (let [non-incremental-payload (-> initial-payload
                                                          (update :source dissoc :source-incremental-strategy)
                                                          (update :target dissoc :target-incremental-strategy)
                                                          (update :target assoc :type "table"))
                              updated                 (mt/user-http-request :crowberto :put 200 (format "transform/%d" (:id transform))
                                                                            non-incremental-payload)]
                          (is (= "table" (-> updated :target :type)))
                          (is (nil? (-> updated :source :source-incremental-strategy)))))
                      (testing "Non-incremental run overwrites all data"
                        (let [transform (t2/select-one :model/Transform :id (:id transform))]
                          (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                          (let [row-count           (get-table-row-count target-table)
                                distinct-timestamps (get-distinct-timestamp-count target-table)]
                            (is (= 16 row-count) "Should overwrite to 16 rows")
                            (is (= 1 distinct-timestamps) "All rows should have same timestamp after non-incremental overwrite"))
                          (testing "Running again still overwrites"
                            (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                            (let [row-count           (get-table-row-count target-table)
                                  distinct-timestamps (get-distinct-timestamp-count target-table)]
                              (is (= 16 row-count) "Should still have 16 rows after another run")
                              (is (= 1 distinct-timestamps) "Should still have 1 distinct timestamp"))))))))))))))))

(deftest switch-non-incremental-to-incremental-test
  (testing "Switching a non-incremental transform to incremental computes checkpoint from existing data"
    (doseq [checkpoint-type [:integer :float :temporal]
            transform-type [:native :mbql :python]
            :when (valid-checkpoint-transform-combo? checkpoint-type transform-type)]
      (testing (format "with %s checkpoint on %s transform" (name checkpoint-type) (name transform-type))
        (mt/test-drivers (test-drivers)
          (mt/with-premium-features #{:transforms-basic :transforms-python :hosting}
            (mt/dataset transforms-test
              (with-transform-cleanup! [target-table (target-table-gen "switch_non_incr_to_incr")]
                (let [checkpoint-config (get checkpoint-configs checkpoint-type)
                      {:keys [expected-initial-checkpoint]} checkpoint-config
                      incremental-payload (make-incremental-transform-payload "Switch Transform" target-table transform-type checkpoint-config)
                      initial-payload (-> incremental-payload
                                          (update :source dissoc :source-incremental-strategy)
                                          (update :target dissoc :target-incremental-strategy)
                                          (update :target assoc :type "table"))]
                  (mt/with-temp [:model/Transform transform initial-payload]
                    (testing "Initial non-incremental run creates table"
                      (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                      (transforms.tu/wait-for-table (:name target-table) 10000)
                      (let [row-count (get-table-row-count target-table)
                            distinct-timestamps (get-distinct-timestamp-count target-table)]
                        (is (= 16 row-count) "Initial run should process all 16 products")
                        (is (= 1 distinct-timestamps) "All rows should have same timestamp from non-incremental run")
                        (testing "No checkpoint exists"
                          (let [checkpoint (get-checkpoint-value (:id transform))]
                            (is (nil? checkpoint) "No checkpoint for non-incremental transform")))))
                    (testing "Switch to incremental via PUT API"
                      (let [updated (mt/user-http-request :crowberto :put 200 (format "transform/%d" (:id transform))
                                                          incremental-payload)]
                        (is (= "table-incremental" (-> updated :target :type)))
                        (is (= "checkpoint" (-> updated :source :source-incremental-strategy :type)))))
                    (testing "First incremental run after switch recreates table with checkpoint"
                      (let [transform (t2/select-one :model/Transform :id (:id transform))]
                        (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                        (let [row-count           (get-table-row-count target-table)
                              distinct-timestamps (get-distinct-timestamp-count target-table)
                              checkpoint          (get-checkpoint-value (:id transform))]
                          (is (= 16 row-count) "Should have all 16 rows")
                          (is (= 1 distinct-timestamps) "Should have 1 distinct timestamp")
                          (is (compare-checkpoint-values checkpoint-type expected-initial-checkpoint checkpoint) "Checkpoint should be computed from existing data"))))
                    (testing "Second incremental run with no new data"
                      (let [transform (t2/select-one :model/Transform :id (:id transform))]
                        (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                        (let [row-count           (get-table-row-count target-table)
                              distinct-timestamps (get-distinct-timestamp-count target-table)]
                          (is (= 16 row-count) "Should still have 16 rows, no new data")
                          (is (= 1 distinct-timestamps) "Should still have 1 distinct timestamp"))))
                    (when (isa? driver/hierarchy driver/*driver* :sql-jdbc) ; insert/delete test products only works for jdbc drivers at the moment
                      (testing "Add new data and run incrementally"
                        (with-insert-test-products!
                          [{:name "After Switch Product"
                            :category "Gadget"
                            :price 379.99
                            :created-at "2024-01-20T10:00:00"}]
                          (let [transform (t2/select-one :model/Transform :id (:id transform))]
                            (execute-transform-with-ordering! transform transform-type (:field-name checkpoint-config) {:run-method :manual})
                            (let [row-count (get-table-row-count target-table)
                                  checkpoint (get-checkpoint-value (:id transform))]
                              (is (= 17 row-count) "Should append 1 new row (16 + 1 = 17)")
                              ;; For integer checkpoints, we can verify exact value >= 17
                              ;; For float/temporal, just verify checkpoint exists
                              (is (some? checkpoint) "Checkpoint should be updated"))))))))))))))))

(deftest unsupported-checkpoint-column-type-test
  (testing "Transform fails at runtime with unsupported checkpoint column type"
    (mt/test-drivers #{:postgres}
      (mt/with-premium-features #{:transforms-basic :hosting}
        (mt/dataset transforms-test
          (with-transform-cleanup! [target-table "unsupported_type_test"]
            (let [name-field-id (mt/id :transforms_products :name)
                  table-id (mt/id :transforms_products)
                  schema (t2/select-one-fn :schema :model/Table :id table-id)
                  transform-payload {:name "Invalid Checkpoint Type Transform"
                                     :source {:type :query
                                              :query (native-query-with-table-tag "SELECT * FROM {{source_table}} AS s" table-id)
                                              :source-incremental-strategy {:type "checkpoint"
                                                                            :checkpoint-filter-field-id name-field-id}}
                                     :target {:type "table-incremental"
                                              :schema schema
                                              :name target-table
                                              :database (mt/id)
                                              :target-incremental-strategy {:type "append"}}}]
              (testing "API validation rejects unsupported checkpoint column type"
                (let [response (mt/user-http-request :crowberto :post 400 "transform" transform-payload)]
                  (is (string? response))
                  (is (re-find #"unsupported type" response)))))))))))

(defn- pg-table-rows [db-spec table-name]
  (next.jdbc/execute! db-spec [(format "SELECT * FROM %s" table-name)] {:builder-fn jdbc.rs/as-unqualified-lower-maps}))

(deftest empty-table-test
  (mt/test-drivers #{:postgres}
    (mt/with-premium-features #{:transforms-basic}
      (mt/dataset transforms-test
        (with-transform-cleanup! [target-table "empty_table_target"]
          (let [db-id   (mt/id)
                db-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))
                table-id (mt/id :transforms_products)
                checkpoint-field-id (t2/select-one-pk :model/Field :name "id" :table_id table-id)
                ;; Query that returns no rows but has the checkpoint column
                source  {:type                        :query
                         :query                       (native-query-with-table-tag "SELECT * FROM {{source_table}} AS s WHERE 1 = 2" table-id)
                         :source-incremental-strategy {:type "checkpoint"
                                                       :checkpoint-filter-field-id checkpoint-field-id}}
                target  {:type                        "table-incremental"
                         :schema                      "public"
                         :name                        target-table
                         :database                    db-id
                         :target-incremental-strategy {:type "append"}}]
            (mt/with-temp [:model/Transform transform {:name "test transform" :source source, :target target}]
              (transforms.execute/execute! transform {:run-method :manual})
              (testing "still creates target table"
                (is (= 1 (count (next.jdbc/execute! db-spec ["SELECT true FROM information_schema.tables WHERE table_name = ?" target-table])))))
              (testing "sync has picked up table"
                (is (=? {:name target-table} (t2/select-one :model/Table :name target-table))))
              (testing "checkpoint is set from source table MAX even though query returned no rows"
                (let [transform (t2/select-one :model/Transform :id (:id transform))]
                  (is (some? (:last_checkpoint_value transform))
                      "Checkpoint is computed from source table, not query output"))))))))))

(deftest checkpoint-field-does-not-exist-test
  (testing "Transform with non-existent checkpoint-filter-field-id fails gracefully"
    (mt/test-drivers #{:postgres}
      (mt/with-premium-features #{:transforms-basic}
        (mt/dataset transforms-test
          (with-transform-cleanup! [target-table "missing_field_target"]
            (let [db-id   (mt/id)
                  table-id (mt/id :transforms_products)
                  invalid-field-id 999999
                  source  {:type                        :query
                           :query                       (native-query-with-table-tag "SELECT id FROM {{source_table}}" table-id)
                           :source-incremental-strategy {:type "checkpoint"
                                                         :checkpoint-filter-field-id invalid-field-id}}
                  target  {:type                        "table-incremental"
                           :schema                      "public"
                           :name                        target-table
                           :database                    db-id
                           :target-incremental-strategy {:type "append"}}]
              (mt/with-temp [:model/Transform transform {:name "test transform" :source source, :target target}]
                (testing "Transform execution fails with invalid checkpoint field ID"
                  (is (thrown-with-msg?
                       Exception
                       #"Checkpoint field does not exist"
                       (transforms.execute/execute! transform {:run-method :manual}))))))))))))

(deftest checkpoint-field-is-not-active-test
  (testing "Transform with inactive checkpoint field fails gracefully"
    (mt/test-drivers #{:postgres}
      (mt/with-premium-features #{:transforms-basic}
        (mt/dataset transforms-test
          (with-transform-cleanup! [target-table "inactive_field_target"]
            (let [db-id   (mt/id)
                  table-id (mt/id :transforms_products)
                  field-id (mt/id :transforms_products :id)
                  source  {:type                        :query
                           :query                       (native-query-with-table-tag "SELECT id FROM {{source_table}} as s" table-id)
                           :source-incremental-strategy {:type "checkpoint"
                                                         :checkpoint-filter-field-id field-id}}
                  target  {:type                        "table-incremental"
                           :schema                      "public"
                           :name                        target-table
                           :database                    db-id
                           :target-incremental-strategy {:type "append"}}]
              (mt/with-temp [:model/Transform transform {:name "test transform" :source source, :target target}]
                ;; Mark the field as inactive
                (t2/update! :model/Field :id field-id {:active false})
                (try
                  (testing "Transform execution fails with inactive checkpoint field"
                    (is (thrown-with-msg?
                         Exception
                         #"Checkpoint field does not exist or is not active"
                         (transforms.execute/execute! transform {:run-method :manual}))))
                  (finally
                    ;; Restore field to active state for other tests
                    (t2/update! :model/Field :id field-id {:active true})))))))))))

(deftest changing-query-keeps-checkpoint-test
  (mt/test-drivers #{:postgres}
    (mt/with-premium-features #{:transforms-basic}
      (mt/dataset transforms-test
        (with-transform-cleanup! [target-table "change_table_target"]
          (let [db-id   (mt/id)
                db-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))
                table-id (mt/id :transforms_products)
                checkpoint-field-id (t2/select-one-pk :model/Field :name "id" :table_id table-id)
                make-source (fn [query-sql]
                              {:type :query
                               :query (native-query-with-table-tag query-sql table-id)
                               :source-incremental-strategy {:type "checkpoint"
                                                             :checkpoint-filter-field-id checkpoint-field-id}})
                source  (make-source "SELECT id FROM {{source_table}} AS s")
                target  {:type                        "table-incremental"
                         :schema                      "public"
                         :name                        target-table
                         :database                    db-id
                         :target-incremental-strategy {:type "append"}}]
            (mt/with-temp [:model/Transform transform {:name "test transform" :source source, :target target}]
              (testing "initial run processes all rows"
                (transforms.execute/execute! transform {:run-method :manual})
                (is (= 16 (count (pg-table-rows db-spec target-table)))))
              (testing "second run with no new data"
                (transforms.execute/execute! transform {:run-method :manual})
                (is (= 16 (count (pg-table-rows db-spec target-table)))))
              (t2/update! :model/Transform
                          :id (:id transform)
                          {:source (make-source "SELECT id FROM {{source_table}} AS s ORDER BY id DESC")})
              (testing "run after query change with no new data keeps same row count"
                (transforms.execute/execute! (t2/select-one :model/Transform :id (:id transform)) {:run-method :manual})
                (is (= 16 (count (pg-table-rows db-spec target-table)))
                    "Checkpoint preserved across query change, no new rows added"))
              (testing "after inserting new data, incremental run appends"
                (with-insert-test-products!
                  [{:name "New Product" :category "Test" :price 99.99 :created-at "2024-01-21T10:00:00"}]
                  (let [transform (t2/select-one :model/Transform :id (:id transform))]
                    (transforms.execute/execute! transform {:run-method :manual})
                    (is (= 17 (count (pg-table-rows db-spec target-table)))
                        "Should append 1 new row after query change")))))))))))

(deftest native-query-with-table-tag-test
  (testing "Native query with table tag uses subquery expansion for incremental filtering"
    (doseq [checkpoint-type [:integer :float]]
      (testing (format "with %s checkpoint" (name checkpoint-type))
        (mt/test-drivers (test-drivers)
          (mt/with-premium-features #{:transforms-basic}
            (mt/dataset transforms-test
              (with-transform-cleanup! [target-table (target-table-gen "native_table_tag")]
                (let [checkpoint-config (get checkpoint-configs checkpoint-type)
                      {:keys [field-name expected-initial-checkpoint]} checkpoint-config
                      checkpoint-filter-field-id (t2/select-one-pk :model/Field :name field-name :table_id (mt/id :transforms_products))
                      transform-payload {:name "Native With Table Tag"
                                         :source {:type :query
                                                  :query (make-incremental-source-query-with-table-tag checkpoint-config)
                                                  :source-incremental-strategy {:type "checkpoint"
                                                                                :checkpoint-filter-field-id checkpoint-filter-field-id}}
                                         :target (merge target-table
                                                        {:type                        "table-incremental"
                                                         :target-incremental-strategy {:type "append"}})}]
                  (mt/with-temp [:model/Transform transform transform-payload]
                    (testing "First run processes all data"
                      (transforms.execute/execute! transform {:run-method :manual})
                      (transforms.tu/wait-for-table (:name target-table) 10000)
                      (let [row-count           (get-table-row-count target-table)
                            distinct-timestamps (get-distinct-timestamp-count target-table)
                            checkpoint          (get-checkpoint-value (:id transform))]
                        (is (= 16 row-count) "First run should process all 16 products")
                        (is (= 1 distinct-timestamps) "All rows should have the same timestamp from first run")
                        (is (compare-checkpoint-values checkpoint-type expected-initial-checkpoint checkpoint)
                            (format "Checkpoint should be MAX(%s) from all 16 rows" field-name))))
                    (testing "Second run without new data adds nothing"
                      (let [transform (t2/select-one :model/Transform :id (:id transform))]
                        (transforms.execute/execute! transform {:run-method :manual})
                        (let [row-count (get-table-row-count target-table)]
                          (is (= 16 row-count) "Should still have 16 rows, no new data"))))
                    (when (isa? driver/hierarchy driver/*driver* :sql-jdbc)
                      (testing "After inserting new data, incremental run appends only new rows"
                        (with-insert-test-products!
                          [{:name "New Table Tag Product"
                            :category "Electronics"
                            :price 299.99
                            :created-at "2024-01-21T10:00:00"}]
                          (let [transform (t2/select-one :model/Transform :id (:id transform))]
                            (transforms.execute/execute! transform {:run-method :manual})
                            (let [row-count  (get-table-row-count target-table)
                                  checkpoint (get-checkpoint-value (:id transform))]
                              (is (= 17 row-count) "Should append 1 new row (16 + 1 = 17)")
                              (is (some? checkpoint) "Checkpoint should be updated"))))))))))))))))

(defn- incremental-index-test-drivers
  "Index-supporting drivers that also run incremental transforms"
  []
  (into #{} (filter (index-util/index-test-drivers)) (test-drivers)))

(deftest ^:synchronized ^:mb/transforms-python-test declared-indexes-on-incremental-transform-test
  (testing "incremental: the first (full) run creates the target's declared indexes; an append run preserves them"
    ;; The first run has no watermark, so it's a full rebuild that creates the indexes. The append run keeps the
    ;; live table, so `apply-target-indexes!`'s full-rebuild gate skips it (a broken gate would re-create them).
    (mt/test-drivers (incremental-index-test-drivers)
      (mt/with-premium-features #{:transforms-basic :transforms-python}
        (mt/dataset transforms-test
          (let [{:keys [indexes expected physical-indexes]} (index-util/driver-cases driver/*driver*)
                checkpoint-config (:integer checkpoint-configs)
                checkpoint-field  (:field-name checkpoint-config)]
            (doseq [transform-type [:mbql :python]]
              (testing (str "transform-type " transform-type)
                (with-transform-cleanup! [{table-name :name :as target} (target-table-gen "incremental_index")]
                  (let [payload (make-incremental-transform-payload "Incremental Index Transform"
                                                                    target transform-type checkpoint-config)
                        schema  (:schema target)]
                    (mt/with-temp [:model/Transform transform payload]
                      (t2/insert! :model/TableIndex (for [index indexes]
                                                      {:transform_id (:id transform)
                                                       :index_name   (or (:name index) (name (:kind index)))
                                                       :structured   index}))
                      (testing "first (full) run creates the declared indexes"
                        (execute-transform-with-ordering! transform transform-type checkpoint-field
                                                          {:run-method :manual})
                        (transforms.tu/wait-for-table table-name 10000)
                        (is (= expected (physical-indexes (mt/db) schema table-name))))
                      (testing "append run preserves the indexes"
                        (with-insert-test-products! [{:name "Incremental Index Product" :category "Gadget"
                                                      :price 379.99 :created-at "2024-01-20T10:00:00"}]
                          (let [transform (t2/select-one :model/Transform :id (:id transform))]
                            (execute-transform-with-ordering! transform transform-type checkpoint-field
                                                              {:run-method :manual})
                            (is (= expected (physical-indexes (mt/db) schema table-name)))))))))))))))))

(deftest ^:synchronized index-added-mid-lifecycle-forces-rebuild-test
  (testing "an index request created after the watermark is set forces the next run to rebuild and apply it"
    ;; Nothing resets the watermark here: the pending TableIndex row alone must flip `full-incremental-run?`, so a
    ;; broken pending-changes gate would leave this run an append and the index would never reach the warehouse.
    (mt/test-drivers (incremental-index-test-drivers)
      (mt/with-premium-features #{:transforms-basic}
        (mt/dataset transforms-test
          (let [{:keys [expected physical-indexes indexes]} (index-util/driver-cases driver/*driver*)
                checkpoint-config (:integer checkpoint-configs)
                checkpoint-field  (:field-name checkpoint-config)]
            ;; name-set catalogs only; other drivers report shapes this test can't extend generically
            (when (set? expected)
              (with-transform-cleanup! [{table-name :name :as target} (target-table-gen "incremental_midrun_idx")]
                (mt/with-temp [:model/Transform transform (make-incremental-transform-payload
                                                           "Mid-lifecycle Index Transform"
                                                           target :mbql checkpoint-config)]
                  (testing "a first run establishes the watermark"
                    (execute-transform-with-ordering! transform :mbql checkpoint-field {:run-method :manual})
                    (transforms.tu/wait-for-table table-name 10000)
                    (is (some? (get-checkpoint-value (:id transform)))))
                  ;; the driver's own first index kind: a kind it doesn't advertise is dropped before any DDL runs.
                  (t2/insert! :model/TableIndex {:transform_id (:id transform)
                                                 :index_name   "mid_run_idx"
                                                 :structured   (assoc (first indexes) :name "mid_run_idx")})
                  (testing "the watermark survives the request untouched"
                    (is (some? (get-checkpoint-value (:id transform)))))
                  (testing "the next run rebuilds and the index lands in the warehouse"
                    (let [transform (t2/select-one :model/Transform :id (:id transform))]
                      (execute-transform-with-ordering! transform :mbql checkpoint-field {:run-method :manual})
                      (is (contains? (physical-indexes (mt/db) (:schema target) table-name) "mid_run_idx"))
                      (is (= :succeeded (t2/select-one-fn :status :model/TableIndex
                                                          :transform_id (:id transform)
                                                          :index_name "mid_run_idx")))))
                  (testing "once settled, the run after that appends again"
                    (let [transform (t2/select-one :model/Transform :id (:id transform))]
                      (is (not (transforms-base.u/full-incremental-run? transform))))))))))))))
