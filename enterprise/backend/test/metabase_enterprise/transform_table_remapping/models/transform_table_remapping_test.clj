(ns metabase-enterprise.transform-table-remapping.models.transform-table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transform-table-remapping.models.transform-table-remapping :as transform-table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- row [& {:as overrides}]
  (merge {:database_id     (mt/id)
          :from_schema     "PUBLIC"
          :from_table_name "VENUES"
          :to_schema       "PUBLIC"
          :to_table_name   "CATEGORIES"}
         overrides))

(deftest ^:synchronized refused-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (mt/with-temp [:model/TransformTableRemapping _ (row)
                     :model/Database {mongo-id :id} {:engine :mongo}
                     :model/Database {mysql-id :id} {:engine :mysql}]
        (are [message overrides] (= message
                                    (try
                                      (transform-table-remapping/create-transform-table-remappings!
                                       [(merge (row) overrides)])
                                      (catch clojure.lang.ExceptionInfo e
                                        (ex-message e))))
          "A table can't replace itself."
          {:from_table_name "USERS" :to_table_name "USERS"}

          "PUBLIC.VENUES can have only one remapping."
          {:to_table_name "USERS"}

          (str "PUBLIC.CATEGORIES is the replacement of another table, so it can't have a replacement too. "
               "Choose another table.")
          {:from_table_name "CATEGORIES" :to_table_name "USERS"}

          "PUBLIC.VENUES has a remapping, so it can't replace another table."
          {:from_table_name "USERS" :to_table_name "VENUES"}

          "PUBLIC.CATEGORIES is the replacement of another table already."
          {:from_table_name "USERS"}

          "USERS has no schema, and table remapping needs one. Choose a schema for it."
          {:from_table_name "USERS" :from_schema nil}

          "Tables can only be remapped in a database with schemas."
          {:database_id mysql-id}

          "Tables can only be remapped in a SQL database."
          {:database_id mongo-id})
        (testing "with a replacement name that has other characters than ASCII letters, digits and underscores"
          (doseq [table-name ["my table" "a\"b" "größe" "a.b"]]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid input"
                                  (transform-table-remapping/create-transform-table-remappings!
                                   [(row :from_table_name "USERS" :to_table_name table-name)])))))
        (testing "in a database with routing"
          (mt/with-temp [:model/DatabaseRouter _ {:database_id (mt/id) :user_attribute "db"}]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"doesn't work with database routing"
                                  (transform-table-remapping/create-transform-table-remappings!
                                   [(row :from_table_name "USERS")])))))))))

(deftest ^:synchronized several-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (mt/with-temp [:model/Database {other-id :id} {:engine :h2}]
        (are [message rows] (thrown-with-msg? clojure.lang.ExceptionInfo message
                                              (transform-table-remapping/create-transform-table-remappings! rows))
          #"PUBLIC.VENUES can have only one remapping"
          [(row) (row :to_table_name "USERS")]

          #"PUBLIC.CATEGORIES has a remapping, so it can't replace another table"
          [(row) (row :from_table_name "CATEGORIES" :to_table_name "USERS")]

          #"USERS has no schema"
          [(row) (row :from_table_name "USERS" :from_schema nil)])
        (is (= 0 (t2/count :model/TransformTableRemapping)))
        (testing "the same names in two databases are different tables"
          (is (=? [{:database_id (mt/id)} {:database_id other-id}]
                  (transform-table-remapping/create-transform-table-remappings!
                   [(row) (row :database_id other-id)]))))))))

(deftest ^:synchronized statements-do-not-grow-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (letfn [(rows [n]
                (for [i (range n)]
                  (row :from_table_name (str "ORIGINAL_" i) :to_table_name (str "REPLACEMENT_" i))))
              (statements [n]
                (let [rows (vec (rows n))
                      ids  (atom nil)]
                  [(events.tu/statement-count!
                    #(reset! ids (map :id (transform-table-remapping/create-transform-table-remappings! rows))))
                   (events.tu/statement-count!
                    #(doall (t2/hydrate (t2/select :model/TransformTableRemapping :id [:in @ids]) :creator)))
                   (events.tu/statement-count! #(transform-table-remapping/delete-transform-table-remappings! @ids))]))]
        (statements 1)
        (is (= (statements 2) (statements 20)))))))
