(ns metabase.funnysql.sandbox-row-filters-test
  "The sandbox's prefix and reference row filters, alone and together with an equality filter on the same table."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.funnysql.format :as funnysql.format]
   [metabase.funnysql.sandbox :as sandbox]
   [metabase.test.fixtures :as fixtures]
   [next.jdbc :as jdbc]
   [next.jdbc.result-set :as jdbc.rs]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private prefix "mb__isolation_")

(def ^:private prefix-filter {:column :s, :not-prefix prefix})

(def ^:private option-sets
  "Sandbox options by name: the prefix filter alone, and together with an equality filter on `w`."
  {:prefix   {:row-filters {:sbx_p [prefix-filter]}}
   :combined {:row-filters {:sbx_p [{:column :w, :value 1} prefix-filter]}}})

(def ^:private kept?
  "Whether a row of `sbx_p` passes each option set."
  {:prefix   (fn [{:keys [s]}] (or (nil? s) (not (str/starts-with? s prefix))))
   :combined (fn [{:keys [s w]}] (and (= 1 w) (or (nil? s) (not (str/starts-with? s prefix)))))})

(def ^:private tables
  "`sbx_p` holds a row that only an unescaped `LIKE` would take for the prefix (`_` matches any character), a NULL `s`,
  and prefixed and plain rows of two values of `w`, which defaults to a third. `sbx_q` references it. `sbx_r` is read in
  place of `sbx_p` in the substitution tests: it holds some ids of `sbx_p` with other schemas."
  [{:table   :sbx_p
    :columns [[:id :integer :primary-key] [:w :integer [:default 9]] [:s [:varchar 64]] [:x :integer]]
    :rows    [[1 1 "public" 10] [2 1 "mb__isolation_x" 20] [3 1 nil 30] [4 1 "mbXXisolationYx" 40]
              [5 2 "public" 50] [6 2 "mb__isolation_y" 60]]}
   {:table   :sbx_q
    :columns [[:id :integer] [:p_id :integer]]
    :rows    [[1 1] [2 2] [3 3] [4 6]]}
   {:table   :sbx_r
    :columns [[:id :integer] [:s [:varchar 64]]]
    :rows    [[1 "public"] [2 "public"] [3 "mb__isolation_z"]]}])

(defn- subquery [q] (vary-meta q assoc :allow-subquery true))

(defn- run-query [conn query]
  (jdbc/execute! conn (funnysql.format/format query (mdb/db-type)) {:builder-fn jdbc.rs/as-unqualified-lower-maps}))

(defn- do-with-tables!
  "Call `f` with a connection to the app DB holding the filled [[tables]], dropping them after."
  [f]
  (t2/with-connection [^java.sql.Connection conn]
    (doseq [{:keys [table columns rows]} tables]
      (run-query conn {:drop-table [:if-exists table]})
      (run-query conn {:create-table table, :with-columns columns})
      (run-query conn {:insert-into table, :columns (mapv first columns), :values rows}))
    (try
      (f conn)
      (finally
        (doseq [{:keys [table]} tables]
          (run-query conn {:drop-table [:if-exists table]}))))))

(defn- rolled-back
  "The value of `f` called with a transaction on `conn` that is rolled back after."
  [conn f]
  (jdbc/with-transaction [tx conn {:rollback-only true}]
    (f tx)))

(defn- normalized [rows] (if (sequential? rows) (sort-by pr-str rows) rows))

(defn- sandboxed [option-set query]
  (sandbox/sandbox-query (mdb/db-type) query (option-sets option-set)))

(defn- delete-other-rows!
  "Delete the rows of `sbx_p` that `option-set` leaves out, read in Clojure."
  [tx option-set]
  (let [ids (into [] (comp (remove (kept? option-set)) (map :id)) (run-query tx {:select [:*], :from [:sbx_p]}))]
    (run-query tx {:delete-from :sbx_p, :where [:in :id ids]})))

(defn- read-results!
  "`[sandboxed expected]` results of `query`: through the sandbox on every row, and as it is on the kept rows only."
  [conn option-set query]
  [(normalized (rolled-back conn #(run-query % (sandboxed option-set query))))
   (normalized (rolled-back conn (fn [tx] (delete-other-rows! tx option-set) (run-query tx query))))])

(defn- p-rows [tx] (sort-by :id (run-query tx {:select [:*], :from [:sbx_p]})))

(defn- write-results!
  "`[sandboxed expected]` rows of `sbx_p` after `query`: through the sandbox on every row, and as it is on the kept
  rows with the other rows put back as they were."
  [conn option-set query]
  (let [others (remove (kept? option-set) (p-rows conn))]
    [(rolled-back conn (fn [tx] (run-query tx (sandboxed option-set query)) (p-rows tx)))
     (rolled-back conn (fn [tx]
                         (delete-other-rows! tx option-set)
                         (run-query tx query)
                         (sort-by :id (concat (p-rows tx) others))))]))

(deftest prefix-filter-reads-test
  (do-with-tables!
   (fn [conn]
     (doseq [option-set [:prefix :combined]]
       (testing option-set
         (is (= ({:prefix [1 3 4 5], :combined [1 3 4]} option-set)
                (sort (map :id (run-query conn (sandboxed option-set {:select [:id], :from [:sbx_p]})))))
             "keeps NULL, the unescaped look-alike, and only the rows without the prefix")
         (are [query] (apply = (read-results! conn option-set query))
           {:select [:*], :from [:sbx_p]}
           {:select [:t.id], :from [[:sbx_p :t]], :where [:> :t.x 15]}
           {:select [:sbx_q.id [:sbx_p.id :p]], :from [:sbx_q], :join [:sbx_p [:= :sbx_p.id :sbx_q.p_id]]}
           {:select [:sbx_q.id [:sbx_p.id :p]], :from [:sbx_q], :left-join [:sbx_p [:= :sbx_p.id :sbx_q.p_id]]}
           {:select [[:sbx_q.id :q] :sbx_p.id], :from [:sbx_q], :right-join [:sbx_p [:= :sbx_p.id :sbx_q.p_id]]}
           {:select [:id], :from [:sbx_q], :where [:in :p_id (subquery {:select [:id], :from [:sbx_p]})]}
           {:select [:id], :from [:sbx_q]
            :where  [:exists (subquery {:select [1], :from [:sbx_p], :where [:= :sbx_p.id :sbx_q.p_id]})]}
           {:select [:s.id], :from [[(subquery {:select [:id], :from [:sbx_p]}) :s]]}
           {:with [[:c (subquery {:select [:id], :from [:sbx_p]})]], :select [:id], :from [:c]}
           {:union [(subquery {:select [:id], :from [:sbx_p]}) (subquery {:select [:id], :from [:sbx_q]})]}
           {:union-all [(subquery {:select [:id], :from [:sbx_p]}) (subquery {:select [:p_id], :from [:sbx_q]})]}
           {:select [[[:count :*] :n]], :from [:sbx_p]}
           {:select [:id], :from [:sbx_p], :for :update}))))))

(deftest prefix-filter-writes-test
  (do-with-tables!
   (fn [conn]
     (doseq [option-set [:prefix :combined]]
       (testing option-set
         (are [query] (apply = (write-results! conn option-set query))
           {:update :sbx_p, :set {:x [:+ :x 1]}}
           {:update :sbx_p, :set {:x 0}, :where [:in :id (subquery {:select [:p_id], :from [:sbx_q]})]}
           {:delete-from :sbx_p}
           {:delete-from :sbx_p, :where [:> :x 15]})
         (testing "an INSERT of a prefixed row goes in, and gets the value of the equality filter only"
           (is (= {:id 7, :w ({:prefix 9, :combined 1} option-set), :s "mb__isolation_z", :x 70}
                  (rolled-back conn (fn [tx]
                                      (run-query tx (sandboxed option-set {:insert-into :sbx_p
                                                                           :values      [{:id 7, :s "mb__isolation_z", :x 70}]}))
                                      (last (p-rows tx))))))))))))

(deftest prefix-filter-upsert-leaves-hidden-rows-test
  (testing "an upsert that conflicts with a hidden row leaves it as it is"
    (do-with-tables!
     (fn [conn]
       (doseq [option-set [:prefix :combined]]
         (testing option-set
           (is (= [{:id 1, :x 99} {:id 2, :x 20}]
                  (rolled-back conn
                               (fn [tx]
                                 (run-query tx (sandboxed option-set
                                                          (case (mdb/db-type)
                                                            :postgres {:insert-into   :sbx_p, :values [{:id 1, :w 1, :x 99} {:id 2, :w 1, :x 99}]
                                                                       :on-conflict   [:id], :do-update-set {:x :excluded.x}}
                                                            :mysql    {:insert-into   :sbx_p, :values [{:id 1, :w 1, :x 99} {:id 2, :w 1, :x 99}]
                                                                       :on-duplicate-key-update {:x [:values :x]}}
                                                            :h2       {:merge-into        [:sbx_p :t]
                                                                       :using             [(subquery {:select [:id [[:inline 99] :x]]
                                                                                                      :from   [:sbx_q]
                                                                                                      :where  [:in :id [1 2]]})
                                                                                           :src]
                                                                       :on                [:= :t.id :src.id]
                                                                       :when-matched-update-set {:x :src.x}})))
                                 (mapv #(select-keys % [:id :x]) (take 2 (p-rows tx)))))))))))))

(deftest ^:parallel key-merge-refused-for-other-filters-test
  (testing "a MERGE with only KEY columns can't keep a hidden row as it is, so a table with a prefix filter refuses it"
    (doseq [option-set [:prefix :combined]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"MERGE"
                            (sandbox/sandbox-query :h2 {:merge-into :sbx_p, :key [:id], :columns [:id :x], :values [[1 99]]}
                                                   (option-sets option-set)))))))

(deftest ^:parallel prefix-filter-sql-test
  (testing "the prefix filter escapes `_` and keeps NULL on every engine, and never adds `+ 0`"
    (doseq [engine [:h2 :postgres :mysql]]
      (let [[sql & params] (funnysql.format/format (sandbox/sandbox-query engine {:delete-from :sbx_p} (option-sets :prefix)) engine)]
        (is (str/includes? sql "IS NULL"))
        (is (str/includes? sql "ESCAPE"))
        (is (not (str/includes? sql "+ 0")))
        (is (= ["mb!_!_isolation!_%"] params))))))

(def ^:private reference-options
  "The prefix filter on `sbx_p`, and `sbx_q` keeping the rows that reference a kept row of `sbx_p`."
  {:row-filters {:sbx_p [prefix-filter]
                 :sbx_q [{:column :p_id, :references :sbx_p}]}})

(defn- q-ids-after
  "The ids of `sbx_q` after `query`, in a transaction on `conn` that is rolled back."
  [conn query]
  (sort (map :id (rolled-back conn (fn [tx] (run-query tx query) (run-query tx {:select [:id], :from [:sbx_q]}))))))

(deftest reference-filter-test
  (do-with-tables!
   (fn [conn]
     (let [run #(normalized (rolled-back conn (fn [tx] (run-query tx (sandbox/sandbox-query (mdb/db-type) %1 %2)))))]
       (testing "reads keep the rows that reference a kept row: sbx_q 2 and 4 reference prefixed rows"
         (is (= [{:id 1} {:id 3}] (run {:select [:id], :from [:sbx_q]} reference-options)))
         (is (= [{:id 1}] (run {:select [:sbx_q.id], :from [:sbx_q], :join [:sbx_p [:= :sbx_p.id :sbx_q.p_id]]
                                :where [:= :sbx_p.s "public"]}
                               reference-options)))
         (is (= [{:id 1} {:id 3}] (run {:select [:q.id], :from [[:sbx_q :q]], :where [:> :q.id 0]} reference-options))))
       (testing "every filter of the referenced table holds: sbx_q references no row of w 2 without the prefix"
         (is (= []
                (run {:select [:id], :from [:sbx_q]}
                     (assoc-in reference-options [:row-filters :sbx_p] [{:column :w, :value 2} prefix-filter])))))
       (testing "the referenced table is read through its substitution and the substitute's filters"
         (is (= [{:id 1} {:id 2}]
                (run {:select [:id], :from [:sbx_q]}
                     {:table-substitutions {:sbx_p :sbx_r}
                      :row-filters         {:sbx_r [prefix-filter]
                                            :sbx_q [{:column :p_id, :references :sbx_p}]}}))))
       (testing "UPDATE and DELETE leave the rows that reference a hidden row"
         (is (= [2 4] (q-ids-after conn (sandbox/sandbox-query (mdb/db-type) {:delete-from :sbx_q} reference-options))))
         (is (= [{:id 1, :p_id 1} {:id 2, :p_id 2} {:id 3, :p_id 1} {:id 4, :p_id 6}]
                (rolled-back conn (fn [tx]
                                    (run-query tx (sandbox/sandbox-query (mdb/db-type) {:update :sbx_q, :set {:p_id 1}}
                                                                         reference-options))
                                    (sort-by :id (run-query tx {:select [:*], :from [:sbx_q]})))))))
       (testing "an INSERT of a row that references a hidden row goes in, and gets no value"
         (is (= [1 2 3 4 5] (q-ids-after conn (sandbox/sandbox-query (mdb/db-type) {:insert-into :sbx_q, :values [{:id 5, :p_id 2}]}
                                                                     reference-options)))))))))

(deftest ^:parallel reference-filter-sql-test
  (testing "the reference filter reads the referenced table through a correlated EXISTS"
    (let [[sql] (funnysql.format/format (sandbox/sandbox-query :postgres {:select [:id], :from [:sbx_q]} reference-options)
                                        :postgres)]
      (is (re-find #"(?i)EXISTS \(SELECT 1 FROM \"?sbx_p\"? AS \"?sandbox_ref\"?" sql))
      (is (re-find #"(?i)\"?sandbox_ref\"?\.\"?id\"? = \"?sbx_q\"?\.\"?p_id\"?" sql)))))
