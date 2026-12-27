(ns metabase-enterprise.table-remapping.models.table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.table-remapping.models.table-remapping :as table-remapping]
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

(deftest ^:synchronized default-worktree-has-no-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (mt/with-temp [:model/TableRemapping _ (row)]
        (mdb/with-default-worktree-scope
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tables can only be remapped in a worktree"
                                (t2/insert! :model/TableRemapping (row))))
          (is (not (t2/exists? :model/TableRemapping))))))))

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
                    #(reset! ids (map :id (table-remapping/create-table-remappings! rows))))
                   (events.tu/statement-count!
                    #(doall (t2/hydrate (t2/select :model/TableRemapping :id [:in @ids]) :creator)))
                   (events.tu/statement-count! #(table-remapping/delete-table-remappings! @ids))]))]
        (statements 1)
        (is (= (statements 2) (statements 20)))))))
