(ns metabase-enterprise.workspaces.models.workspace-instance-database-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [metabase.app-db.data-source :as mdb.data-source]
   [metabase.app-db.setup :as mdb.setup]
   [metabase.cmd.copy :as copy]
   [metabase.util.encryption-test :as encryption-test]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- h2-data-source []
  (mdb.data-source/raw-connection-string->DataSource
   (format "jdbc:h2:mem:%s;DB_CLOSE_DELAY=-1" (random-uuid))))

(defn- execute! [data-source honeysql]
  (jdbc/execute! {:datasource data-source} (sql/format honeysql {:quoted false})))

(defn- details-by-database
  "`{database-id details}` of the rows of `model` in the app DB of `data-source`."
  [data-source model id-column]
  (into {}
        (map (juxt :id :details))
        (jdbc/query {:datasource data-source}
                    (sql/format {:select [[id-column :id] [[:cast :details :varchar] :details]]
                                 :from   [(t2/table-name model)]
                                 :where  [:in id-column [101 102]]}
                                {:quoted false}))))

(deftest app-db-copy-empties-h2-details-test
  (let [source      (h2-data-source)
        target      (h2-data-source)
        h2-details  "{\"db\":\"mem:warehouse\"}"
        pg-details  "{\"host\":\"localhost\"}"
        worktree-id 100]
    (try
      (mdb.setup/setup-db! :h2 source {:manage-encryption-state? false})
      (execute! source {:insert-into (t2/table-name :model/Database)
                        :columns     [:id :name :engine :details :created_at :updated_at]
                        :values      [[101 "h2 warehouse" "h2" h2-details [:now] [:now]]
                                      [102 "postgres warehouse" "postgres" pg-details [:now] [:now]]]})
      (execute! source {:insert-into (t2/table-name :model/RemoteSyncWorktree)
                        :columns     [:id :branch :created_at :updated_at]
                        :values      [[worktree-id "copied" [:now] [:now]]]})
      (execute! source {:insert-into (t2/table-name :model/WorkspaceInstanceDatabase)
                        :columns     [:database_id :worktree_id :output_schema :details :created_at :updated_at]
                        :values      [[101 worktree-id "WS" h2-details [:now] [:now]]
                                      [102 worktree-id "ws" pg-details [:now] [:now]]]})
      ;; with a key, the copy would encrypt the details it empties
      (encryption-test/with-secret-key nil
        (copy/copy! :h2 source :h2 target))
      (testing "a copy of the app DB empties the details of an H2 Database and keeps those of another engine"
        (is (= {101 "{}" 102 pg-details} (details-by-database target :model/Database :id))))
      (testing "it does the same to the details that a worktree's workspace has for them"
        (is (= {101 "{}" 102 pg-details}
               (details-by-database target :model/WorkspaceInstanceDatabase :database_id))))
      (finally
        (doseq [data-source [source target]]
          (jdbc/execute! {:datasource data-source} ["SHUTDOWN"] {:transaction? false}))))))
