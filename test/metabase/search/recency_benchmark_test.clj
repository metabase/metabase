(ns metabase.search.recency-benchmark-test
  "Paired appdb search benchmarks against a Git revision."
  (:require
   [clojure.data :as data]
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.test :refer [deftest is]]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.search.appdb.core :as appdb]
   [metabase.search.appdb.index :as index]
   [metabase.search.appdb.scoring :as scoring]
   [metabase.search.config :as config]
   [metabase.search.db :as db]
   [metabase.search.engine :as engine]
   [metabase.search.filter :as search.filter]
   [metabase.search.impl :as impl]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.performance :as perf]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize]))

(defn- revision-functions! [base-ref ns-sym path fn-names]
  (let [{:keys [exit out err]} (shell/sh "git" "show" (str base-ref ":" path))]
    (when-not (zero? exit)
      (throw (ex-info "Cannot read baseline functions" {:base-ref base-ref, :path path, :error err})))
    (into {}
          (keep (fn [form]
                  (when (and (seq? form) (#{'defn 'defn- 'mu/defn} (first form)) (fn-names (second form)))
                    (binding [*ns* (the-ns ns-sym)]
                      ;; Cursor-based revisions used this alias in query-index. Compile them in the current namespace.
                      (let [form          (perf/postwalk #(if (= % 't2.realize/realize) `t2.realize/realize %) form)
                            baseline-name (gensym "benchmark-")
                            baseline-fn   (deref (eval (with-meta (cons (first form) (cons baseline-name (nnext form)))
                                                                  (meta form))))]
                        (ns-unmap *ns* baseline-name)
                        [(keyword (name (second form))) baseline-fn])))))
          (binding [*ns* (the-ns ns-sym)
                    *read-eval* false]
            (read-string (str "(" out ")"))))))

(deftest historical-query-index-realization-test
  (let [source "(defn- query-index [rows] (mapv t2.realize/realize rows))"]
    (mt/with-dynamic-fn-redefs [shell/sh (constantly {:exit 0, :out source})]
      (let [{:keys [query-index]} (revision-functions! "baseline" 'metabase.search.appdb.core
                                                       "src/metabase/search/appdb/core.clj" #{'query-index})]
        (is (= [1 2] (query-index [1 2])))))))

(defn- baseline-functions! [base-ref]
  (merge (revision-functions! base-ref 'metabase.search.appdb.scoring "src/metabase/search/appdb/scoring.clj"
                              #{'base-scorers 'with-scores})
         (revision-functions! base-ref 'metabase.search.appdb.core "src/metabase/search/appdb/core.clj"
                              #{'query-index})
         (revision-functions! base-ref 'metabase.search.db "src/metabase/search/db.clj"
                              #{'scored-search-rows})
         (revision-functions! base-ref 'metabase.search.filter "src/metabase/search/filter.clj"
                              #{'personal-collections-where-clause})))

(defn- with-variant [functions thunk]
  (mt/with-dynamic-fn-redefs [scoring/base-scorers  (:base-scorers functions)
                              scoring/with-scores   (:with-scores functions)
                              appdb/query-index     (:query-index functions)
                              db/scored-search-rows (:scored-search-rows functions)
                              search.filter/personal-collections-where-clause
                              (:personal-collections-where-clause functions)]
    (thunk)))

(defn- summary [samples]
  (let [ordered (vec (sort samples))
        n       (count samples)]
    {:samples n
     :mean-ms (/ (reduce + samples) n)
     :p50-ms  (nth ordered (quot n 2))}))

(defn- search-sample [ctx]
  (let [started  (u/start-timer)
        response (impl/search ctx)]
    {:ms (u/since-ms started), :response response}))

(defn- scored-query
  "The scored search query, without executing it. Throw if no query is captured."
  [ctx scorers]
  (let [index-table (index/active-table)
        captured    (volatile! nil)
        capture     (fn [query-var]
                      (let [execute (or (mt/dynamic-value query-var) (mt/original-fn query-var))]
                        (fn [qry & options]
                          (if (= (:from qry) [[index-table :search_index]])
                            (do (vreset! captured qry) [])
                            (apply execute qry options)))))]
    ;; Index metadata and permission/filter lookups must keep their real results during query construction.
    (mt/with-dynamic-fn-redefs [mdb/query                     (capture #'mdb/query)
                                mdb/streaming-reducible-query (capture #'mdb/streaming-reducible-query)
                                t2/query                      (capture #'t2/query)]
      (db/scored-search-rows index-table ctx (:search-string ctx) scorers))
    (or @captured
        (throw (ex-info "No scored search query was captured" {:candidate-cap config/*db-max-results*})))))

(deftest ^:parallel scored-query-captures-old-and-new-query-paths-test
  (let [index-query  {:select [:index_name], :from [:search_index_metadata]}
        filter-query {:select [:id], :from [:collection]}
        expected     {:select [:legacy_input]
                      :from   [[:search_benchmark :search_index]]
                      :where  [:= :collection_id 37]
                      :limit  37}
        execute      (fn [qry & _options]
                       (condp = qry
                         index-query [{:index_name :search_benchmark}]
                         filter-query [{:id 37}]
                         (throw (ex-info "Search query was executed" {:query qry}))))]
    (doseq [query-fn [(fn [qry] (mdb/query qry :max-rows 37))
                      (fn [qry] (mdb/streaming-reducible-query qry))
                      (fn [qry] (t2/query qry))]]
      (mt/with-dynamic-fn-redefs [index/active-table
                                  (fn [] (:index_name (first (mdb/query index-query))))
                                  db/scored-search-rows
                                  (fn [table & _]
                                    (query-fn (assoc expected
                                                     :from [[table :search_index]]
                                                     :where [:= :collection_id (:id (first (t2/query filter-query)))])))
                                  mdb/query                     execute
                                  mdb/streaming-reducible-query execute
                                  t2/query                      execute]
        (is (= expected (scored-query {} {})))))))

(deftest ^:parallel scored-query-requires-a-search-query-test
  (mt/with-dynamic-fn-redefs [index/active-table    (constantly :search_benchmark)
                              db/scored-search-rows (constantly [])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No scored search query was captured"
                          (scored-query {} {})))))

(defn- query-plan! [ctx file]
  (let [percentiles    (when-not (zero? (:limit-int ctx))
                         (#'appdb/view-count-percentiles config/view-count-scaling-percentile))
        scorers        (scoring/scorers ctx percentiles)
        sql-query      (scored-query ctx scorers)
        [sql & params] (mdb/compile sql-query)
        db-type        (mdb/db-type)
        explain-prefix (case db-type
                         :postgres "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) "
                         :mysql "EXPLAIN FORMAT=JSON "
                         :h2 "EXPLAIN ")
        raw            (val (first (first (t2/query (into [(str explain-prefix sql)] params)))))
        plan           (case db-type
                         :h2 {:plan (str raw)}
                         :postgres (first (json/decode+kw (str raw)))
                         :mysql (json/decode+kw (str raw)))]
    (spit file (json/encode plan))
    (cond-> {:plan-file (str file)}
      (= :postgres db-type) (assoc :execution-ms (get plan (keyword "Execution Time"))))))

(defn- recent-views [cards user-id now]
  (for [model   ["card" "dashboard" "table" "collection" "document"]
        context [:view :selection]
        i       (range 20)]
    {:user_id   user-id
     :model     model
     :model_id  (:id (nth cards i))
     :context   context
     :timestamp (t/minus now (t/hours (+ i (if (= context :view) 36 12))))}))

(defn- with-fixed-now [thunk]
  (if (= :mysql (mdb/db-type))
    ;; Unlike PostgreSQL's transaction clock, MySQL's NOW() advances between statements.
    (try
      (t2/query (str "SET timestamp = " (quot (t/to-millis-from-epoch (t/instant)) 1000)))
      (thunk)
      (finally
        (t2/query "SET timestamp = 0")))
    (thunk)))

(defn- run-scenarios! [functions collection-id output-dir repeats limit warmups]
  (vec
   (for [user [:crowberto :rasta]
         [shape text] [["broad" "ibis"] ["specific" "pipeline"] ["empty" "unmatchedowl"] ["textless" nil]]]
     (mt/with-current-user (mt/user->id user)
       (let [ctx     (impl/search-context {:current-user-id       (mt/user->id user)
                                           :is-superuser?         (= user :crowberto)
                                           :is-impersonated-user? false
                                           :is-sandboxed-user?    false
                                           :is-routed-user?       false
                                           :models               #{"card"}
                                           :search-engine        "appdb"
                                           :search-string        text
                                           :context              :command-palette
                                           :collection           collection-id
                                           :limit                limit})
             samples (atom {:before [], :after []})]
         (doseq [_ (range warmups), variant [:before :after]]
           (with-variant (functions variant) #(impl/search ctx)))
         (doseq [iteration (range repeats)
                 variant   (if (even? iteration) [:before :after] [:after :before])]
           (swap! samples update variant conj (with-variant (functions variant) #(search-sample ctx))))
         (let [before     (mapv :response (:before @samples))
               after      (mapv :response (:after @samples))
               equivalent (= (repeat repeats (first before)) before after)
               result     {:user                 user
                           :shape                shape
                           :rows                 (count (:data (first before)))
                           :total                (:total (first before))
                           :responses-equivalent equivalent
                           :before               (summary (mapv :ms (:before @samples)))
                           :after                (summary (mapv :ms (:after @samples)))
                           :plans
                           (into {}
                                 (for [variant [:before :after]]
                                   [variant
                                    (with-variant
                                      (functions variant)
                                      #(query-plan! ctx (io/file output-dir
                                                                 (str (name user) "-" shape "-"
                                                                      (name variant) ".json"))))]))}]
           (when-not equivalent
             (spit (io/file output-dir (str (name user) "-" shape "-response-diff.edn"))
                   (pr-str (take 2 (data/diff (first before)
                                              (first (remove #(= (first before) %) (concat before after))))))))
           (assert equivalent (str "Search responses changed: " user " " shape))
           result))))))

(defn- seed-cards! [prototype n collection-id now]
  (into []
        (mapcat (partial t2/insert-returning-instances! :model/Card))
        (partition-all
         500
         (for [i (range 1 n)]
           (assoc (select-keys prototype [:dataset_query :database_id :display
                                          :visualization_settings :creator_id :type])
                  :name (str "ibis " (if (zero? (mod i 100)) "pipeline " "revenue ") i)
                  :collection_id collection-id
                  :updated_at (t/minus now (t/minutes i))
                  :view_count (mod i 101))))))

(defn- count-personal-roots [user-ids]
  (mdb/sum-batched mdb/select-partition-size
                   #(t2/count :model/Collection :personal_owner_id [:in %] :location "/")
                   user-ids))

(defn- delete-fixture-ids! [model column ids]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! model column [:in %]) ids))

(deftest fixture-id-batches-test
  (let [ids (vec (range 1 65537))
        counted (atom [])
        deleted (atom [])]
    (mt/with-dynamic-fn-redefs [t2/count (fn [_model _column [_ batch] & _]
                                           (is (<= (count batch) mdb/select-partition-size))
                                           (when (> (count batch) 65535)
                                             (throw (ex-info "Too many JDBC parameters" {})))
                                           (swap! counted into batch)
                                           (count batch))
                                t2/delete! (fn [model column [_ batch]]
                                             (is (<= (count batch) mdb/delete-partition-size))
                                             (when (> (count batch) 65535)
                                               (throw (ex-info "Too many JDBC parameters" {})))
                                             (swap! deleted conj [model column batch])
                                             (count batch))]
      (is (= (count ids) (count-personal-roots ids)))
      (is (= ids @counted))
      (doseq [[model column] [[:model/Collection :personal_owner_id] [:model/User :id] [:model/Collection :id]]]
        (is (= (count ids) (delete-fixture-ids! model column ids)))
        (is (= ids (into [] (mapcat #(nth % 2)) (filter #(= [model column] (subvec % 0 2)) @deleted)))))
      (reset! counted [])
      (reset! deleted [])
      (is (zero? (count-personal-roots [])))
      (is (zero? (delete-fixture-ids! :model/User :id [])))
      (is (empty? @counted))
      (is (empty? @deleted)))))

(defn benchmark!
  "Compare selected appdb query and scoring functions from `base-ref` on a test app DB.
  Accepts `:cards` (default 10000), `:repeats` (default 7), `:warmups` (default 2), and `:output-dir`.
  Optional `:extra-collections`, `:extra-personal-collections`, and `:bookmarks-per-user` default to zero.
  The optional `:limit` defaults to 20; zero measures count-only requests.
  Refreshes PostgreSQL statistics before measurement unless `:analyze?` is false.
  MySQL samples use a fixed session clock."
  [{:keys [base-ref cards extra-collections extra-personal-collections bookmarks-per-user limit repeats warmups
           output-dir analyze?]
    :or   {cards                      10000
           extra-collections          0
           extra-personal-collections 0
           bookmarks-per-user         0
           limit                      20
           repeats                    7
           warmups                    2
           output-dir                 "/tmp/search-recency-benchmark"
           analyze?                   true}}]
  (assert (and base-ref (<= 20 cards) (nat-int? extra-collections) (nat-int? extra-personal-collections)
               (nat-int? bookmarks-per-user) (<= bookmarks-per-user cards) (nat-int? limit)
               (pos? repeats) (nat-int? warmups)))
  (mt/initialize-if-needed! :db :test-users)
  (assert (contains? #{:postgres :mysql :h2} (mdb/db-type)))
  (let [analyze? (and analyze? (= :postgres (mdb/db-type)))]
    (io/make-parents (io/file output-dir "results.edn"))
    (mu/disable-enforcement
      (search.tu/with-temp-index-table
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card prototype {:name          "ibis revenue specimen"
                                              :collection_id collection-id
                                              :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id)
          (let [now            (t/offset-date-time)
                card-rows      (seed-cards! prototype cards collection-id now)
                all-cards      (into [prototype] card-rows)
                functions      {:before (baseline-functions! base-ref)
                                :after  {:base-scorers                      (mt/original-fn #'scoring/base-scorers)
                                         :with-scores                       (mt/original-fn #'scoring/with-scores)
                                         :query-index                       (mt/original-fn #'appdb/query-index)
                                         :scored-search-rows                (mt/original-fn #'db/scored-search-rows)
                                         :personal-collections-where-clause
                                         (mt/original-fn #'search.filter/personal-collections-where-clause)}}
                collection-ids (atom [])
                user-ids       (atom [])
                view-ids       (atom [])
                bookmark-ids   (atom [])]
            (try
              (doseq [batch (partition-all mdb/create-partition-size
                                           (map (fn [i] {:name (str "benchmark extra " i), :location "/"})
                                                (range extra-collections)))]
                (swap! collection-ids into (t2/insert-returning-pks! :model/Collection batch)))
              (when (pos? extra-personal-collections)
                ;; Inactive fixture users add real personal roots without consuming active-user seats.
                (let [suffix (random-uuid)]
                  (doseq [batch (partition-all mdb/create-partition-size
                                               (map (fn [i]
                                                      {:email
                                                       (str "search-benchmark-" suffix "-" i "@example.test")
                                                       :first_name "Benchmark"
                                                       :last_name  (str i)
                                                       :is_active  false})
                                                    (range extra-personal-collections)))]
                    (swap! user-ids into (mapv :id (user/create-users! batch))))
                  (collection/create-personal-collections! @user-ids)
                  (assert (= extra-personal-collections
                             (count-personal-roots @user-ids)))))
              (doseq [user [:crowberto :rasta]]
                (swap! view-ids into (t2/insert-returning-pks! :model/RecentViews
                                                               (recent-views all-cards (mt/user->id user) now))))
              (doseq [user [:crowberto :rasta]
                      batch (partition-all mdb/create-partition-size
                                           (map (fn [card] {:user_id (mt/user->id user), :card_id (:id card)})
                                                (take bookmarks-per-user all-cards)))]
                (swap! bookmark-ids into (t2/insert-returning-pks! :model/CardBookmark batch)))
              (assert (= (* 2 bookmarks-per-user) (count @bookmark-ids)))
              (engine/reindex! :search.engine/appdb {:in-place? true})
              (when analyze?
                (t2/query "ANALYZE"))
              (mt/with-prometheus-system! [_ _system]
                (let [report {:base-ref                   base-ref
                              :app-db-type                (mdb/db-type)
                              :cards                      cards
                              :limit                      limit
                              :bookmarks-per-user         bookmarks-per-user
                              :bookmark-rows              (count @bookmark-ids)
                              :extra-collections          extra-collections
                              :extra-personal-collections extra-personal-collections
                              :personal-root-count        (t2/count :model/Collection
                                                                    {:where [:and [:not= :personal_owner_id nil]
                                                                             [:= :location "/"]]})
                              :repeats                    repeats
                              :warmups                    warmups
                              :analyzed?                  analyze?
                              :view-rows-per-user         200
                              :results                    (with-fixed-now
                                                            #(run-scenarios! functions collection-id output-dir
                                                                             repeats limit warmups))}]
                  (spit (io/file output-dir "results.edn") (pr-str report))
                  report))
              (finally
                (delete-fixture-ids! :model/CardBookmark :id @bookmark-ids)
                (delete-fixture-ids! :model/RecentViews :id @view-ids)
                (t2/delete! :model/Card :collection_id collection-id)
                (delete-fixture-ids! :model/Collection :personal_owner_id @user-ids)
                (delete-fixture-ids! :model/User :id @user-ids)
                (delete-fixture-ids! :model/Collection :id @collection-ids)))))))))
