(ns ^:mb/driver-tests metabase-enterprise.action-v2.api-drivers-test
  "The tests from [[metabase-enterprise.action-v2.api-test]] that exercise database drivers."
  (:require
   [clojure.data :as data]
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.test :refer :all]
   [flatland.ordered.map :refer [ordered-map]]
   [metabase-enterprise.action-v2.api]
   [metabase-enterprise.action-v2.api-test :as api-test]
   [metabase-enterprise.action-v2.coerce :as coerce]
   [metabase-enterprise.action-v2.data-editing :as data-editing]
   [metabase-enterprise.action-v2.test-util :as action-v2.tu]
   [metabase.actions.test-util :as actions.tu]
   [metabase.driver :as driver]
   [metabase.driver.mysql :as mysql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent ArrayBlockingQueue)))

(set! *warn-on-reflection* true)

;; We're postponing adding this flag until other features like data-apps need them.
(def ^:private actions-feature-flag :table-data-editing)

(defn- table-rows [table-id]
  (mt/rows
   (qp/process-query
    {:database (mt/id)
     :type     :query
     :query    {:source-table table-id}})))

;; TODO have a similar test to this next one, but for single execution (which data apps will use)

(deftest table-operations-via-action-execute-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (action-v2.tu/with-test-tables! [table-id action-v2.tu/default-test-table]
        (testing "Initially the table is empty"
          (is (= [] (table-rows table-id))))
        (testing "POST should insert new rows"
          (is (= #{{:op "created", :table-id table-id, :row {:id 1, :name "Pidgey", :song "Car alarms"}}
                   {:op "created", :table-id table-id, :row {:id 2, :name "Spearow", :song "Hold music"}}
                   {:op "created", :table-id table-id, :row {:id 3, :name "Farfetch'd", :song "The land of lisp"}}}
                 (set
                  (:outputs
                   (action-v2.tu/create-rows! table-id [{:name "Pidgey" :song "Car alarms"}
                                                        {:name "Spearow" :song "Hold music"}
                                                        {:name "Farfetch'd" :song "The land of lisp"}])))))
          (is (= [[1 "Pidgey" "Car alarms"]
                  [2 "Spearow" "Hold music"]
                  [3 "Farfetch'd" "The land of lisp"]]
                 (table-rows table-id))))
        (testing "PUT should update the relevant rows and columns"
          (is (= #{{:op "updated", :table-id table-id :row {:id 1, :name "Pidgey", :song "Join us now and share the software"}}
                   {:op "updated", :table-id table-id :row {:id 2, :name "Speacolumn", :song "Hold music"}}}
                 (set
                  (:outputs
                   (action-v2.tu/update-grouped! table-id [{:id 1 :song "Join us now and share the software"}
                                                           {:id 2 :name "Speacolumn"}])))))
          (is (= #{[1 "Pidgey" "Join us now and share the software"]
                   [2 "Speacolumn" "Hold music"]
                   [3 "Farfetch'd" "The land of lisp"]}
                 (set (table-rows table-id)))))
        (testing "PUT can also do bulk updates"
          (is (= #{{:op "updated", :table-id table-id, :row {:id 1, :name "Pidgey", :song "The Star-Spangled Banner"}}
                   {:op "updated", :table-id table-id, :row {:id 2, :name "Speacolumn", :song "The Star-Spangled Banner"}}}
                 (set
                  (:outputs
                   (action-v2.tu/update-grouped! table-id [{:id 1} {:id 2}] {:song "The Star-Spangled Banner"})))))
          (is (= #{[1 "Pidgey" "The Star-Spangled Banner"]
                   [2 "Speacolumn" "The Star-Spangled Banner"]
                   [3 "Farfetch'd" "The land of lisp"]}
                 (set (table-rows table-id)))))
        (testing "DELETE should remove the corresponding rows"
          (is (= #{{:op "deleted", :table-id table-id, :row {:id 1}}
                   {:op "deleted", :table-id table-id, :row {:id 2}}}
                 (set
                  (:outputs
                   (action-v2.tu/delete-rows! table-id [{:id 1} {:id 2}])))))
          (is (= [[3 "Farfetch'd" "The land of lisp"]]
                 (table-rows table-id))))))))

(deftest table-operations-via-action-execute-with-uuid-pk-test
  (mt/with-premium-features #{actions-feature-flag}
    ;; MySQL does not support a UUID type (or at least if it does, our create-table syntax is wrong)
    (mt/test-drivers (disj (mt/normal-drivers-with-feature :actions/data-editing) :mysql)
      (action-v2.tu/with-test-tables! [table-id [{:id [:uuid]
                                                  :name [:text]
                                                  :song [:text]}
                                                 {:primary-key [:id]}]]
        (let [id-1 (random-uuid)
              id-2 (random-uuid)
              id-3 (random-uuid)]
          (testing "Initially the table is empty"
            (is (= [] (table-rows table-id))))
          (testing "POST should insert new rows"
            (is (= #{{:op "created", :table-id table-id, :row {:id (str id-1), :name "Pidgey", :song "Car alarms"}}
                     {:op "created", :table-id table-id, :row {:id (str id-2), :name "Spearow", :song "Hold music"}}
                     {:op "created", :table-id table-id, :row {:id (str id-3), :name "Farfetch'd", :song "The land of lisp"}}}
                   (set
                    (:outputs
                     (action-v2.tu/create-rows! table-id [{:id id-1, :name "Pidgey"     :song "Car alarms"}
                                                          {:id id-2, :name "Spearow"    :song "Hold music"}
                                                          {:id id-3, :name "Farfetch'd" :song "The land of lisp"}])))))
            (is (= [[id-1 "Pidgey" "Car alarms"]
                    [id-2 "Spearow" "Hold music"]
                    [id-3 "Farfetch'd" "The land of lisp"]]
                   (table-rows table-id))))
          (testing "PUT should update the relevant rows and columns"
            (is (= #{{:op "updated", :table-id table-id :row {:id (str id-1), :name "Pidgey",     :song "Join us now and share the software"}}
                     {:op "updated", :table-id table-id :row {:id (str id-2), :name "Speacolumn", :song "Hold music"}}}
                   (set
                    (:outputs
                     (action-v2.tu/update-grouped! table-id [{:id id-1, :song "Join us now and share the software"}
                                                             {:id id-2, :name "Speacolumn"}])))))
            (is (= #{[id-1 "Pidgey" "Join us now and share the software"]
                     [id-2 "Speacolumn" "Hold music"]
                     [id-3 "Farfetch'd" "The land of lisp"]}
                   (set (table-rows table-id)))))
          (testing "PUT can also do bulk updates"
            (is (= #{{:op "updated", :table-id table-id, :row {:id (str id-1), :name "Pidgey",     :song "The Star-Spangled Banner"}}
                     {:op "updated", :table-id table-id, :row {:id (str id-2), :name "Speacolumn", :song "The Star-Spangled Banner"}}}
                   (set
                    (:outputs
                     (action-v2.tu/update-grouped! table-id
                                                   [{:id id-1}
                                                    {:id id-2}]
                                                   {:song "The Star-Spangled Banner"})))))
            (is (= #{[id-1 "Pidgey" "The Star-Spangled Banner"]
                     [id-2 "Speacolumn" "The Star-Spangled Banner"]
                     [id-3 "Farfetch'd" "The land of lisp"]}
                   (set (table-rows table-id)))))
          (testing "DELETE should remove the corresponding rows"
            (is (= #{{:op "deleted", :table-id table-id, :row {:id (str id-1)}}
                     {:op "deleted", :table-id table-id, :row {:id (str id-2)}}}
                   (set
                    (:outputs
                     (action-v2.tu/delete-rows! table-id [{:id id-1}
                                                          {:id id-2}])))))
            (is (= [[id-3 "Farfetch'd" "The land of lisp"]]
                   (table-rows table-id)))))))))

(deftest table-operations-via-action-execute-with-compound-pk-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (action-v2.tu/with-test-tables! [table-id [{:id_1   'auto-inc-type
                                                  ;; MySQL does not support multiple auto increment fields.
                                                  :id_2   [:integer]
                                                  :name   [:text]
                                                  :song   [:text]}
                                                 {:primary-key [:id_1 :id_2]}]]
        (testing "Initially the table is empty"
          (is (= [] (table-rows table-id))))
        (testing "POST should insert new rows"
          (is (= #{{:op "created", :table-id table-id, :row {:id_1 1, :id_2 0, :name "Pidgey",     :song "Car alarms"}}
                   {:op "created", :table-id table-id, :row {:id_1 2, :id_2 0, :name "Spearow",    :song "Hold music"}}
                   {:op "created", :table-id table-id, :row {:id_1 3, :id_2 0, :name "Farfetch'd", :song "The land of lisp"}}}
                 (set
                  (:outputs
                   (action-v2.tu/create-rows! table-id [{:id_2 0 :name "Pidgey"     :song "Car alarms"}
                                                        {:id_2 0 :name "Spearow"    :song "Hold music"}
                                                        {:id_2 0 :name "Farfetch'd" :song "The land of lisp"}])))))
          (is (= [[1 0 "Pidgey" "Car alarms"]
                  [2 0 "Spearow" "Hold music"]
                  [3 0 "Farfetch'd" "The land of lisp"]]
                 (table-rows table-id))))
        (testing "PUT should update the relevant rows and columns"
          (is (= #{{:op "updated", :table-id table-id :row {:id_1 1, :id_2 0, :name "Pidgey",     :song "Join us now and share the software"}}
                   {:op "updated", :table-id table-id :row {:id_1 2, :id_2 0, :name "Speacolumn", :song "Hold music"}}}
                 (set
                  (:outputs
                   (action-v2.tu/update-grouped! table-id [{:id_1 1, :id_2 0, :song "Join us now and share the software"}
                                                           {:id_1 2, :id_2 0, :name "Speacolumn"}])))))
          (is (= #{[1 0 "Pidgey" "Join us now and share the software"]
                   [2 0 "Speacolumn" "Hold music"]
                   [3 0 "Farfetch'd" "The land of lisp"]}
                 (set (table-rows table-id)))))
        (testing "PUT can also do bulk updates"
          (is (= #{{:op "updated", :table-id table-id, :row {:id_1 1, :id_2 0, :name "Pidgey",     :song "The Star-Spangled Banner"}}
                   {:op "updated", :table-id table-id, :row {:id_1 2, :id_2 0, :name "Speacolumn", :song "The Star-Spangled Banner"}}}
                 (set
                  (:outputs
                   (action-v2.tu/update-grouped! table-id
                                                 [{:id_1 1, :id_2 0}
                                                  {:id_1 2, :id_2 0}]
                                                 {:song "The Star-Spangled Banner"})))))
          (is (= #{[1 0 "Pidgey" "The Star-Spangled Banner"]
                   [2 0 "Speacolumn" "The Star-Spangled Banner"]
                   [3 0 "Farfetch'd" "The land of lisp"]}
                 (set (table-rows table-id)))))
        (testing "DELETE should remove the corresponding rows"
          (is (= #{{:op "deleted", :table-id table-id, :row {:id_1 1, :id_2 0}}
                   {:op "deleted", :table-id table-id, :row {:id_1 2, :id_2 0}}}
                 (set
                  (:outputs
                   (action-v2.tu/delete-rows! table-id [{:id_1 1, :id_2 0}
                                                        {:id_1 2, :id_2 0}])))))
          (is (= [[3 0 "Farfetch'd" "The land of lisp"]]
                 (table-rows table-id))))))))

(deftest simple-delete-with-children-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
    (binding [actions.tu/*actions-test-data-tables* #{"people" "products" "orders"}]
      (mt/with-premium-features #{actions-feature-flag}
        (action-v2.tu/with-temp-test-db!
          (let [body {:action "data-grid.row/delete"
                      :scope  {:table-id (mt/id :products)}
                      :inputs [{(mt/format-name :id) 1}
                               {(mt/format-name :id) 2}]}
                children-count (fn []
                                 (let [result (mt/formatted-rows
                                               [int int]
                                               (qp/process-query {:database (mt/id)
                                                                  :type     :query
                                                                  :query    {:source-table (mt/id :orders)
                                                                             :aggregation  [[:count]]
                                                                             :breakout     [(mt/$ids $orders.product_id)]
                                                                             :filter       [:in (mt/$ids $orders.product_id) 1 2]}}))]
                                   (zipmap (map first result) (map second result))))]
            ;; TODO waiting on https://github.com/metabase/metabase/pull/62485
            (t2/update! :model/Table {:db_id (mt/id)} {:is_writable true})
            (testing "sanity check that we have children rows"
              (is (= {1 93
                      2 98}
                     (children-count))))
            (testing "delete without delete-children param will return errors with children count"
              (is (=? {:errors [{:index       0
                                 :type        "metabase.actions.error/violate-foreign-key-constraint",
                                 :message     "Other rows refer to this row so it cannot be deleted.",
                                 :errors      {}
                                 :status-code 400}
                                {:index       1,
                                 :type        "metabase.actions.error/violate-foreign-key-constraint",
                                 :message     "Other rows refer to this row so it cannot be deleted.",
                                 :errors      {},
                                 :status-code 400}]}
                      (mt/user-http-request :crowberto :post 400 api-test/execute-bulk-url
                                            body))))
            ;; TODO: an edge case we could handle in the future
            #_(testing "success with delete-children options"
                (is (=? {:outputs [{:table-id (mt/id :products) :op "deleted" :row {(keyword (mt/format-name :id)) 1}}
                                   {:table-id (mt/id :products) :op "deleted" :row {(keyword (mt/format-name :id)) 2}}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-bulk-url
                                              (assoc body :params {:delete-children true}))))
                (is (empty? (children-count)))
                (testing "the change is not undoable"
                  (is (= "Your previous change cannot be undone"
                         (mt/user-http-request :crowberto :post 405 api-test/execute-bulk-url
                                               {:action "data-editing/undo"
                                                :scope     {:table-id (mt/id :products)}
                                                :inputs    []})))))))))))

(deftest simple-delete-with-self-referential-children-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
    (mt/with-premium-features #{actions-feature-flag}
      (action-v2.tu/with-actions-temp-db api-test/self-referential-categories
        (let [body {:action "data-grid.row/delete"
                    :scope  {:table-id (mt/id :category)}
                    :inputs [{(mt/format-name :id) 1}]}
              children-count (fn [parent-id]
                               (let [result (mt/formatted-rows
                                             [int]
                                             (qp/process-query {:database (mt/id)
                                                                :type     :query
                                                                :query    {:source-table (mt/id :category)
                                                                           :aggregation  [[:count]]
                                                                           :filter       [:= (mt/$ids $category.parent_id) parent-id]}}))]
                                 (-> result first first)))]
          (testing "sanity check that we have self-referential children"
            (is (= 2 (children-count 1)))
            (is (= 1 (children-count 2)))
            (is (= 1 (children-count 3))))
          ;; TODO waiting on https://github.com/metabase/metabase/pull/62485
          (t2/update! :model/Table {:db_id (mt/id)} {:is_writable true})
          (testing "delete parent with self-referential children should return error without delete-children param"
            (is (=? {:errors [{:index       0
                               :type        "metabase.actions.error/violate-foreign-key-constraint",
                               :message     "Other rows refer to this row so it cannot be deleted.",
                               :errors      {}
                               :status-code 400}]}
                    (mt/user-http-request :crowberto :post 400 api-test/execute-bulk-url body))))
          ;; TODO: same with the test above, this is one of the case where we want to handle in the future
          #_(testing "success with delete-children option should cascade delete all descendants"
              (is (=? {:outputs [{:table-id (mt/id :category)
                                  :op       "deleted"
                                  :row      {(keyword (mt/format-name :id)) 1}}]}
                      (mt/user-http-request :crowberto :post 200 api-test/execute-bulk-url
                                            (assoc body :params {:delete-children true}))))
              (is (= 0 (count (table-rows (mt/id :category)))))
              (testing "the change is not undoable for self-referential cascades"
                (is (= "Your previous change cannot be undone"
                       (mt/user-http-request :crowberto :post 405 api-test/execute-bulk-url
                                             {:action "data-editing/undo"
                                              :scope  {:table-id (mt/id :category)}
                                              :inputs []}))))))))))

;; TODO let's keep this test setup, but track our current behavior with no smarts
(deftest mutual-recursion-delete-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
    (mt/with-premium-features #{actions-feature-flag}
      (action-v2.tu/with-actions-temp-db api-test/mutual-recursion-users-teams
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
                       (sql.tx/add-fk-sql driver/*driver*
                                          api-test/mutual-recursion-users-teams
                                          {:table-name "user"}
                                          {:fk :team :field-name "team_id"})
                       {:transaction? false})
        ;; TODO waiting on https://github.com/metabase/metabase/pull/62485
        (t2/update! :model/Table {:db_id (mt/id)} {:is_writable true})
        (let [users-table-id (mt/id :user)
              #_teams-table-id #_(mt/id :team)
              delete-user-body {:action "data-grid.row/delete"
                                :scope     {:table-id users-table-id}
                                :inputs    [{(mt/format-name :id) 1}]}]
          (testing "delete user involved in mutual recursion should return error without delete-children param"
            (is (=? {:errors [{:index       0
                               :type        "metabase.actions.error/violate-foreign-key-constraint",
                               :message     "Other rows refer to this row so it cannot be deleted.",
                               :errors      {}
                               :status-code 400}]}
                    (mt/user-http-request :crowberto :post 400 api-test/execute-bulk-url delete-user-body))))
          ;; TODO: same with the test above, this is one of the case where we want to handle in the future
          #_(testing "delete with delete-children should handle mutual recursion gracefully"
              ; When deleting Alice with delete-children, it should:
              ; 1. Delete Alice (user 1)
              ; 2. This should cascade to Team Beta (which Alice manages)
              ; 3. Deleting Team Beta should cascade to Bob (who belong to Team Beta)
              (is (=? {:outputs [{:table-id users-table-id
                                  :op       "deleted"
                                  :row      {(keyword (mt/format-name :id)) 1}}]}
                      (mt/user-http-request :crowberto :post 200 api-test/execute-bulk-url
                                            (assoc delete-user-body :params {:delete-children true}))))
              (let [remaining-users (table-rows users-table-id)
                    remaining-teams (table-rows teams-table-id)]
                (testing "mutual recursion cascade should delete interconnected records"
                  (is (empty? remaining-users))
                  (is (= 1 (count remaining-teams)))))))))))

(deftest editing-allowed-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (testing "40x returned if user/database not configured for editing"
        ;; All cases share one table; each successful case updates and deletes the row it created.
        (action-v2.tu/with-test-tables! [table-id action-v2.tu/default-test-table]
          (let [test-endpoints (fn [flags status-code]
                                 (let [actions-enabled (:a flags)
                                       editing-enabled (:d flags)
                                       superuser       (:s flags)
                                       settings        {:database-enable-table-editing (boolean editing-enabled)
                                                        :database-enable-actions       (boolean actions-enabled)}
                                       user            (if superuser :crowberto :rasta)]
                                   (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings settings}
                                     (let [create (action-v2.tu/create-rows! table-id user status-code [{:name "Pidgey" :song "Car alarms"}])
                                           ;; a refused create returns no row, and any id will do for the refused update and delete
                                           id     (or (-> create :outputs first :row :id) 1)]
                                       {:settings  settings
                                        :user      user
                                        :responses {:create create
                                                    :update (action-v2.tu/update-grouped! table-id user status-code [{:id id :song "Join us now and share the software"}])
                                                    :delete (action-v2.tu/delete-rows! table-id user status-code [{:id id}])}}))))
                error-or-ok (fn [res]
                              (cond
                                (string? res)  res
                                (:message res) (:message res)
                                :else          :ok))
                ;; Shorthand config notation
                ;; :a == action-editing should not affect result
                ;; :d == data-editing   only allowed to edit if editing enabled
                ;; :s == super-user     only allowed to edit if a superuser
                tests
                [#{:a}       ["You don't have permissions to do that." 403]
                 #{:d}       ["You don't have permissions to do that." 403]
                 #{:a :d}    ["You don't have permissions to do that." 403]
                 #{:s}       ["Data editing is not enabled."           400]
                 #{:s :a}    ["Data editing is not enabled."           400]
                 #{:s :d}    :ok
                 #{:s :a :d} :ok]]
            (doseq [[flags expected] (partition 2 tests)
                    :let [[expected-msg expected-status-code] (if (sequential? expected) expected [expected 200])
                          {:keys [settings user responses]} (test-endpoints flags expected-status-code)]
                    [verb response] responses]
              (testing (format "%s user: %s, settings: %s" verb user settings)
                (is (= expected-msg (error-or-ok response)))))
            (testing "every successful case deleted the row it created"
              (is (= [] (table-rows table-id))))))))))

(deftest ^:synchronized editing-refused-in-workspace-mode-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (testing "a workspace instance refuses data-grid edits: they skip the workspace's table remapping, so they would write to production tables"
        (action-v2.tu/with-test-tables! [table-id action-v2.tu/default-test-table]
          (mt/with-dynamic-fn-redefs [workspaces/workspace-mode? (constantly true)]
            (is (= "Editing table data is not supported on a workspace instance."
                   (action-v2.tu/create-rows! table-id :crowberto 400 [{:name "Pidgey" :song "Car alarms"}]))))
          (is (= [] (table-rows table-id))))))))

(deftest ^:synchronized undo-and-redo-refused-in-workspace-mode-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (testing "a workspace instance refuses undo and redo, and the table keeps its rows"
        (action-v2.tu/with-test-tables! [table-id action-v2.tu/default-test-table]
          (let [undo! (fn [status]
                        (mt/user-http-request :crowberto :post status api-test/execute-url
                                              {:action "data-editing/undo" :scope {:table-id table-id} :input {}}))
                redo! (fn [status]
                        (mt/user-http-request :crowberto :post status api-test/execute-url
                                              {:action "data-editing/redo" :scope {:table-id table-id} :input {}}))]
            (action-v2.tu/create-rows! table-id [{:name "Pidgey" :song "Car alarms"}])
            (action-v2.tu/update-grouped! table-id [{:id 1 :song "Hold music"}])
            (action-v2.tu/update-grouped! table-id [{:id 1 :song "Dial tone"}])
            (undo! 200)
            (is (= [[1 "Pidgey" "Hold music"]] (table-rows table-id)))
            (mt/with-dynamic-fn-redefs [workspaces/workspace-mode? (constantly true)]
              (is (= "Editing table data is not supported on a workspace instance." (undo! 400)))
              (is (= "Editing table data is not supported on a workspace instance." (redo! 400))))
            (is (= [[1 "Pidgey" "Hold music"]] (table-rows table-id)))
            (testing "outside workspace mode, the same redo and undo change the table"
              (redo! 200)
              (is (= [[1 "Pidgey" "Dial tone"]] (table-rows table-id)))
              (undo! 200)
              (undo! 200)
              (is (= [[1 "Pidgey" "Car alarms"]] (table-rows table-id))))))))))

(defn- check-coercion-fn-coverage
  ([test-cases]
   (check-coercion-fn-coverage #{} test-cases))
  ([exclusions test-cases]
   (let [covered-fns  (into #{} (keep second) test-cases)
         ;; Strip out Coercions defined in tests, e.g. clojure.types.core-test/Coerce-BigInteger-To-Instant
         expected-fns (into #{} (filter (comp #{"Coercion"} namespace)) (descendants :Coercion/*))
         [unknown missing] (data/diff covered-fns expected-fns)]
     (testing "There are no unnecessary transformations (or stale keywords)"
       (is (empty? unknown)))
     (testing "All expected coercion options are tested"
       (is (= exclusions missing))))
   test-cases))

#_(-/prof (-/time (run-test)))

(deftest coercion-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (let [always-lossy #{:Coercion/UNIXNanoSeconds->DateTime
                           :Coercion/UNIXMicroSeconds->DateTime
                           :Coercion/ISO8601->Date
                           :Coercion/ISO8601->Time}
            driver-lossy (case driver/*driver*
                           :postgres #{:Coercion/UNIXMilliSeconds->DateTime}
                           #{})
            lossy? (set/union always-lossy driver-lossy)
            ;; Every case gets its own column (and coercion strategy) in one shared table: creating a table per case
            ;; made this test slow. A case only ever reads back the rows it created.
            run-tests (fn [test-cases]
                        (let [cols (mapv #(keyword (str "o" %)) (range (count test-cases)))]
                          (action-v2.tu/with-test-tables! [table-id [(into (ordered-map :id 'auto-inc-type)
                                                                           (map (fn [col [t]] [col [t :null]])
                                                                                cols test-cases))
                                                                     {:primary-key [:id]}]]
                            (let [table-name-kw (t2/select-one-fn (comp keyword :name) [:model/Table :name] :id table-id)
                                  driver        driver/*driver*
                                  qp-row        (fn [id]
                                                  (->> (table-rows table-id)
                                                       (map #(zipmap (cons :id cols) %))
                                                       (filter (comp #{id} :id))
                                                       first))
                                  db-value      (fn [col id]
                                                  (-> (sql-jdbc/query driver (lib.metadata/database (mt/metadata-provider))
                                                                      {:select [col] :from [table-name-kw] :where [:= :id id]})
                                                      first
                                                      (get col)))]
                              (doseq [[col [_t coercion-strategy]] (map vector cols test-cases)]
                                (t2/update! :model/Field {:table_id table-id :name (name col)}
                                            {:coercion_strategy coercion-strategy}))
                              (doseq [[col [t coercion-strategy input expected]] (map vector cols test-cases)]
                                (testing (str t " " coercion-strategy " " input)
                                  (testing "create"
                                    (let [{outputs :outputs} (action-v2.tu/create-rows! table-id [{col input}])
                                          _                  (is (= 1 (count outputs)))
                                          id                 (:id (:row (first outputs)))
                                          row                (qp-row id)]
                                      (is (some? row))
                                      (when-not (lossy? coercion-strategy)
                                        (is (= [row] (map :row outputs)) "we should return the same coerced output that table/$table-id/data would return")
                                        (is (= input (get row col)) "the qp value should be the same as the input"))
                                      (is (= expected (db-value col id)))))
                                  (testing "update"
                                    (let [[{id :id}]         (map :row (:outputs (action-v2.tu/create-rows! table-id [{col nil}])))
                                          _                  (is (some? id))
                                          {outputs :outputs} (action-v2.tu/update-grouped! table-id [{:id id, col input}])
                                          row                (qp-row id)]
                                      (is (= 1 (count outputs)))
                                      (is (some? row))
                                      (when-not (lossy? coercion-strategy)
                                        (is (= [row] (map :row outputs)))
                                        (is (= input (get row col))))
                                      (is (= expected (db-value col id)))))))))))]
        ;;    type     coercion                                     input                          database
        (->> (concat
              [:text    nil                                          "a"                            "a"
               :text    :Coercion/YYYYMMDDHHMMSSString->Temporal     "2025-03-25T14:34:00Z"         "20250325143400"]
              ;; MySQL loses precision, so we relax the test for it.
              (if (not= :mysql driver/*driver*)
                [:text  :Coercion/ISO8601->DateTime                  "2025-03-25T14:34:42.314Z"     "2025-03-25T14:34:42.314Z"]
                [:text  :Coercion/ISO8601->DateTime                  "2025-03-25T14:34:42Z"         "2025-03-25T14:34:42Z"])
              [:text    :Coercion/ISO8601->Date                      "2025-03-25T00:00:00Z"         "2025-03-25"
               :text    :Coercion/ISO8601->Time                      "1999-04-05T14:34:42Z"         "14:34:42"
               ;; note fractional seconds in input, remains undefined for Seconds
               :int     :Coercion/UNIXSeconds->DateTime              "2025-03-25T14:34:42Z"         (quot (inst-ms #inst "2025-03-25T14:34:42Z") 1000)
               :bigint  :Coercion/UNIXMilliSeconds->DateTime         "2025-03-25T14:34:42.314Z"     (inst-ms #inst "2025-03-25T14:34:42.314Z")
               ;; note fractional secs beyond millis are discarded   (lossy)
               :bigint  :Coercion/UNIXMicroSeconds->DateTime         "2025-03-25T14:34:42.314121Z"  (* (inst-ms #inst "2025-03-25T14:34:42.314Z") 1000)
               :bigint  :Coercion/UNIXNanoSeconds->DateTime          "2025-03-25T14:34:42.3141212Z" (* (inst-ms #inst "2025-03-25T14:34:42.314Z") 1000000)
               ;; nil safe
               :text    :Coercion/YYYYMMDDHHMMSSString->Temporal     nil                            nil
               ;; seconds component does not work properly here, lost by qp output, bug in existing code?
               #_#_#_#_:text :Coercion/YYYYMMDDHHMMSSString->Temporal     "2025-03-25T14:34:42Z"     "20250325143442"])
             (partition 4)
             (check-coercion-fn-coverage @#'coerce/unimplemented-coercion-functions)
             run-tests)))))

(deftest native-temporal-columns-output-roundtrip-test
  (testing "execute-bulk echoes native date/timestamp columns in the same format the QP returns"
    (mt/with-premium-features #{actions-feature-flag}
      (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
        (action-v2.tu/with-test-tables! [table-id [{:id 'auto-inc-type
                                                    :d  [:date]
                                                    :dt [:timestamp]}
                                                   {:primary-key [:id]}]]
          (let [qp-state (fn [] (map #(zipmap [:id :d :dt] %) (table-rows table-id)))]
            (testing "create returns the same coerced output that the QP would return"
              (let [{:keys [outputs]} (action-v2.tu/create-rows! table-id [{:d "2020-02-15" :dt "2020-02-15T11:35:00"}])]
                (is (= 1 (count outputs)))
                (is (= (qp-state) (map :row outputs)))
                (is (=? {:d  #(re-find #"2020-02-15" (str %))
                         :dt #(re-find #"2020-02-15T11:35:00" (str %))}
                        (first (qp-state))))))
            (testing "update returns the same coerced output that the QP would return"
              (let [[{id :id}]        (map :row (:outputs (action-v2.tu/create-rows! table-id [{:d nil :dt nil}])))
                    _                 (is (some? id))
                    {:keys [outputs]} (action-v2.tu/update-grouped! table-id [{:id id :d "2021-06-20" :dt "2021-06-20T08:15:00"}])
                    updated-qp-row    (first (filter (comp #{id} :id) (qp-state)))]
                (is (= [updated-qp-row] (map :row outputs)))
                (is (=? {:d  #(re-find #"2021-06-20" (str %))
                         :dt #(re-find #"2021-06-20T08:15:00" (str %))}
                        updated-qp-row))))))))))

(deftest field-values-invalidated-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (action-v2.tu/with-test-tables! [table-id [{:id 'auto-inc-type, :n [:text]} {:primary-key [:id]}]]
        (let [field-id         (t2/select-one-fn :id :model/Field :table_id table-id :name "n")
              _                (t2/update! :model/Field {:id field-id} {:semantic_type "type/Category"})
              field-values     #(vec (:values (field-values/get-latest-full-field-values field-id)))
              test-queue       (ArrayBlockingQueue. 100)
              create!          #(action-v2.tu/create-rows! table-id %)
              update!          #(action-v2.tu/update-grouped! table-id %)
              process-queue!   (fn []
                                 (when-let [field-ids (.poll test-queue)]
                                   (#'data-editing/batch-invalidate-field-values! [field-ids])
                                   (recur)))]
          (binding [data-editing/*field-value-invalidate-queue* test-queue]
            (is (= [] (field-values)))
            (create! [{:n "a"}])
            (is (pos? (.size test-queue)))
            (process-queue!)
            (is (= ["a"] (field-values)))
            (create! [{:n "b"} {:n "c"}])
            (is (pos? (.size test-queue)))
            (process-queue!)
            (is (= ["a" "b" "c"] (field-values)))
            (update! [{:id 2, :n "d"}])
            (is (pos? (.size test-queue)))
            (process-queue!)
            (is (= ["a" "c" "d"] (field-values)))
            (create! [{:n "a"}])
            (is (zero? (.size test-queue)))
            (process-queue!)
            (update! [{:id 1, :n "e"}])
            (is (pos? (.size test-queue)))
            (process-queue!)
            (is (= ["a" "c" "d" "e"] (field-values)))))))))

(deftest execute-form-built-in-table-action-test
  (mt/with-premium-features #{actions-feature-flag}
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
      (testing "Data editing not enabled on database"
        (action-v2.tu/with-test-tables! [table-id [{:id        [:int]
                                                    :text      [:text]}
                                                   {:primary-key [:id]}]]
          (mt/with-temp-vals-in-db :model/Database (mt/id) {:settings {:database-enable-table-editing false}}
            (testing "execute-form should return 400 error when data editing is not enabled"
              (is (= "Data editing is not enabled."
                     (mt/user-http-request :crowberto :post 400 api-test/execute-form-url
                                           {:scope  {:table-id table-id}
                                            :action "data-grid.row/create"})))))))
      (testing "Non auto-incrementing pk"
        (action-v2.tu/with-test-tables! [table-id [(ordered-map
                                                    :id        [:int]
                                                    :text      [:text]
                                                    :int       [:int]
                                                    :bool      [:boolean]
                                                    :float_val [:float]
                                                    :timestamp [:timestamp]
                                                    :date      [:date]
                                                    :time_val  [:time]
                                                    :inactive  [:text])
                                                   {:primary-key [:id]}]]
          ;; This inactive field should not show up
          (t2/update! :model/Field {:table_id table-id, :name "inactive"} {:active false})
          (testing "table actions"
            (let [create-id           "data-grid.row/create"
                  update-id           "data-grid.row/update"
                  delete-id           "data-grid.row/delete"
                  scope               {:table-id table-id}]
              (testing "create"
                (is (=? {:parameters [{:id "id"        :display_name "ID"         :input_type "integer"  :optional false :readonly false}
                                      {:id "text"      :display_name "Text"       :input_type "text"     :optional true  :readonly false}
                                      {:id "int"       :display_name "Int"        :input_type "integer"  :optional true  :readonly false}
                                      {:id "bool"      :display_name "Bool"       :input_type "boolean"  :optional true  :readonly false}
                                      {:id "float_val" :display_name "Float Val"  :input_type "float"    :optional true  :readonly false}
                                      {:id "timestamp" :display_name "Timestamp"  :input_type "datetime" :optional true  :readonly false}
                                      {:id "date"      :display_name "Date"       :input_type "date"     :optional true  :readonly false}
                                      {:id "time_val"  :display_name "Time Val"   :input_type "time"     :optional true  :readonly false}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                              {:scope     scope
                                               :action create-id}))))
              (testing "update"
                (is (=? {:parameters [{:id "id"        :display_name "ID"         :input_type "dropdown" :optional false :readonly true}
                                      {:id "text"      :display_name "Text"       :input_type "text"     :optional true  :readonly false}
                                      {:id "int"       :display_name "Int"        :input_type "integer"  :optional true  :readonly false}
                                      {:id "bool"      :display_name "Bool"       :input_type "boolean"  :optional true  :readonly false}
                                      {:id "float_val" :display_name "Float Val"  :input_type "float"    :optional true  :readonly false}
                                      {:id "timestamp" :display_name "Timestamp"  :input_type "datetime" :optional true  :readonly false}
                                      {:id "date"      :display_name "Date"       :input_type "date"     :optional true  :readonly false}
                                      {:id "time_val"  :display_name "Time Val"   :input_type "time"     :optional true  :readonly false}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                              {:scope     scope
                                               :action update-id}))))
              (testing "delete"
                (is (=? {:parameters [{:id "id" :display_name "ID" :input_type "dropdown" :optional false :readonly true}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                              {:scope     scope
                                               :action delete-id}))))))))
      (testing "Auto incrementing pk"
        (action-v2.tu/with-test-tables! [table-id [(ordered-map
                                                    :id        'auto-inc-type
                                                    :text      [:text]
                                                    :int       [:int]
                                                    :bool      [:boolean]
                                                    :float_val [:float]
                                                    :timestamp [:timestamp]
                                                    :date      [:date]
                                                    :time_val  [:time]
                                                    :inactive  [:text])
                                                   {:primary-key [:id]}]]
          ;; This inactive field should not show up
          (t2/update! :model/Field {:table_id table-id, :name "inactive"} {:active false})
          (testing "table actions"
            (let [create-id           "data-grid.row/create"
                  update-id           "data-grid.row/update"
                  delete-id           "data-grid.row/delete"
                  scope               {:table-id table-id}]
              (testing "create"
                (is (=? {:parameters [{:id "text"      :display_name "Text"       :input_type "text",     :optional true, :readonly false}
                                      {:id "int"       :display_name "Int"        :input_type "integer",  :optional true, :readonly false}
                                      {:id "bool"      :display_name "Bool"       :input_type "boolean",  :optional true, :readonly false}
                                      {:id "float_val" :display_name "Float Val"  :input_type "float",    :optional true, :readonly false}
                                      {:id "timestamp" :display_name "Timestamp"  :input_type "datetime", :optional true, :readonly false}
                                      {:id "date"      :display_name "Date"       :input_type "date",     :optional true, :readonly false}
                                      {:id "time_val"  :display_name "Time Val"   :input_type "time",     :optional true, :readonly false}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                              {:scope     scope
                                               :action create-id}))))
              (testing "update"
                (is (=? {:parameters [{:id "id"        :display_name "ID"         :input_type "dropdown", :optional false, :readonly true}
                                      {:id "text"      :display_name "Text"       :input_type "text",     :optional true, :readonly false}
                                      {:id "int"       :display_name "Int"        :input_type "integer",  :optional true, :readonly false}
                                      {:id "bool"      :display_name "Bool"       :input_type "boolean",  :optional true, :readonly false}
                                      {:id "float_val" :display_name "Float Val"  :input_type "float",    :optional true, :readonly false}
                                      {:id "timestamp" :display_name "Timestamp"  :input_type "datetime", :optional true, :readonly false}
                                      {:id "date"      :display_name "Date"       :input_type "date",     :optional true, :readonly false}
                                      {:id "time_val"  :display_name "Time Val"   :input_type "time",     :optional true, :readonly false}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                              {:scope     scope
                                               :action update-id}))))
              (testing "delete"
                (is (=? {:parameters [{:id "id" :display_name "ID" :input_type "dropdown", :optional false, :readonly true}]}
                        (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                              {:scope     scope
                                               :action delete-id})))))))))))

(deftest execute-form-fk-field-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
    (testing "execute-form sends the FK semantic type, so the form does not offer new values for FK fields"
      (binding [actions.tu/*actions-test-data-tables* #{"people" "products" "orders"}]
        (mt/with-premium-features #{actions-feature-flag}
          (action-v2.tu/with-temp-test-db!
            (let [params-by-id (fn [action]
                                 (->> (mt/user-http-request :crowberto :post 200 api-test/execute-form-url
                                                            {:scope  {:table-id (mt/id :orders)}
                                                             :action action})
                                      :parameters
                                      (into {} (map (juxt :id identity)))))]
              (doseq [action ["data-grid.row/create" "data-grid.row/update"]]
                (testing action
                  (is (=? {(mt/format-name :user_id)    {:input_type "dropdown" :semantic_type "type/FK"}
                           (mt/format-name :product_id) {:input_type "dropdown" :semantic_type "type/FK"}}
                          (params-by-id action))))))))))))

(deftest validate-inputs-api-test
  (testing "Validation via bulk execute endpoint"
    (mt/with-premium-features #{actions-feature-flag}
      (mt/test-drivers (mt/normal-drivers-with-feature :actions/data-editing)
        (action-v2.tu/with-test-tables! [table-id [{:id 'auto-inc-type
                                                    :name [:text :not-null]
                                                    :price [:int]
                                                    :active [:boolean]
                                                    :created_at [:timestamp]}
                                                   {:primary-key [:id]}]]
          (testing "Valid inputs return no errors"
            (let [result (action-v2.tu/create-rows! table-id [{"name"       "Test Product"
                                                               "price"      "123"
                                                               "active"     (if (= driver/*driver* :postgres) "true" "1")
                                                               "created_at" "2024-03-15T14:30:00"}])]
              (is (nil? (:errors result)))
              (is (seq (:outputs result)))))
          (testing "Invalid inputs return validation errors"
            (let [result (action-v2.tu/create-rows! table-id :crowberto 400 [{"name"       "Test Product"
                                                                              "price"      "not-a-number"
                                                                              "active"     "yes"
                                                                              "created_at" "2024-03-15T14:30:00"}])]
              (is (= {table-id [{:price  "Must be an integer"
                                 :active "Must be true, false, 0, or 1"}]} (:errors result)))))
          (testing "Required field validation"
            (let [result (action-v2.tu/create-rows! table-id :crowberto 400 [{"name" nil
                                                                              "price" "123"}])]
              (is (= {table-id [{:name "This field is required"}]} (:errors result)))))
          (testing "Multiple rows with mixed validity"
            (let [result (action-v2.tu/create-rows! table-id :crowberto 400 [{"name"  "Valid Product"
                                                                              "price" "100"}
                                                                             {"name"  "Invalid Product"
                                                                              "price" "abc"}
                                                                             {"name"  nil
                                                                              "price" "200"}])]
              (is (= {table-id [nil
                                {:price "Must be an integer"}
                                {:name  "This field is required"}]} (:errors result))))))))))

(deftest partial-revokes-editing-end-to-end-test
  (testing "a writable MySQL table can be edited end-to-end even when partial_revokes is enabled (metabase#73276)"
    (mt/with-premium-features #{actions-feature-flag}
      (mt/test-driver :mysql
        (when-not (mysql/mariadb? (mt/db))
          (tx/drop-if-exists-and-create-db! driver/*driver* "partial_revokes_edit_test")
          (let [details (tx/dbdef->connection-details :mysql :db {:database-name "partial_revokes_edit_test"})
                spec    (sql-jdbc.conn/connection-details->spec :mysql details)]
            (try
              ;; Two fully-granted tables on a server with partial_revokes ON. Previously, partial_revokes being ON
              ;; disabled the writable check for the *entire* database, so every table -- even genuinely-editable
              ;; ones -- showed up as uneditable. We also revoke INSERT on one table to show that a revoke elsewhere
              ;; in the database no longer drags the others down: writable_table stays editable end-to-end.
              (doseq [stmt ["CREATE TABLE `writable_table` (id INTEGER PRIMARY KEY AUTO_INCREMENT, name VARCHAR(255));"
                            "CREATE TABLE `revoked_table` (id INTEGER PRIMARY KEY AUTO_INCREMENT, name VARCHAR(255));"
                            "CREATE USER 'partial_revokes_edit_user' IDENTIFIED BY 'password';"
                            "GRANT SELECT, INSERT, UPDATE, DELETE ON partial_revokes_edit_test.writable_table TO 'partial_revokes_edit_user'"
                            "GRANT SELECT, INSERT, UPDATE, DELETE ON partial_revokes_edit_test.revoked_table TO 'partial_revokes_edit_user'"]]
                (jdbc/execute! spec stmt))
              (jdbc/execute! spec "SET GLOBAL partial_revokes = ON;")
              (jdbc/execute! spec "REVOKE INSERT ON partial_revokes_edit_test.revoked_table FROM 'partial_revokes_edit_user';")
              (let [user-details (assoc details
                                        :user "partial_revokes_edit_user"
                                        :password "password"
                                        :ssl true
                                        :additional-options "trustServerCertificate=true")]
                (mt/with-temp [:model/Database database {:engine       "mysql"
                                                         :details      user-details
                                                         :dbms_version {:flavor "MySQL"}
                                                         :settings     {:database-enable-table-editing true
                                                                        :database-enable-actions       true}}]
                  (sync/sync-database! (:id database))
                  (let [writable-id (t2/select-one-fn :id :model/Table :db_id (:id database) :name "writable_table")]
                    (testing "the writable table syncs as editable despite the REVOKE on the other table"
                      (is (true? (t2/select-one-fn :is_writable :model/Table :id writable-id))))
                    (testing "rows can actually be inserted through the editing API"
                      (is (=? [{:id 1, :name "Pichu"}]
                              (map :row (:outputs (action-v2.tu/create-rows! writable-id [{:name "Pichu"}])))))
                      (is (= [[1 "Pichu"]]
                             (mt/rows
                              (qp/process-query {:database (:id database)
                                                 :type     :query
                                                 :query    {:source-table writable-id}}))))))))
              (finally
                (jdbc/execute! spec "SET GLOBAL partial_revokes = OFF;")
                (jdbc/execute! spec "DROP USER IF EXISTS 'partial_revokes_edit_user';")))))))))

(deftest partial-revokes-optimistic-edit-fails-at-runtime-test
  (testing "a table that only *looks* editable under a schema-level partial revoke fails at runtime when edited (metabase#73276)"
    (mt/with-premium-features #{actions-feature-flag}
      (mt/test-driver :mysql
        (when-not (mysql/mariadb? (mt/db))
          (tx/drop-if-exists-and-create-db! driver/*driver* "partial_revokes_runtime_test")
          (let [details (tx/dbdef->connection-details :mysql :db {:database-name "partial_revokes_runtime_test"})
                spec    (sql-jdbc.conn/connection-details->spec :mysql details)]
            (try
              ;; Grant DML globally, then partially revoke INSERT at the *schema* level -- the real partial_revokes
              ;; mechanism. SHOW GRANTS then emits a `REVOKE INSERT ON db.* FROM user` line, which we deliberately
              ;; ignore, so the table optimistically syncs as writable even though the user genuinely cannot insert.
              ;; This is the trade-off the fix makes: rather than marking everything uneditable, we let it look
              ;; editable and fail at runtime -- which is exactly what this test pins down.
              (doseq [stmt ["CREATE TABLE `optimistic_table` (id INTEGER PRIMARY KEY AUTO_INCREMENT, name VARCHAR(255));"
                            "CREATE USER 'partial_revokes_runtime_user' IDENTIFIED BY 'password';"
                            "GRANT SELECT, INSERT, UPDATE, DELETE ON *.* TO 'partial_revokes_runtime_user'"]]
                (jdbc/execute! spec stmt))
              (jdbc/execute! spec "SET GLOBAL partial_revokes = ON;")
              (jdbc/execute! spec "REVOKE INSERT ON partial_revokes_runtime_test.* FROM 'partial_revokes_runtime_user';")
              (let [user-details (assoc details
                                        :user "partial_revokes_runtime_user"
                                        :password "password"
                                        :ssl true
                                        :additional-options "trustServerCertificate=true")]
                (mt/with-temp [:model/Database database {:engine       "mysql"
                                                         :details      user-details
                                                         :dbms_version {:flavor "MySQL"}
                                                         :settings     {:database-enable-table-editing true
                                                                        :database-enable-actions       true}}]
                  (sync/sync-database! (:id database))
                  (let [table-id (t2/select-one-fn :id :model/Table :db_id (:id database) :name "optimistic_table")]
                    (testing "the table optimistically syncs as writable (the schema-level REVOKE line is ignored)"
                      (is (true? (t2/select-one-fn :is_writable :model/Table :id table-id))))
                    (testing "but editing it through the API fails at runtime -- no row is actually inserted"
                      ;; We don't assert a specific status code; the point is simply that the edit does not succeed.
                      (let [resp (mt/user-http-request :crowberto :post action-v2.tu/execute-bulk-url
                                                       {:action :data-grid.row/create
                                                        :scope  {:table-id table-id}
                                                        :inputs [{:name "Pichu"}]})]
                        (is (empty? (filter :row (:outputs resp)))
                            "the create must not report a successfully written row")
                        (is (empty? (mt/rows (qp/process-query {:database (:id database)
                                                                :type     :query
                                                                :query    {:source-table table-id}})))
                            "no row may be inserted into a table the user cannot actually write to"))))))
              (finally
                ;; Drop the user *before* disabling partial_revokes: MySQL refuses to turn partial_revokes off while
                ;; any partial-revoke restriction still exists (error 3896), and dropping the user removes its
                ;; restriction. Doing it in the other order leaves the shared server poisoned for later tests.
                (jdbc/execute! spec "DROP USER IF EXISTS 'partial_revokes_runtime_user';")
                (jdbc/execute! spec "SET GLOBAL partial_revokes = OFF;")))))))))
