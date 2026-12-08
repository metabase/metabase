(ns metabase.test.conn-census
  "Temporary census, not for merge: records threads that share a top-level `mt/with-temp` transaction connection.

  Each distinct (test, kind) is printed once as a `CONN-CENSUS` line on stdout, and a summary is printed after the run.

  The owner is the thread that opened the `with-temp` transaction; its base scope is that transaction, so it counts as
  active only when nested deeper. Kinds:

  - `:handoff`            another thread used the connection while the owner was not active.
  - `:overlap`            two threads were inside connection scopes at once (a scope may be waiting, not executing).
  - `:overlap-statement`  two threads were executing a Toucan statement on the connection at once.
  - `:after-end`          a thread used the connection after the `with-temp` body ended."
  (:require
   [clojure.test :as t]
   [mb.hawk.hooks]
   [metabase.test.redefs]
   [methodical.core :as methodical]
   [toucan2.connection :as t2.connection]
   [toucan2.pipeline :as t2.pipeline]))

(set! *warn-on-reflection* true)

;; connection -> {:owner Thread, :depths {Thread depth}, :ended? bool}
(defonce ^:private ^java.util.Map scopes (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))
;; connection -> {Thread count} of threads executing a statement on it right now
(defonce ^:private ^java.util.Map executing (java.util.Collections/synchronizedMap (java.util.WeakHashMap.)))
;; [test kind] -> {:count n, :threads #{...}}
(defonce ^:private findings (atom {}))

(defn- in-with-temp? []
  (var-get #'metabase.test.redefs/*in-with-temp*))

(defn- test-name []
  (or (some-> (first t/*testing-vars*) symbol str) "<no test var>"))

(defn- record! [kind]
  (let [k      [(test-name) kind]
        thread (.getName (Thread/currentThread))
        [old]  (swap-vals! findings update k (fn [v] (-> (or v {:count 0, :threads #{}})
                                                         (update :count inc)
                                                         (update :threads conj thread))))]
    (when-not (contains? old k)
      (.println System/out (str "CONN-CENSUS " (pr-str {:test (first k), :kind kind, :thread thread}))))))

(defn- active? [{:keys [owner depths]} thread]
  (let [depth (get depths thread 0)]
    (if (identical? thread owner) (>= depth 2) (pos? depth))))

(defn- other-active? [s me]
  (some #(and (not (identical? % me)) (active? s %)) (keys (:depths s))))

(defn- enter! [conn me]
  (locking scopes
    (let [s (.get scopes conn)
          ;; A pool can hand the same connection object to the owner's next `with-temp`: a fresh transaction.
          s (if (or (nil? s) (and (:ended? s) (identical? me (:owner s))))
              {:owner me, :depths {}, :ended? false}
              s)]
      (cond
        (:ended? s)                                       (record! :after-end)
        (not (identical? me (:owner s)))                  (record! (if (other-active? s me) :overlap :handoff))
        (and (pos? (get-in s [:depths me] 0))
             (other-active? s me))                        (record! :overlap))
      (.put scopes conn (update-in s [:depths me] (fnil inc 0))))))

(defn- exit! [conn me]
  (locking scopes
    (when-let [s (.get scopes conn)]
      (let [s (update-in s [:depths me] dec)]
        (.put scopes conn (cond-> s
                            (and (identical? me (:owner s)) (zero? (get-in s [:depths me])))
                            (assoc :ended? true)))))))

(defn- do-in-scope! [conn thunk]
  (if-not (in-with-temp?)
    (thunk)
    (let [me (Thread/currentThread)]
      (enter! conn me)
      (try
        (thunk)
        (finally
          (exit! conn me))))))

(methodical/defmethod t2.connection/do-with-connection :around java.sql.Connection
  [conn f]
  (do-in-scope! conn #(next-method conn f)))

(methodical/defmethod t2.connection/do-with-transaction :around java.sql.Connection
  [conn options f]
  (do-in-scope! conn #(next-method conn options f)))

(methodical/defmethod t2.pipeline/transduce-execute-with-connection :around [java.sql.Connection :default :default]
  [rf conn query-type model query]
  (if-not (and (in-with-temp?) (instance? java.sql.Connection conn))
    (next-method rf conn query-type model query)
    (let [me (Thread/currentThread)]
      (locking executing
        (let [m (or (.get executing conn) {})]
          (when (some (fn [[t n]] (and (not (identical? t me)) (pos? n))) m)
            (record! :overlap-statement))
          (.put executing conn (update m me (fnil inc 0)))))
      (try
        (next-method rf conn query-type model query)
        (finally
          (locking executing
            (.put executing conn (update (.get executing conn) me dec))))))))

(methodical/defmethod mb.hawk.hooks/after-run ::summary
  "Print the census findings."
  [_options]
  (let [fs @findings]
    (.println System/out (str "CONN-CENSUS-SUMMARY "
                              (pr-str (frequencies (map second (keys fs))))))
    (doseq [[[test kind] {n :count, threads :threads}] (sort-by (comp str key) fs)
            :when (not= kind :handoff)]
      (.println System/out (str "CONN-CENSUS-RESULT "
                                (pr-str {:test test, :kind kind, :count n, :threads (vec (sort threads))}))))))
