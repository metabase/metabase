(ns metabase.settings.models.setting.after-commit-test
  "Settings written inside a transaction reach the shared cache only when it commits, all at once."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.settings.db :as settings.db]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.settings.models.setting.cache-test :as cache-test]
   [metabase.sso.settings]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent.atomic AtomicLong)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:private changes (atom []))

(defn- record-change! [old new]
  (swap! changes conj [old new]))

(defsetting after-commit-a "a" :type :string :encryption :no
            :on-change (fn [old new]
                         ;; a handler may query the app DB, which an after-commit callback may not
                         (assert (not (mdb/in-transaction?)))
                         (t2/count :setting)
                         (record-change! old new)))
(defsetting after-commit-b "b" :type :string :encryption :no)
(defsetting after-commit-n "n" :type :integer :encryption :no)
(defsetting after-commit-renamed "renamed" :type :string :encryption :no :deprecated-name :after-commit-former)

(def ^:private slow-changes (atom []))
(def ^:private slow-gate (atom nil))

(defsetting after-commit-slow "slow" :type :string :encryption :no
            :on-change (fn [_old new]
                         (when (= new "first")
                           (deref @slow-gate 10000 nil))
                         (swap! slow-changes conj new)))

(defn- ab [] [(after-commit-a) (after-commit-b)])

(defn- await-changes
  "The changes the handler saw. Handlers run on another thread after a commit."
  [n]
  (tu/poll-until 5000 (when (>= (count @changes) n) @changes)))

(defmacro ^:private with-ab [& body]
  `(mt/discard-setting-changes [~'after-commit-a ~'after-commit-b ~'after-commit-n]
     (setting/set-many! {:after-commit-a "old" :after-commit-b "old"})
     (is (await-for 5000 (:handlers (setting.cache/current-state))))
     ;; The commit made a check due. Do it now, so that no other thread's check reloads the cache during the test.
     (setting.cache/force-restore-cache!)
     (reset! changes [])
     ~@body))

(deftest shared-transaction-view-test
  (with-ab
    (t2/with-transaction [_conn]
      (let [a (future (after-commit-a! "one"))
            b (future (after-commit-b! "two"))]
        (is (= ["one" "two"] [@a @b] (ab)))))))

(deftest write-after-concurrent-insert-test
  (with-ab
    (after-commit-b! nil)
    (t2/with-transaction [_conn]
      (after-commit-a! "mine")
      (is (= :inserted (tu/on-other-thread #(do (t2/insert! :model/Setting {:key "after-commit-b" :value "theirs"})
                                                :inserted))))
      (after-commit-b! "mine"))
    (is (= ["mine" "mine"] (mapv settings.db/setting-value ["after-commit-a" "after-commit-b"])))))

(deftest reload-while-handler-pending-test
  (with-ab
    (let [handlers (:handlers (setting.cache/current-state))
          release  (promise)]
      (send-off handlers (fn [_] (deref release 10000 nil)))
      (try
        (setting/set-many! {:after-commit-a "first"})
        (t2/update! :model/Setting :key "after-commit-a" {:value "second"})
        (t2/with-transaction [_conn]
          (setting.cache/restore-cache!)
          (is (empty? @changes))
          (deliver release true)
          (is (= [["old" "first"] ["first" "second"]] (await-changes 2))))
        (finally
          (deliver release true))))))

(deftest commit-while-reload-handler-runs-test
  (with-ab
    (let [started (promise)
          release (promise)
          record! (mt/original-fn #'record-change!)]
      (t2/update! :model/Setting :key "after-commit-a" {:value "first"})
      (let [reload (future
                     (mt/with-dynamic-fn-redefs [record-change! (fn [old new]
                                                                  (deliver started true)
                                                                  (deref release 10000 nil)
                                                                  (record! old new))]
                       (setting.cache/restore-cache!)))]
        (try
          (is (true? (deref started 5000 false)))
          (setting/set-many! {:after-commit-a "second"})
          (is (not (await-for 200 (:handlers (setting.cache/current-state)))))
          (is (empty? @changes))
          (finally
            (deliver release true)))
        @reload
        (is (= [["old" "first"] ["first" "second"]] (await-changes 2)))))))

(deftest reload-after-transaction-ended-test
  (let [txn (t2/with-transaction [_conn nil {:rollback-only true}]
              (mdb/transaction-state))]
    (mt/with-dynamic-fn-redefs [settings.db/setting-values-by-key
                                (fn [] (throw (ex-info "transaction ended" {})))]
      (is (= :not-checked (setting.cache/restore-cache! (setting.cache/current-state) txn))))))

(deftest refresh-inherited-after-rollback-test
  (let [refresh (t2/with-transaction [_conn nil {:rollback-only true}]
                  (bound-fn []
                    [(setting.cache/restore-cache!) (setting.cache/force-restore-cache!)]))]
    (is (= [:not-checked :not-checked] (refresh)))))

(deftest rollback-during-marker-read-test
  (with-ab
    (let [started (promise)
          resume  (promise)
          check   (t2/with-transaction [_conn nil {:rollback-only true}]
                    (let [result (future
                                   (mt/with-dynamic-fn-redefs [setting.cache/stored-marker
                                                               (fn []
                                                                 (deliver started true)
                                                                 (deref resume 10000 nil)
                                                                 "changed")
                                                               settings.db/setting-values-by-key
                                                               (fn [] (throw (ex-info "transaction ended" {})))]
                                     (setting.cache/force-restore-cache!)))]
                      (is (true? (deref started 5000 false)))
                      result))]
      (deliver resume true)
      (is (= :not-checked (deref check 5000 ::timeout))))))

(deftest rollback-during-reload-test
  (with-ab
    (let [loaded  (promise)
          resume  (promise)
          checks  (atom 0)
          select! (mt/original-fn #'settings.db/setting-values-by-key)
          reload  (t2/with-transaction [_conn nil {:rollback-only true}]
                    (after-commit-a! "private")
                    (let [result (future
                                   (mt/with-dynamic-fn-redefs [setting.cache/stored-marker
                                                               (fn [] (swap! checks inc) "changed")
                                                               settings.db/setting-values-by-key
                                                               (fn []
                                                                 (let [values (select!)]
                                                                   (deliver loaded (get values "after-commit-a"))
                                                                   (deref resume 10000 nil)
                                                                   values))]
                                     (setting.cache/force-restore-cache!)))]
                      (is (= "private" (deref loaded 5000 ::timeout)))
                      result))]
      (deliver resume true)
      (is (= :not-checked (deref reload 5000 ::timeout)))
      (is (= 1 @checks) "do not retry on a connection returned to the pool")
      (is (= "old" (get (setting.cache/cache) "after-commit-a")))
      (is (empty? @changes)))))

(deftest commit-during-reload-handler-test
  (with-ab
    (let [state (setting.cache/current-state)]
      (t2/update! :model/Setting :key "after-commit-a" {:value "latest"})
      (setting.cache/update-cache! setting.cache/settings-last-updated-key "stale")
      (mt/with-dynamic-fn-redefs [record-change! (fn [_ new]
                                                   (when (= "latest" new)
                                                     (#'setting.cache/publish! state {"after-commit-a" "earlier"})))]
        (is (= :reloaded (setting.cache/force-restore-cache!))))
      (is (= "earlier" (get (setting.cache/cache) "after-commit-a")))
      (is (= "latest" (after-commit-a))))))

(deftest stale-forced-reload-test
  (with-ab
    (let [select! (mt/original-fn #'settings.db/setting-values-by-key)
          state   (setting.cache/current-state)
          before  @(:last-success state)
          clock   ^AtomicLong (:last-update-check state)
          ;; recent, so that no other thread's check is due
          checked (System/nanoTime)]
      (t2/update! :model/Setting :key "after-commit-b" {:value "remote"})
      (setting.cache/update-cache! setting.cache/settings-last-updated-key "stale")
      (.set clock checked)
      (mt/with-dynamic-fn-redefs [settings.db/setting-values-by-key
                                  (fn []
                                    (let [values (select!)]
                                      (setting.cache/update-cache! "after-commit-b" "intervening")
                                      values))]
        (is (= :not-checked (setting.cache/force-restore-cache!))))
      (is (= before @(:last-success state)))
      (is (= checked (.get clock)) "an obsolete reload doesn't count as a check")
      (is (= "intervening" (get (setting.cache/cache) "after-commit-b")))
      (is (= :reloaded (setting.cache/force-restore-cache!)))
      (is (= "remote" (after-commit-b))))))

(deftest overlapping-direct-writes-make-a-check-due-test
  (testing "when another write makes this write's reload obsolete, the next read checks the app DB"
    (with-ab
      (let [select!     (mt/original-fn #'settings.db/setting-values-by-key)
            state       (setting.cache/current-state)
            intervened? (atom false)]
        (t2/update! :model/Setting :key "after-commit-b" {:value "winner"})
        ;; recent, so that a check is due only if the write makes it so
        (.set ^AtomicLong (:last-update-check state) (System/nanoTime))
        (mt/with-dynamic-fn-redefs [settings.db/setting-values-by-key
                                    (fn []
                                      (let [values (select!)]
                                        (when (compare-and-set! intervened? false true)
                                          (setting.cache/update-cache! "after-commit-b" "loser"))
                                        values))]
          (setting.cache/update-settings-last-updated!))
        (is (true? @intervened?))
        (is (= "winner" (after-commit-b)))))))

(deftest reload-during-a-private-write-test
  (with-ab
    (t2/with-transaction [_conn]
      (let [written (promise)
            resume  (promise)
            writer  (future
                      (setting.cache/write-in-transaction!
                       (fn [_]
                         (t2/update! :model/Setting :key "after-commit-b" {:value "private"})
                         (deliver written true)
                         (deref resume 10000 nil)
                         {"after-commit-b" "private"})
                       true))]
        (is (true? (deref written 5000 false)))
        (let [reload (future (setting.cache/restore-cache!))]
          (try
            (is (= ::waiting (deref reload 200 ::waiting)))
            (finally
              (deliver resume true)))
          @writer
          @reload
          (is (= "old" (get (setting.cache/cache) "after-commit-b")))
          (is (= "private" (after-commit-b))))))))

(deftest reload-between-the-rows-of-one-write-test
  (testing "a check that comes due while a transaction's first write runs doesn't publish the rows written so far"
    (mt/discard-setting-changes [after-commit-renamed]
      (after-commit-renamed! "old")
      (let [delete! (mt/original-fn #'settings.db/delete-setting!)
            checks  (atom 0)]
        (mt/with-dynamic-fn-redefs [settings.db/delete-setting!
                                    (fn [setting-key]
                                      (u/prog1 (delete! setting-key)
                                        ;; Another instance's marker makes the check reload.
                                        (setting.cache/update-cache! setting.cache/settings-last-updated-key "stale")
                                        (.set ^AtomicLong (:last-update-check (setting.cache/current-state)) 0)
                                        (setting/get :after-commit-n)
                                        (swap! checks inc)))]
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (after-commit-renamed! nil)
            (is (nil? (after-commit-renamed)))
            (is (= "old" (get (setting.cache/cache) "after-commit-renamed")))))
        (is (= 2 @checks) "both names were deleted")
        (is (= "old" (after-commit-renamed)))))))

(deftest forced-reload-retries-after-a-race-test
  (testing "one write during a forced check doesn't leave the cache unchecked"
    (with-ab
      (let [select! (mt/original-fn #'settings.db/setting-values-by-key)
            race!   (delay (setting.cache/update-cache! "after-commit-a" "raced"))]
        (t2/update! :model/Setting :key "after-commit-b" {:value "remote"})
        (setting.cache/update-cache! setting.cache/settings-last-updated-key "stale")
        (mt/with-dynamic-fn-redefs [settings.db/setting-values-by-key (fn [] (u/prog1 (select!) @race!))]
          (is (= :reloaded (setting.cache/force-restore-cache!))))
        (is (realized? race!))
        (is (= ["old" "remote"] (ab)))))))

(deftest reload-handler-error-in-a-transaction-test
  (testing "a change handler that a read's reload sets off runs outside the reader's transaction, and can't fail it"
    (with-ab
      (cache-test/with-own-cache-state
        (setting.cache/restore-cache!)
        (let [handled (promise)]
          (t2/update! :model/Setting :key "after-commit-a" {:value "remote"})
          (setting.cache/update-cache! setting.cache/settings-last-updated-key "stale")
          (.set ^AtomicLong (:last-update-check (setting.cache/current-state)) 0)
          (mt/with-dynamic-fn-redefs [record-change! (fn [_ new]
                                                       (deliver handled [new (mdb/in-transaction?)])
                                                       (throw (ex-info "handler failed" {})))]
            (is (= "remote" (t2/with-transaction [_conn] (after-commit-a))))
            (is (= ["remote" false] (deref handled 5000 ::timeout)))))))))

(deftest write-after-concurrent-delete-test
  (with-ab
    (t2/with-transaction [_conn]
      (after-commit-a! "mine")
      (is (= 1 (tu/on-other-thread #(t2/delete! :model/Setting :key "after-commit-b"))))
      (after-commit-b! "mine"))
    (is (= "mine" (settings.db/setting-value "after-commit-b")))))

(deftest writes-stay-private-until-commit-test
  (with-ab
    (t2/with-transaction [_conn]
      (setting/set-many! {:after-commit-a "new"})
      (after-commit-b! "new")
      (testing "the transaction, and a future it starts, read its own writes"
        (is (= ["new" "new"] (ab) @(future (ab)))))
      (testing "another thread doesn't, not even when it reloads the cache"
        (is (= ["old" "old"] (tu/on-other-thread ab)))
        (is (= ["old" "old"] (tu/on-other-thread #(do (setting.cache/restore-cache-if-needed! :force-check? true) (ab))))))
      (is (= [] @changes) "no change handler has run"))
    (is (= ["new" "new"] (ab) (tu/on-other-thread ab)))
    (is (= [["old" "new"]] (await-changes 1)) "the change handler ran once")))

(deftest forced-check-refreshes-a-stale-private-view-test
  (testing "in a transaction that wrote a Setting, a forced check compares the marker of the transaction's own view"
    (with-ab
      (let [clock ^AtomicLong (:last-update-check (setting.cache/current-state))]
        (t2/with-transaction [_conn nil {:rollback-only true}]
          (after-commit-a! "mine")
          (tu/on-other-thread (fn []
                                (after-commit-b! "remote")
                                (setting.cache/force-restore-cache!)))
          (is (= (settings.db/setting-value setting.cache/settings-last-updated-key) (setting.cache/cached-marker))
              "the shared cache is already current")
          (is (= ["mine" "old"] (ab)))
          ;; recent, so that no other thread's check is due
          (let [checked (System/nanoTime)]
            (.set clock checked)
            (is (= :reloaded (setting.cache/force-restore-cache!)))
            (is (= checked (.get clock)) "the shared cache's own check is still due"))
          (is (= ["mine" "remote"] (ab)))
          (is (= :unchanged (setting.cache/force-restore-cache!))))))))

(defn- failing-handler
  "A change handler that delivers the thread it runs on, then throws."
  [thread]
  (fn [_old _new]
    (deliver thread (Thread/currentThread))
    (throw (ex-info "handler failed" {}))))

(deftest handler-error-after-a-commit-test
  (testing "after a transaction, a failing handler runs on another thread: the save stands and later handlers run"
    (with-ab
      (let [thread (promise)]
        (mt/with-log-messages-for-level [messages [metabase.settings.models.setting.cache :error]]
          (mt/with-dynamic-fn-redefs [record-change! (failing-handler thread)]
            (setting/set-many! {:after-commit-a "new"})
            (is (not (contains? #{(Thread/currentThread) ::timeout} (deref thread 5000 ::timeout))))
            (is (await-for 5000 (:handlers (setting.cache/current-state)))))
          (is (= ["handler failed"] (map (comp ex-message :e) (messages)))))
        (is (= "new" (after-commit-a) (settings.db/setting-value "after-commit-a")))
        (setting/set-many! {:after-commit-a "later"})
        (is (= [["new" "later"]] (await-changes 1)))))))

(deftest handler-error-outside-a-transaction-test
  (testing "outside a transaction, the caller runs the handler and gets its error, and other instances still reload"
    (with-ab
      (let [thread (promise)
            before (setting.cache/stored-marker)]
        (mt/with-dynamic-fn-redefs [record-change! (failing-handler thread)]
          (is (thrown-with-msg? Exception #"handler failed" (after-commit-a! "new"))))
        (is (= (Thread/currentThread) (deref thread 0 ::not-run)))
        (is (= "new" (after-commit-a) (settings.db/setting-value "after-commit-a")))
        (is (not= before (setting.cache/stored-marker)))))))

(deftest change-handlers-keep-the-order-of-the-writes-test
  (doseq [[second-write write-second!] {"in a transaction"      #(setting/set-many! {:after-commit-slow "second"})
                                        "outside a transaction" #(after-commit-slow! "second")}]
    (testing (str "a slow handler for one commit, then a write " second-write)
      (mt/discard-setting-changes [after-commit-slow]
        (after-commit-slow! "start")
        (tu/poll-until 5000 (= "start" (peek @slow-changes)))
        (reset! slow-changes [])
        (reset! slow-gate (promise))
        (setting/set-many! {:after-commit-slow "first"})
        (write-second!)
        (is (= [] @slow-changes) "the second change's handler doesn't overtake the first's")
        (deliver @slow-gate true)
        (is (= ["first" "second"]
               (tu/poll-until 5000 (when (= 2 (count @slow-changes)) @slow-changes))))))))

(deftest cache-takes-a-transaction-at-once-test
  (with-ab
    (let [seen (atom #{})]
      (add-watch (#'setting.cache/cache*) ::seen
                 (fn [_ _ _ values] (swap! seen conj (mapv values ["after-commit-a" "after-commit-b"]))))
      (try
        (t2/with-transaction [_conn]
          (setting/set-many! {:after-commit-a "new"})
          (after-commit-b! "new"))
        (ab)
        (finally (remove-watch (#'setting.cache/cache*) ::seen)))
      (is (= #{["new" "new"]} (disj @seen ["old" "old"]))))))

(deftest outer-rollback-test
  (with-ab
    (is (thrown-with-msg? Exception #"stop"
                          (t2/with-transaction [_conn]
                            (setting/set-many! {:after-commit-a "new" :after-commit-b "new"})
                            (throw (ex-info "stop" {})))))
    (is (= ["old" "old"] (ab) (tu/on-other-thread ab)))
    (is (= [] @changes))))

(defsetting after-commit-init "initialized to a new value on each call" :type :string :encryption :no
            :visibility :internal :init (comp str random-uuid))

(deftest init-rollback-test
  (testing "an initial value stays private to its transaction, so no other thread can use one that rolls back"
    (mt/with-temporary-raw-setting-values [after-commit-init nil]
      (let [abandoned (atom nil)
            cached    #(get (setting.cache/cache) "after-commit-init")]
        (is (thrown-with-msg? Exception #"stop"
                              (t2/with-transaction [_conn]
                                (reset! abandoned (after-commit-init))
                                (is (= @abandoned (after-commit-init)) "its own transaction sees it")
                                (is (nil? (tu/on-other-thread cached)))
                                (throw (ex-info "stop" {})))))
        (is (some? @abandoned))
        (is (nil? (cached)))
        (let [value (after-commit-init)]
          (is (not= @abandoned value))
          (is (= value (tu/on-other-thread after-commit-init))))))))

(deftest nested-rollback-test
  (testing "a batch that fails inside a transaction leaves the enclosing transaction's writes"
    (with-ab
      (t2/with-transaction [_conn]
        (after-commit-a! "outer")
        (is (thrown? Throwable (setting/set-many! (array-map :after-commit-a "inner" :after-commit-b "inner"
                                                             :after-commit-n "not a number"))))
        (is (= ["outer" "old"] (ab))))
      (is (= ["outer" "old"] (ab) (tu/on-other-thread ab)))
      (is (= [["old" "outer"]] (await-changes 1)))))
  (testing "a rollback of the scope that wrote first, before the enclosing one writes"
    (with-ab
      (t2/with-transaction [_conn]
        (t2/with-transaction [_conn nil {:rollback-only true}]
          (after-commit-a! "inner"))
        (is (= ["old" "old"] (ab)))
        (after-commit-b! "outer"))
      (is (= ["old" "outer"] (ab) (tu/on-other-thread ab))))))

(deftest savepoint-starts-during-write-test
  (with-ab
    (t2/with-transaction [_conn]
      (let [written (promise)
            resume  (promise)
            writer  (future
                      (setting.cache/write-in-transaction!
                       (fn [_]
                         (t2/update! :model/Setting :key "after-commit-a" {:value "outer"})
                         (deliver written true)
                         (deref resume 10000 nil)
                         {"after-commit-a" "outer"})
                       true))]
        (is (true? (deref written 5000 false)))
        (let [scope (future (t2/with-transaction [_inner nil {:rollback-only true}] :done))]
          (try
            (is (= ::waiting (deref scope 200 ::waiting)))
            (finally
              (deliver resume true)))
          @writer
          (is (= :done (deref scope 5000 ::timeout))))))
    (is (= "outer" (settings.db/setting-value "after-commit-a")))
    (is (= [["old" "outer"]] (await-changes 1)))))

(deftest savepoint-rollback-during-write-test
  (with-ab
    (t2/with-transaction [_conn]
      (let [written (promise)
            resume  (promise)
            scope   (future
                      (t2/with-transaction [_inner nil {:rollback-only true}]
                        (let [writer (future
                                       (setting.cache/write-in-transaction!
                                        (fn [_]
                                          (t2/update! :model/Setting :key "after-commit-a" {:value "inner"})
                                          (deliver written true)
                                          (deref resume 10000 nil)
                                          {"after-commit-a" "inner"})
                                        true))]
                          (deref written 5000 nil)
                          writer)))]
        (try
          (is (true? (deref written 5000 false)))
          (is (= ::waiting (deref scope 200 ::waiting)))
          (finally
            (deliver resume true)))
        @@scope
        (is (= "old" (after-commit-a)))))
    (is (= "old" (settings.db/setting-value "after-commit-a")))
    (is (await-for 5000 (:handlers (setting.cache/current-state))))
    (is (empty? @changes))))

(deftest concurrent-first-marker-test
  (with-ab
    (t2/delete! (t2/table-name :model/Setting) :key setting.cache/settings-last-updated-key)
    (let [start (promise)
          a     (future @start (setting/set-many! {:after-commit-a "first"}))
          b     (future @start (setting/set-many! {:after-commit-b "second"}))]
      (deliver start true)
      @a
      @b
      (is (some? (setting.cache/stored-marker)))
      (is (= ["first" "second"] (ab))))))

(deftest marker-commits-with-the-writes-test
  (with-ab
    (let [marker #(t2/select-one-fn :value :setting :key setting.cache/settings-last-updated-key)
          before (marker)]
      (t2/with-transaction [_conn]
        (after-commit-a! "new")
        (is (= before (tu/on-other-thread marker))))
      (is (not= before (marker)) "other instances will reload"))))

(deftest concurrent-commits-test
  (testing "transactions that commit at the same time leave the cache equal to the app DB"
    (with-ab
      (let [stored #(mapv (fn [k] (t2/select-one-fn :value :setting :key k)) ["after-commit-a" "after-commit-b"])]
        (dotimes [i 25]
          (let [writers (mapv #(future (setting/set-many! (array-map :after-commit-a (str % i) :after-commit-b (str % i))))
                              ["x" "y"])]
            (run! deref writers)
            ;; While another thread reloads the cache, a read can briefly get the value of the commit published last.
            (let [expected (stored)]
              (tu/poll-until 1000 (= expected (ab)))
              (is (= expected (ab))))))))))

(deftest commit-during-a-reload-test
  (doseq [write! [#(setting/set-many! {:after-commit-a "second" :after-commit-b "second"})
                  #(do (after-commit-a! "second") (after-commit-b! "second"))]]
    (testing "a reload that read its values before a commit, and lands after it, doesn't hide the commit"
      (with-ab
        ;; Two transactions that begin in the same microsecond store the same marker.
        (mt/with-dynamic-fn-redefs [settings.db/current-timestamp-string (constantly "2000-01-01 00:00:00")]
          (setting/set-many! {:after-commit-a "first" :after-commit-b "first"})
          (let [load-values (mt/original-fn #'settings.db/setting-values-by-key)
                loaded      (promise)
                committed   (promise)
                reload      (future
                              (mt/with-dynamic-fn-redefs [settings.db/setting-values-by-key
                                                          (fn []
                                                            (let [values (load-values)]
                                                              (deliver loaded true)
                                                              (deref committed 10000 ::timeout)
                                                              values))]
                                (t2/with-transaction [_conn]
                                  (setting.cache/restore-cache!))))]
            (is (true? (deref loaded 10000 ::timeout)))
            (write!)
            (deliver committed true)
            (is (= :not-checked (deref reload 10000 ::timeout)))
            (is (= "second" (get (setting.cache/cache) "after-commit-a")))
            (is (= ["second" "second"] (ab)))))))))

(deftest ldap-save-test
  (testing "PUT /api/ldap/settings saves a batch and then `ldap-enabled`: no reader sees the first without the second"
    (mt/with-premium-features #{}
      (mt/discard-setting-changes [ldap-host ldap-user-base ldap-enabled]
        (setting/set-many! {:ldap-host "old" :ldap-user-base "old"})
        (setting/set-value-of-type! :boolean :ldap-enabled false)
        (let [read-ldap #(vector (setting/get :ldap-host) (setting/get-value-of-type :boolean :ldap-enabled))]
          (t2/with-transaction [_conn]
            (setting/set-many! {:ldap-host "new" :ldap-user-base "new"})
            (is (= ["old" false] (tu/on-other-thread read-ldap)))
            (setting/set-value-of-type! :boolean :ldap-enabled true)
            (is (= ["old" false] (tu/on-other-thread read-ldap))))
          (is (= ["new" true] (tu/on-other-thread read-ldap))))))))
