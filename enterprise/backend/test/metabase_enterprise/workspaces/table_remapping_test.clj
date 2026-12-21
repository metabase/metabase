(ns metabase-enterprise.workspaces.table-remapping-test
  "Tests for the public writer API in `metabase-enterprise.workspaces.table-remapping`.
   Exercises the round-trip between `add-mapping!`, `remap-table`, `remove-mapping!`,
   `all-mappings-for-db`, `clear-mappings-for-db!`, and `add-transform-target-mapping!`."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- clean-db-fixture!
  "Run `f` in a worktree of its own, so that tests don't leak mappings."
  [db-id f]
  (try (workspaces.tu/do-in-a-worktree f)
       (finally (sync-tables/sync-tables-and-database!
                 (driver.u/lib-database db-id)))))

(defn- with-provisioned-workspace-db!
  "Make `db-id` write to `output-schema`, so `db-workspace-namespace` returns
   it, run `f`, undo it on the way out.
   Enables `:workspaces` for the duration."
  [db-id output-schema f]
  (mt/with-premium-features #{:workspaces}
    (workspaces.tu/with-workspace-db! db-id output-schema f)))

(deftest remap-table-returns-nil-when-no-mapping-test
  (clean-db-fixture!
   (mt/id)
   (fn []
     (is (nil? (ws.table-remapping/remap-table (mt/id) {:schema "nope_schema" :name "nope_table"}))))))

(deftest add-then-remap-table-test
  (clean-db-fixture!
   (mt/id)
   (fn []
     (ws.table-remapping/add-mapping!
      (mt/id)
      {:schema "PUBLIC" :table "ORDERS"}
      {:schema "ws_schema" :table "orders_copy"})
     (is (= {:schema "ws_schema" :name "orders_copy"}
            (ws.table-remapping/remap-table (mt/id) {:schema "PUBLIC" :name "ORDERS"}))))))

(deftest all-mappings-for-db-test
  (clean-db-fixture!
   (mt/id)
   (fn []
     (ws.table-remapping/add-mapping!
      (mt/id) {:schema "PUBLIC" :table "ORDERS"}   {:schema "ws_schema" :table "orders_copy"})
     (ws.table-remapping/add-mapping!
      (mt/id) {:schema "PUBLIC" :table "PRODUCTS"} {:schema "ws_schema" :table "products_copy"})
     (is (= {{:schema "PUBLIC" :table "ORDERS"}   {:schema "ws_schema" :table "orders_copy"}
             {:schema "PUBLIC" :table "PRODUCTS"} {:schema "ws_schema" :table "products_copy"}}
            (ws.table-remapping/all-mappings-for-db (mt/id)))))))

(deftest remove-mapping!-test
  (clean-db-fixture!
   (mt/id)
   (fn []
     (ws.table-remapping/add-mapping!
      (mt/id) {:schema "PUBLIC" :table "ORDERS"} {:schema "ws_schema" :table "orders_copy"})
     (ws.table-remapping/remove-mapping! (mt/id) {:schema "PUBLIC" :table "ORDERS"})
     (is (nil? (ws.table-remapping/remap-table (mt/id) {:schema "PUBLIC" :name "ORDERS"}))))))

(deftest clear-mappings-for-db!-test
  (clean-db-fixture!
   (mt/id)
   (fn []
     (ws.table-remapping/add-mapping!
      (mt/id) {:schema "PUBLIC" :table "ORDERS"}   {:schema "ws_schema" :table "orders_copy"})
     (ws.table-remapping/add-mapping!
      (mt/id) {:schema "PUBLIC" :table "PRODUCTS"} {:schema "ws_schema" :table "products_copy"})
     (ws.table-remapping/clear-mappings-for-db! (mt/id))
     (is (= {} (ws.table-remapping/all-mappings-for-db (mt/id)))))))

(deftest add-mapping!-is-idempotent-test
  (testing "duplicate inserts no-op via app-db/update-or-insert! (no exception, no extra row)"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (ws.table-remapping/add-mapping!
        (mt/id) {:schema "PUBLIC" :table "ORDERS"} {:schema "ws_schema" :table "orders_copy"})
       (is (some? (ws.table-remapping/add-mapping!
                   (mt/id) {:schema "PUBLIC" :table "ORDERS"} {:schema "ws_schema" :table "orders_copy"}))
           "second identical insert resolves cleanly without throwing")
       (is (= {{:schema "PUBLIC" :table "ORDERS"} {:schema "ws_schema" :table "orders_copy"}}
              (ws.table-remapping/all-mappings-for-db (mt/id)))
           "only one row persists")))))

;; ------------------------------------------------- add-transform-target-mapping! -------------------------------------------------

(deftest add-transform-target-mapping!-writes-app-db-test
  (testing "add-transform-target-mapping! writes the app-db cache using the workspace's output schema as the to-schema and a collision-resistant to-table"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (with-provisioned-workspace-db!
         (mt/id) "ws_fresh"
         (fn []
           (ws.table-remapping/add-transform-target-mapping!
            (mt/id) {:schema "PUBLIC" :name "ORDERS" :type :table})
           (is (= {:schema "ws_fresh" :name "PUBLIC__ORDERS"}
                  (ws.table-remapping/remap-table (mt/id) {:schema "PUBLIC" :name "ORDERS"}))
               "to-side is rewritten to <from-schema>__<from-name> so cross-schema collisions are avoided")))))))

(deftest add-transform-target-mapping!-is-idempotent-test
  (testing "calling add-transform-target-mapping! twice leaves the app-db with a single row (no duplicate-key explosion)"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (with-provisioned-workspace-db!
         (mt/id) "ws_idem"
         (fn []
           (let [target {:schema "PUBLIC" :name "ORDERS" :type :table}]
             (ws.table-remapping/add-transform-target-mapping! (mt/id) target)
             (ws.table-remapping/add-transform-target-mapping! (mt/id) target)
             (is (= {{:schema "PUBLIC" :table "ORDERS"} {:schema "ws_idem" :table "PUBLIC__ORDERS"}}
                    (ws.table-remapping/all-mappings-for-db (mt/id)))))))))))

(deftest workspace-remap-schema+name-gives-the-copy-test
  (testing "the hook returns the copy when a TableRemapping exists"
    (let [db-id (mt/id)]
      (clean-db-fixture!
       db-id
       (fn []
         (is (nil? (ws.table-remapping/workspace-remap-schema+name db-id {:schema "PUBLIC" :name "ORDERS"}))
             "without a remapping, the hook returns nil")
         (ws.table-remapping/add-mapping! db-id
                                          {:schema "PUBLIC"     :table "ORDERS"}
                                          {:schema "mb_iso_ws"  :table "orders_copy"})
         (is (= {:schema "mb_iso_ws" :name "orders_copy"}
                (ws.table-remapping/workspace-remap-schema+name db-id {:schema "PUBLIC" :name "ORDERS"}))
             "with a remapping, the hook returns the copy"))))))

(deftest sync-describes-the-target-from-its-own-warehouse-table-test
  (mt/test-driver :h2
    (testing "a Table whose name a remapping sends to a copy is described from its own warehouse table"
      (let [warehouse "ws_sync_target_and_copy"
            details   {:db (str "mem:" warehouse ";DB_CLOSE_DELAY=-1")}]
        (jdbc/execute! {:classname "org.h2.Driver" :subprotocol "h2" :subname (:db details)}
                       ["DROP ALL OBJECTS;
                         CREATE TABLE TARGET (ID INT PRIMARY KEY, A VARCHAR);
                         CREATE SCHEMA COPIES;
                         CREATE TABLE COPIES.PUBLIC__TARGET (ID INT, A INT, B INT);"]
                       {:transaction? false})
        (mt/with-model-cleanup [:model/Database]
          (let [db-id   (t2/insert-returning-pk! :model/Database {:name warehouse :engine :h2 :details details})
                columns (fn []
                          (into {}
                                (map (fn [{:keys [id schema name]}]
                                       [[schema name] (t2/select-fn->fn :name :base_type :model/Field
                                                                        :table_id id :active true)]))
                                (t2/select :model/Table :db_id db-id :active true)))
                synced  {["PUBLIC" "TARGET"]         {"ID" :type/Integer "A" :type/Text}
                         ["COPIES" "PUBLIC__TARGET"] {"ID" :type/Integer "A" :type/Integer "B" :type/Integer}}]
            (try
              (ws.table-remapping/add-mapping! db-id
                                               {:schema "PUBLIC" :table "TARGET"}
                                               {:schema "COPIES" :table "PUBLIC__TARGET"})
              (testing "in a sync of the Database, which lists the copy as a table of its own"
                (sync-metadata/sync-db-metadata! db-id)
                (is (= synced (columns))))
              (testing "in a sync of the one Table"
                (sync-metadata/sync-table-metadata! (t2/select-one :model/Table :db_id db-id :name "TARGET"))
                (is (= synced (columns))))
              (finally
                (ws.table-remapping/clear-mappings-for-db! db-id)))))))))

(deftest add-transform-target-mapping!-requires-workspaced-db-test
  (testing "throws with a clear error when db is not workspaced (db-workspace-namespace returns nil)"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (let [ex (try
                  (ws.table-remapping/add-transform-target-mapping!
                   (mt/id) {:schema "PUBLIC" :name "ORDERS" :type :table})
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
         (is (some? ex) "add-transform-target-mapping! must throw when the db is not workspaced")
         (is (re-find #"not workspaced" (ex-message ex)))
         (is (= (mt/id) (:db-id (ex-data ex)))))
       (testing "no app-db row was written"
         (is (nil? (ws.table-remapping/remap-table (mt/id) {:schema "PUBLIC" :name "ORDERS"}))))))))

;;; ------------------------------------------------- remapped-table-name -------------------------------------------------
;;;
;;; Unit tests for the rename helper. Two source tables sharing a `:table` slot under different
;;; `:schema` slots must produce distinct `:table` slots after the rewrite, even when the driver's
;;; identifier limit forces truncation.

(deftest ^:parallel remapped-table-name-short-passthrough-test
  (testing "inputs under the driver's limit pass through as schema__table"
    (is (= {:schema "public" :table "public__orders"}
           (ws.table-remapping/remapped-table-name
            :postgres {:schema "public" :table "orders"})))))

(deftest ^:parallel remapped-table-name-determinism-test
  (testing "same input -> same output"
    (let [in {:schema "schema_a" :table "orders"}]
      (is (= (ws.table-remapping/remapped-table-name :postgres in)
             (ws.table-remapping/remapped-table-name :postgres in))))))

(deftest ^:parallel remapped-table-name-distinct-schemas-test
  (testing "two source tables with same :table under different :schema produce distinct :table slots"
    (let [a (ws.table-remapping/remapped-table-name :postgres {:schema "schemaA" :table "orders"})
          b (ws.table-remapping/remapped-table-name :postgres {:schema "schemaB" :table "orders"})]
      (is (= "schemaA__orders" (:table a)))
      (is (= "schemaB__orders" (:table b)))
      (is (not= (:table a) (:table b))))))

(deftest ^:parallel remapped-table-name-honors-driver-limit-test
  (testing "Postgres (63) hashes long names; H2 (256) leaves them readable"
    (let [long-schema (apply str (repeat 40 "a"))
          long-table  (apply str (repeat 40 "b"))
          in          {:schema long-schema :table long-table}
          pg          (ws.table-remapping/remapped-table-name :postgres in)
          h2          (ws.table-remapping/remapped-table-name :h2 in)]
      (is (<= (count (:table pg)) 63))
      (is (re-find #"_[0-9a-z]{8}$" (:table pg))
          "Postgres output ends in an 8-char base36 disambiguating suffix")
      (is (= (str long-schema "__" long-table) (:table h2))
          "H2's 256-char headroom leaves the readable concatenation alone"))))

(deftest ^:parallel remapped-table-name-collision-resistance-under-truncation-test
  (testing "different long inputs that share a prefix produce distinct outputs after truncation"
    (let [base (apply str (repeat 60 "x"))
          a    (ws.table-remapping/remapped-table-name :postgres {:schema (str base "_a") :table "tbl"})
          b    (ws.table-remapping/remapped-table-name :postgres {:schema (str base "_b") :table "tbl"})]
      (is (<= (count (:table a)) 63))
      (is (<= (count (:table b)) 63))
      (is (not= (:table a) (:table b))
          "the hash suffix discriminates inputs that would collide after naive truncation"))))

(deftest ^:parallel remapped-table-name-truncation-shape-test
  (testing "with max-len = 20"
    ;; Layout, position by position:
    ;;
    ;; positions:    1  2  3  4  5  6  7  8  9 10 11 12 13 14 15 16 17 18 19 20
    ;;
    ;; verbatim:     s  c  h  e  m  a  A  _  _  t  a  b  l  e  _  f  i  t  s            (19, verbatim)
    ;; at limit:     s  c  h  e  m  a  A  _  _  t  a  b  l  e  _  f  i  t  s  !         (20, verbatim)
    ;; over limit:   s  c  h  e  m  a  A  _  _  t  a  _  <-------- 8-char hash -------->
    ;;               [-- first (max-len - 9) chars of raw -][- _ + 8 base36 chars (9 total) -]
    ;;
    ;; When raw exceeds max-len, the function preserves the first (max-len - 9) chars of raw
    ;; and appends an underscore + 8-char base36 hash of the FULL pre-truncation raw. So two
    ;; inputs sharing those first chars still get distinct outputs via the hash.
    (testing "verbatim cases (raw <= max-len)"
      (doseq [[case-name {:keys [table-spec expected-output]}]
              {"raw is 18 chars, under limit"
               {:table-spec      {:schema "schemaA" :table "table_fits"}
                :expected-output "schemaA__table_fits"}

               "raw is 20 chars, exactly at limit"
               {:table-spec      {:schema "schemaA" :table "table_fits!"}
                :expected-output "schemaA__table_fits!"}}]
        (testing case-name
          (let [out (:table (ws.table-remapping/remapped-table-name-with-limit table-spec 20))]
            (is (= expected-output out))
            (is (>= 20 (count out)) "output is at or under the limit")))))
    (testing "overflow cases (raw > max-len): output is <first 11 chars of raw>_<8-char base36 hash of full raw>"
      ;; The hash is deterministic, so we pin the entire 20-char output literally.
      ;; All three raws share the prefix "schemaA__ta" -- the hash discriminates them.
      (doseq [[case-name {:keys [table-spec expected-output]}]
              {"raw is 21 chars: 1 over the limit"
               {:table-spec      {:schema "schemaA" :table "table_no_fit"}
                :expected-output "schemaA__ta_lnvvf3pc"}

               "raw is 27 chars: shares the first 11 chars with the 21-char case above"
               {:table-spec      {:schema "schemaA" :table "table_alpha_long"}
                :expected-output "schemaA__ta_s6fpa2r3"}

               "raw is 28 chars: also shares the first 11 chars"
               {:table-spec      {:schema "schemaA" :table "table_beta_longer"}
                :expected-output "schemaA__ta_rmulb7o0"}}]
        (testing case-name
          (let [out (:table (ws.table-remapping/remapped-table-name-with-limit table-spec 20))]
            (is (= expected-output out))
            (is (= 20 (count out)) "output is exactly the limit")))))))

(deftest ^:parallel remapped-table-name-byte-aware-truncation-test
  (testing "limit is enforced in UTF-8 bytes, not Java chars, and truncation never splits a multi-byte codepoint"
    ;; Each Japanese char is 1 Java char and 3 UTF-8 bytes. With six of them in the schema,
    ;; raw = "ああああああ__orders" -> 14 chars but 26 bytes. With max-bytes = 20:
    ;;   - char-based logic would see 14 <= 20 and skip truncation (BUG: 26 bytes overflows Postgres)
    ;;   - byte-aware logic truncates because string-byte-count returns 26
    ;;
    ;; Truncation is codepoint-safe: head-room = 20 - 9 = 11 bytes; we fit only 3 full
    ;; Japanese chars (9 bytes) plus the 9-byte ASCII suffix = 18 bytes total, which is
    ;; at-or-under the limit without ever splitting a 3-byte codepoint into 1.5.
    (let [out (:table (ws.table-remapping/remapped-table-name-with-limit
                       {:schema "ああああああ" :table "orders"}
                       20))]
      (is (= "あああ_pgiv8lx2" out))
      (is (= 12 (count out)) "12 java chars: 3 Japanese + underscore + 8 ASCII hash chars")
      (is (= 18 (u/string-byte-count out))
          "18 UTF-8 bytes: 9 from the 3 Japanese + 9 from the ASCII suffix; <=20 bytes")
      (is (>= 20 (u/string-byte-count out)) "output respects the byte limit"))))

(deftest ^:parallel remapped-table-name-postgres-real-limit-test
  (testing "with the real :postgres limit of 63: a long schema__table concatenation truncates to 54 chars + '_' + 8-char hash"
    ;; raw = "marketing_analytics_warehouse_production__monthly_customer_lifetime_value_summary" (81 chars)
    ;; head-len = 63 - 9 = 54, head = first 54 chars of raw.
    (let [out (:table (ws.table-remapping/remapped-table-name
                       :postgres
                       {:schema "marketing_analytics_warehouse_production"
                        :table "monthly_customer_lifetime_value_summary"}))]
      (is (= "marketing_analytics_warehouse_production__monthly_cust_x5niligw" out))
      (is (= 63 (count out)) "output is exactly the Postgres identifier limit"))))

(deftest ^:parallel remapped-table-name-empty-schema-test
  (testing "a table without a schema gets the empty prefix"
    (is (= "__orders"
           (:table (ws.table-remapping/remapped-table-name
                    :postgres {:schema "" :table "orders"}))))))

;;; ------------------------------------------------- cross-schema collision ------------------------------------------------

(deftest add-transform-target-mapping!-cross-schema-collision-test
  (testing "two source tables sharing :name across different :schema land at distinct warehouse identifiers"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (with-provisioned-workspace-db!
         (mt/id) "ws_collide"
         (fn []
           (let [a-spec (ws.table-remapping/add-transform-target-mapping!
                         (mt/id) {:schema "schemaA" :name "ORDERS" :type :table})
                 b-spec (ws.table-remapping/add-transform-target-mapping!
                         (mt/id) {:schema "schemaB" :name "ORDERS" :type :table})]
             (testing "the two writers return distinct to-side specs"
               (is (= "schemaA__ORDERS" (:name a-spec)))
               (is (= "schemaB__ORDERS" (:name b-spec))))
             (testing "both rows are present and resolve to distinct warehouse names"
               (is (= {:schema "ws_collide" :name "schemaA__ORDERS"}
                      (ws.table-remapping/remap-table (mt/id) {:schema "schemaA" :name "ORDERS"}))
                   "schemaA.ORDERS resolves to a unique warehouse identifier")
               (is (= {:schema "ws_collide" :name "schemaB__ORDERS"}
                      (ws.table-remapping/remap-table (mt/id) {:schema "schemaB" :name "ORDERS"}))
                   "schemaB.ORDERS resolves to a different warehouse identifier")))))))))

;;; --------------------------- Pre-sync ordering: to-side has no :model/Table yet -------------------------------
;;;
;;; A `TableRemapping` row can be inserted before sync has run on the workspace's destination schema, so the
;;; `(to_schema, to_table_name)` pair has no corresponding `:model/Table` row in the app DB yet. Every code path
;;; that consumes the remapping must operate on the schema/table strings alone — none should require a hydrated
;;; `:model/Table` for the to-side. These tests pin that contract so a future change that adds `:model/Table`
;;; lookup on the to-side surfaces immediately.

(deftest remap-table-works-without-to-side-model-table-test
  (testing "remap-table returns the [to-schema to-table-name] pair even when no :model/Table exists for it"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (let [to-schema "ws_unsynced"
             to-table  "orders_workspace_copy"]
         (testing "precondition: no :model/Table row exists for the to-side"
           (is (nil? (t2/select-one :model/Table :db_id (mt/id) :schema to-schema :name to-table))))
         (ws.table-remapping/add-mapping! (mt/id)
                                          {:schema "PUBLIC"   :table "ORDERS"}
                                          {:schema to-schema  :table to-table})
         (is (= {:schema to-schema :name to-table}
                (ws.table-remapping/remap-table (mt/id) {:schema "PUBLIC" :name "ORDERS"}))
             "remap-table operates on strings only — no :model/Table lookup on the to-side"))))))

(deftest workspace-remap-schema+name-works-without-to-side-model-table-test
  (testing "the hook returns [to-schema to-table-name] even when no :model/Table exists for it"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (let [to-schema "ws_unsynced"
             to-table  "orders_workspace_copy"]
         (is (nil? (t2/select-one :model/Table :db_id (mt/id) :schema to-schema :name to-table))
             "precondition: no :model/Table row exists for the to-side")
         (ws.table-remapping/add-mapping! (mt/id)
                                          {:schema "PUBLIC"   :table "ORDERS"}
                                          {:schema to-schema  :table to-table})
         (is (= {:schema to-schema :name to-table}
                (ws.table-remapping/workspace-remap-schema+name (mt/id) {:schema "PUBLIC" :name "ORDERS"}))
             "the hook returns the remap pair regardless of to-side sync state"))))))

(deftest all-mappings-for-db-works-without-to-side-model-tables-test
  (testing "all-mappings-for-db returns rows whose to-side has no :model/Table yet"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (ws.table-remapping/add-mapping! (mt/id) {:schema "PUBLIC" :table "ORDERS"}   {:schema "ws_unsynced" :table "orders_copy"})
       (ws.table-remapping/add-mapping! (mt/id) {:schema "PUBLIC" :table "PEOPLE"}   {:schema "ws_unsynced" :table "people_copy"})
       (ws.table-remapping/add-mapping! (mt/id) {:schema "PUBLIC" :table "PRODUCTS"} {:schema "ws_unsynced" :table "products_copy"})
       (let [mappings (ws.table-remapping/all-mappings-for-db (mt/id))]
         (is (= {{:schema "PUBLIC" :table "ORDERS"}   {:schema "ws_unsynced" :table "orders_copy"}
                 {:schema "PUBLIC" :table "PEOPLE"}   {:schema "ws_unsynced" :table "people_copy"}
                 {:schema "PUBLIC" :table "PRODUCTS"} {:schema "ws_unsynced" :table "products_copy"}}
                mappings)
             "all-mappings-for-db is purely (db, schema, name) string-based — no :model/Table required"))))))

;; ----------------------------- Cache invalidation hooks -----------------------------
;;
;; Inserting or deleting a TableRemapping must invalidate the QP results cache for the
;; affected database. Otherwise a query cached *before* a remap was registered would
;; silently return canonical-table results forever — Phase 2's SQL rewriter never runs
;; on cache hits, so a stale entry leaks production data into the workspace.

(defn- cache-config-invalidated-at [db-id]
  (t2/select-one-fn :invalidated_at :model/CacheConfig
                    :model    "database"
                    :model_id db-id))

(defn- with-database-cache-config!
  "Ensure a `:database` CacheConfig row exists for `db-id` with a known `invalidated_at`.
   Runs `f` with the row's actual stored `invalidated_at` (read back to avoid
   `OffsetDateTime` vs `ZonedDateTime` typing mismatches across drivers) and cleans
   up the row on the way out."
  [db-id f]
  (try
    (t2/insert! :model/CacheConfig
                {:model           "database"
                 :model_id        db-id
                 :strategy        :ttl
                 :config          {:multiplier 10 :min_duration_ms 1}
                 :invalidated_at  (t/offset-date-time 2020 1 1)})
    (f (cache-config-invalidated-at db-id))
    (finally
      (t2/delete! :model/CacheConfig :model "database" :model_id db-id))))

(deftest cache-invalidation-on-insert-test
  (testing "inserting a TableRemapping bumps cache_config.invalidated_at for the database"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (with-database-cache-config!
         (mt/id)
         (fn [initial-invalidated-at]
           (ws.table-remapping/add-mapping!
            (mt/id)
            {:schema "PUBLIC" :table "ORDERS"}
            {:schema "ws_schema" :table "orders_copy"})
           (let [after (cache-config-invalidated-at (mt/id))]
             (is (some? after) "cache config still exists")
             (is (t/after? after initial-invalidated-at)
                 "invalidated_at was bumped past its previous value"))))))))

(deftest cache-invalidation-on-delete-test
  (testing "deleting a TableRemapping bumps cache_config.invalidated_at for the database"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (with-database-cache-config!
         (mt/id)
         (fn [_]
           (ws.table-remapping/add-mapping!
            (mt/id)
            {:schema "PUBLIC" :table "ORDERS"}
            {:schema "ws_schema" :table "orders_copy"})
           (let [post-insert (cache-config-invalidated-at (mt/id))]
             (Thread/sleep (long 10)) ; ensure timestamp clock advances
             (ws.table-remapping/remove-mapping! (mt/id) {:schema "PUBLIC" :table "ORDERS"})
             (let [post-delete (cache-config-invalidated-at (mt/id))]
               (is (t/after? post-delete post-insert)
                   "delete bumped invalidated_at past its post-insert value")))))))))

(deftest cache-invalidation-only-affects-target-database-test
  (testing "inserting a remap on db A doesn't invalidate db B's cache config"
    (clean-db-fixture!
     (mt/id)
     (fn []
       (let [other-db-id 999999]
         (with-database-cache-config!
           (mt/id)
           (fn [_]
             (with-database-cache-config!
               other-db-id
               (fn [other-initial]
                 (ws.table-remapping/add-mapping!
                  (mt/id)
                  {:schema "PUBLIC" :table "ORDERS"}
                  {:schema "ws_schema" :table "orders_copy"})
                 (let [other-after (cache-config-invalidated-at other-db-id)]
                   (is (= (t/instant other-initial) (t/instant other-after))
                       "the other database's invalidated_at is untouched")))))))))))

;;; ------------------------------------- Names without a schema in native SQL -------------------------------------

(defn- tables-read
  "The `[schema table]` of each table that `sql` reads once it is rewritten with the remappings of the Database with
  `db-id`."
  [driver db-id sql]
  (->> (ws.table-remapping/table-replacements driver
                                              (t2/select-one :model/Database :id db-id)
                                              (ws.table-remapping/all-mappings-for-db db-id))
       (ws.table-remapping/rewrite-sql driver sql)
       (sql-tools/referenced-tables-raw driver)
       (mapv (juxt :schema :table))))

(deftest a-name-without-a-schema-is-in-the-default-schema-test
  (workspaces.tu/do-in-a-worktree
   (fn []
     (doseq [[engine default details] [[:postgres "public" {}]
                                       [:redshift "public" {}]
                                       [:sqlserver "dbo" {:db "appdata"}]
                                       [:clickhouse "appdata" {:dbname "appdata"}]]
             :when (workspaces.tu/driver-loadable? engine)]
       (testing engine
         (mt/with-temp [:model/Database {db-id :id} {:engine engine :details details :default_schema default}]
           (ws.table-remapping/add-mapping! db-id
                                            {:schema default :table "orders"}
                                            {:schema "ws" :table "copy_of_orders"})
           (is (= [["ws" "copy_of_orders"]] (tables-read engine db-id "SELECT orders.id FROM orders")))
           (is (= [["ws" "copy_of_orders"]] (tables-read engine db-id (str "SELECT id FROM " default ".orders"))))
           (is (= [["sales" "orders"]] (tables-read engine db-id "SELECT orders.id FROM sales.orders")))
           (is (= [] (tables-read engine db-id "WITH orders AS (SELECT 1 AS id) SELECT id FROM orders")))))))))

(deftest a-name-without-a-schema-that-may-be-a-copied-table-is-refused-test
  (workspaces.tu/do-in-a-worktree
   (fn []
     (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :default_schema "public"}]
       (ws.table-remapping/add-mapping! db-id {:schema "sales" :table "orders"} {:schema "ws" :table "sales__orders"})
       (testing "the query names no table without its schema"
         (is (= [["ws" "sales__orders"]] (tables-read :postgres db-id "SELECT orders.id FROM sales.orders")))
         (is (= [["archive" "orders"]] (tables-read :postgres db-id "SELECT orders.id FROM archive.orders")))
         (is (= [[nil "people"]] (tables-read :postgres db-id "SELECT orders.id FROM people AS orders"))))
       (testing "the query names a table without its schema, and no table of that name is known in the default schema"
         (doseq [sql ["SELECT id FROM orders" "SELECT id FROM ORDERS"
                      "SELECT 1 WHERE EXISTS (SELECT 1 FROM \"orders\")"]]
           (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"orders without its schema.*sales\.orders"
                                         (tables-read :postgres db-id sql)))]
             (is (= qp.error-type/invalid-query (:type (ex-data e)))))))
       (testing "the default schema has a table of that name"
         (mt/with-temp [:model/Table _ {:db_id db-id :schema "public" :name "orders" :active true}]
           (is (= [[nil "orders"]] (tables-read :postgres db-id "SELECT id FROM orders")))))
       (testing "a table of the default schema whose name differs in case is another table"
         (mt/with-temp [:model/Table _ {:db_id db-id :schema "public" :name "Orders" :active true}]
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                 (tables-read :postgres db-id "SELECT id FROM orders")))))
       (testing "a copied table of the default schema comes before one of another schema"
         (ws.table-remapping/add-mapping! db-id {:schema "public" :table "orders"} {:schema "ws" :table "public__orders"})
         (is (= [["ws" "public__orders"]] (tables-read :postgres db-id "SELECT id FROM orders")))
         (ws.table-remapping/remove-mapping! db-id {:schema "public" :table "orders"}))
       (testing "a table of the default schema that is gone does not count"
         (mt/with-temp [:model/Table _ {:db_id db-id :schema "public" :name "orders" :active false}]
           (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                 (tables-read :postgres db-id "SELECT id FROM orders")))))))))

(defn- rewritten
  "`sql` on `database`, in which the tables `copies`, `[schema table]` pairs, are copied to `ws.<schema>__<table>`."
  [{:keys [engine] :as database} copies sql]
  (let [remappings (into {} (for [[schema table] copies]
                              [{:schema schema :table table}
                               {:schema "ws" :table (str schema "__" table)}]))]
    (ws.table-remapping/rewrite-sql engine sql (ws.table-remapping/table-replacements engine database remappings))))

(deftest names-of-copied-tables-that-differ-only-in-case-are-refused-test
  (mt/with-temp [:model/Database database {:engine :postgres :default_schema "public"}]
    (doseq [[what copies sqls]
            [["a table of the default schema, and one of another schema"
              [["public" "Orders"] ["sales" "orders"]]
              ["SELECT * FROM orders" "SELECT * FROM Orders" "SELECT * FROM ORDERS" "SELECT * FROM \"orders\""]]
             ["the same, with the cases swapped"
              [["public" "orders"] ["sales" "Orders"]]
              ["SELECT * FROM \"Orders\"" "SELECT * FROM ORDERS"]]
             ["two tables of the default schema"
              [["public" "orders"] ["public" "Orders"]]
              ["SELECT * FROM ORDERS" "SELECT * FROM orders"]]]]
      (testing what
        (doseq [sql sqls]
          (testing sql
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema" (rewritten database copies sql)))))
        (testing "with its schema, each is its own copy"
          (doseq [[schema table] copies]
            (is (= (format "SELECT * FROM \"ws\".\"%s__%s\"" schema table)
                   (rewritten database copies (format "SELECT * FROM \"%s\".\"%s\"" schema table))))))))))

(deftest sql-that-names-a-table-differing-only-in-case-from-a-copied-one-is-not-rewritten-test
  (testing "Orders is copied, and orders is another table, which Metabase may not know"
    (doseq [[engine default sqls]
            [[:postgres "public" ["SELECT * FROM orders" "SELECT * FROM Orders" "SELECT * FROM public.orders"
                                  "SELECT * FROM public.Orders" "SELECT * FROM \"orders\""]]
             [:clickhouse "default" ["SELECT * FROM orders" "SELECT * FROM default.orders" "SELECT * FROM ORDERS"
                                     "SELECT * FROM \"orders\""]]]
            :when (workspaces.tu/driver-loadable? engine)]
      (testing engine
        (mt/with-temp [:model/Database database {:engine engine :default_schema default}]
          (doseq [sql sqls]
            (is (= sql (rewritten database [[default "Orders"]] sql))))
          (testing "the copied table is still replaced"
            (doseq [table ["\"Orders\"" (str default ".\"Orders\"")]]
              (is (= (format "SELECT * FROM \"ws\".\"%s__Orders\"" default)
                     (str/replace (rewritten database [[default "Orders"]] (str "SELECT * FROM " table))
                                  " ws." " \"ws\".")))))))))
  (testing "where case does not always decide, a name in another case is still the copied table"
    (doseq [engine [:redshift :sqlserver]
            :when  (workspaces.tu/driver-loadable? engine)]
      (testing engine
        (mt/with-temp [:model/Database database {:engine engine :default_schema "dbo"}]
          (is (str/includes? (rewritten database [["dbo" "Orders"]] "SELECT * FROM dbo.orders") "dbo__Orders")))))))

(deftest a-copied-table-of-the-default-schema-written-in-another-case-is-refused-test
  (testing "on SQL Server and Redshift, dbo and DBO are one schema, so a known table dbo.kpi may be the copied DBO.kpi"
    (doseq [[engine default recorded] [[:redshift "public" "Public"] [:sqlserver "dbo" "DBO"]]
            :when (workspaces.tu/driver-loadable? engine)]
      (testing engine
        (mt/with-temp [:model/Database database {:engine engine :default_schema default}
                       :model/Table    _        {:db_id (:id database) :schema default :name "kpi" :active true}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                (rewritten database [[recorded "kpi"]] "SELECT * FROM kpi"))))))))

(deftest a-name-without-a-schema-runs-when-the-warehouse-looks-only-in-the-default-schema-test
  (when (workspaces.tu/driver-loadable? :clickhouse)
    (mt/with-temp [:model/Database database {:engine :clickhouse :details {:dbname "appdata"} :default_schema "appdata"}]
      (let [rewritten (fn [database sql]
                        (rewritten database [["sales" "orders"] ["appdata" "people"]] sql))
            refused?  (fn [database]
                        (try
                          (rewritten database "SELECT orders.id FROM orders")
                          false
                          (catch clojure.lang.ExceptionInfo e
                            (= qp.error-type/invalid-query (:type (ex-data e))))))]
        (testing "a copied table of another schema is not what the name means, also when Metabase knows no other table"
          (is (= "SELECT orders.id FROM orders" (rewritten database "SELECT orders.id FROM orders"))))
        (testing "the copied tables are still replaced"
          (is (= "SELECT * FROM \"ws\".\"sales__orders\"" (rewritten database "SELECT * FROM sales.orders")))
          (is (= "SELECT * FROM \"ws\".\"appdata__people\"" (rewritten database "SELECT * FROM people"))))
        (testing "the name is refused when it is not certain which schema the connection uses"
          (are [changes] (refused? (merge database changes))
            {:default_schema nil}
            ;; sync has not run since the connection changed
            {:default_schema "elsewhere"}
            {:details {:dbname "elsewhere"}}
            ;; the connection does not use this older spelling
            {:details {:db "appdata"}}
            {:details {:dbname "appdata" :additional-options "database=sales"}}))
        (testing "a transform runs on the write connection"
          (mt/with-premium-features #{:writable-connection}
            (let [database (assoc database :write_data_details {:dbname "sales"})]
              (is (not (refused? database)))
              (is (driver.conn/with-transform-connection (refused? database))))))
        (testing "a name that differs only in case from a copied table of the default schema is refused"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"without its schema"
                                (ws.table-remapping/rewrite-sql
                                 :clickhouse "SELECT * FROM orders"
                                 (ws.table-remapping/table-replacements
                                  :clickhouse database
                                  {{:schema "appdata" :table "Orders"} {:schema "ws" :table "a"}
                                   {:schema "sales" :table "orders"}   {:schema "ws" :table "b"}})))))))))

(deftest column-qualifiers-follow-the-copy-however-the-query-names-the-table-test
  (doseq [[engine default] [[:h2 "PUBLIC"] [:postgres "public"]]]
    (testing engine
      (mt/with-temp [:model/Database database {:engine engine :default_schema default}]
        (let [rewritten #(rewritten database [[default "kpi"]] %)
              copy      (str "\"" default "__kpi\"")]
          (testing "the copy is quoted: its names are stored as the warehouse has them"
            (is (= (format "SELECT %1$s.v FROM \"ws\".%1$s" copy)
                   (rewritten (format "SELECT \"kpi\".v FROM \"%s\".\"kpi\"" default))
                   (rewritten (format "SELECT kpi.v FROM %s.kpi" default))
                   (rewritten "SELECT kpi.v FROM kpi"))))
          (testing "with and without the schema in one statement"
            (is (= (format "SELECT %1$s.v FROM \"ws\".%1$s UNION ALL SELECT %1$s.v FROM \"ws\".%1$s" copy)
                   (rewritten (format "SELECT kpi.v FROM %s.kpi UNION ALL SELECT kpi.v FROM kpi" default))))))))))
