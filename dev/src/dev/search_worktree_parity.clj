(ns dev.search-worktree-parity
  "Compare appdb search in the default worktree with appdb search in a remote sync worktree that holds a copy of
  the default worktree's content.
  [[run-parity!]] runs 50 queries in each, over all models and over Tables alone, and reports how often the top 10
  match, in which order, and the median and p90 times of each, with in-place search in the worktree for reference.
  It creates its content in the app DB and does not remove it, so run it on a throwaway app DB, for example on
  Postgres, where text scores from two indexes compare:

    (metabase.test.initialize/initialize-if-needed! :db :test-users)
    (run-parity! :n-tables 20000)"
  (:require
   [clojure.string :as str]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.core :as search]
   [metabase.search.impl :as search.impl]
   [metabase.test :as mt]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp]))

(set! *warn-on-reflection* true)

(def ^:private words
  (str/split "revenue orders customers churn monthly active users invoice product category region sales pipeline forecast cohort retention funnel signup conversion marketing campaign spend margin inventory supplier shipment delivery latency error rate weekly quarterly annual target growth subscription plan trial upgrade downgrade refund support ticket satisfaction score account owner territory finance budget headcount hiring payroll vendor contract renewal discount pricing" #"\s+"))

(defn- rng-words [^java.util.Random r n] (str/join " " (repeatedly n #(nth words (.nextInt r (count words))))))

(defn- rand-nth* [^java.util.Random r xs] (nth xs (.nextInt r (count xs))))

(defn- spec
  "The content to create, the same in main and in the worktree."
  [seed]
  (let [r (java.util.Random. seed)
        view-count #(long (Math/floor (/ 1000.0 (Math/pow (inc (.nextInt r 1000)) 0.8))))]
    {:collections (vec (for [i (range 60)]  {:name (str (rng-words r 2) " c" i) :description (rng-words r 10)}))
     :dashboards  (vec (for [i (range 150)] {:name (str (rng-words r 3) " d" i) :description (rng-words r 12) :view_count (view-count)}))
     :cards       (vec (for [i (range 800)] {:name (str (rng-words r 3) " q" i) :description (rng-words r 15) :view_count (view-count)
                                             :type (rand-nth* r [:question :question :question :model :metric])}))}))

(defn- create-content! [{:keys [collections dashboards cards]}]
  (doseq [c collections] (t2/insert! :model/Collection (merge (t2.with-temp/with-temp-defaults :model/Collection) c)))
  (doseq [d dashboards] (t2/insert! :model/Dashboard (merge (t2.with-temp/with-temp-defaults :model/Dashboard) d)))
  (doseq [c cards] (t2/insert! :model/Card (merge (t2.with-temp/with-temp-defaults :model/Card) c))))

(defn- create-tables! [seed n]
  (let [r     (java.util.Random. (inc seed))
        db-id (t2/insert-returning-pk! :model/Database {:name "Parity warehouse" :engine "h2" :details {}})]
    (vec (for [i (range n)]
           (t2/insert-returning-pk! :model/Table {:db_id db-id :name (str (str/replace (rng-words r 2) " " "_") "_" i)
                                                  :display_name (str (rng-words r 2) " t" i) :description (rng-words r 8)
                                                  :active true})))))

(def ^:private queries
  (vec (concat (take 30 words)
               ["monthly revenue" "active users" "churn rate" "sales pipeline" "support ticket" "renewal discount"
                "customer retention" "marketing spend" "q12" "d4" "rev" "subscr" "pay" "quarterly target growth"
                "invoice refund" "error latency" "headcount hiring" "vendor contract" "product category region"
                "trial upgrade"])))

(def ^:private all-models #{"card" "dataset" "metric" "dashboard" "collection" "table" "database"})

(defn- search-ctx [q engine models]
  (search.impl/search-context {:search-string         q
                               :search-engine         engine
                               :archived?             false
                               :models                models
                               :limit-int             10
                               :current-user-id       (mt/user->id :crowberto)
                               :is-superuser?         true
                               :is-impersonated-user? false
                               :is-sandboxed-user?    false
                               :is-routed-user?       false}))

(defn- run-query [q engine models]
  (mt/with-current-user (mt/user->id :crowberto)
    (let [t0  (System/nanoTime)
          res (:data (search.impl/search (search-ctx q engine models)))]
      {:ms   (/ (- (System/nanoTime) t0) 1e6)
       :hits (mapv (juxt :model :name) (take 10 res))})))

(defn- timed
  "The hits of the last of `reps` runs of the query `q`, after a warm-up, and their median time."
  [q engine models reps]
  (run-query q engine models)
  (let [rs (vec (repeatedly reps #(run-query q engine models)))]
    {:hits (:hits (peek rs))
     :ms   (nth (sort (map :ms rs)) (quot reps 2))}))

(defn- pct [xs p]
  (let [s (vec (sort xs))]
    (when (seq s)
      (nth s (min (dec (count s)) (int (* p (count s))))))))

(defn- compare-query
  "Run the query `q` in the default worktree and in the worktree with id `wt`, on appdb in both and in-place in the
  worktree."
  [wt models reps q]
  (let [main    (timed q "appdb" models reps)
        wt-a    (mdb/with-worktree-scope wt (timed q "appdb" models reps))
        wt-ip   (mdb/with-worktree-scope wt (timed q "in-place" models reps))
        overlap (fn [a b] (count (filter (set (:hits a)) (:hits b))))]
    {:q               q
     :same-order?     (= (:hits main) (:hits wt-a))
     :overlap         (overlap main wt-a)
     :n               (count (:hits main))
     :inplace-overlap (overlap main wt-ip)
     :main-ms         (:ms main)
     :wt-ms           (:ms wt-a)
     :inplace-ms      (:ms wt-ip)
     :main            (:hits main)
     :wt              (:hits wt-a)}))

(defn- report
  "Summarize the comparisons `rows` of the queries run in the worktree with id `wt`."
  [wt rows]
  (let [hits (max 1 (reduce + (map :n rows)))]
    {:queries         (count rows)
     :same-order      (count (filter :same-order? rows))
     :same-set        (count (filter #(= (:overlap %) (:n %)) rows))
     :mean-overlap    (double (/ (reduce + (map :overlap rows)) hits))
     :inplace-overlap (double (/ (reduce + (map :inplace-overlap rows)) hits))
     :ms              (into {} (for [k [:main-ms :wt-ms :inplace-ms]]
                                 [k {:p50 (pct (map k rows) 0.5)
                                     :p90 (pct (map k rows) 0.9)}]))
     :index-rows      {:main     (t2/count (mdb/with-default-worktree-scope (search.index/active-table)))
                       :worktree (t2/count (mdb/with-worktree-scope wt (search.index/active-table)))}
     :differing       (vec (for [r rows :when (not (:same-order? r))]
                             (select-keys r [:q :main :wt])))}))

(defn run-parity!
  "Create the content, copy it into a new worktree with a settings row for every tenth Table, and compare the searches.
  Each query runs `reps` times after a warm-up, and reports its median time.
  Deletes the worktree and its index when done."
  [& {:keys [reps n-tables] :or {reps 5 n-tables 300}}]
  (search.index/ensure-ready!)
  (let [content (spec 42)
        tables  (create-tables! 42 n-tables)]
    (create-content! content)
    @(search/reindex! {:async? false})
    (let [wt (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str "parity-" (random-uuid))})]
      (try
        (mdb/with-worktree-scope wt
          (create-content! content)
          ;; a tenth of the tables get a settings row in the worktree, which copies their documents into its index
          (doseq [t (take-nth 10 tables)]
            (t2/insert! :model/TableUserSettings {:table_id t}))
          (let [t0 (System/nanoTime)]
            (search/build-worktree-index!)
            (println "worktree build ms" (/ (- (System/nanoTime) t0) 1e6))))
        (into {} (for [[label models] {:all all-models, :tables #{"table" "database"}}]
                   [label (report wt (mapv (partial compare-query wt models reps) queries))]))
        (finally
          (t2/delete! :model/RemoteSyncWorktree :id wt)
          (search.index/delete-obsolete-tables!))))))
