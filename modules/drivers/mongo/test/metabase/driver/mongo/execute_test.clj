(ns ^:mb/driver-tests metabase.driver.mongo.execute-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.mongo.execute-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.mongo.execute-test]}}}}}}
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer :all]
   [metabase.driver.mongo.connection :as mongo.connection]
   [metabase.driver.mongo.conversion :as mongo.conversion]
   [metabase.driver.mongo.execute :as mongo.execute]
   [metabase.query-processor.middleware.cache.impl :as middleware.cache.impl]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.test :as qp]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.test :as mt])
  (:import
   (com.mongodb.client ClientSession MongoClient)
   (java.util NoSuchElementException)
   (org.bson BsonBoolean BsonDocument)))

(set! *warn-on-reflection* true)

(defn- make-mongo-cursor [rows]
  (let [counter (volatile! 0)]
    (reify com.mongodb.client.MongoCursor
      (hasNext [_] (< @counter (count rows)))
      (next [_] (let [i @counter]
                  (vswap! counter inc)
                  (if (< i (count rows))
                    (mongo.conversion/to-document (get rows i))
                    (throw (NoSuchElementException. (str "no element at " i))))))
      (close [_]))))

(defn- make-mongo-aggregate-iterable [rows]
  (reify com.mongodb.client.AggregateIterable
    (cursor [_] (make-mongo-cursor rows))))

(deftest ^:parallel field-filter-relative-time-native-test
  (mt/test-driver :mongo
    (let [now (str (java.time.Instant/now))]
      (binding [mongo.execute/*aggregate*
                (fn [& _] (make-mongo-aggregate-iterable
                           [{"_id" 0
                             "name" "Crowberto"
                             "alias" "the Brave"}
                            {"_id" 1
                             "name" "Rasta"
                             "last_login" now
                             "nickname" "Blue"}]))]
        (testing "Projected and first-row fields are returned"
          (let [query {:database (mt/id)
                       :native
                       {:collection "users"
                        :query "[{\"$match\": {\"id\": {\"$lt\": 42}}},
                                 {\"$project\": {\"name\": true, \"last_login\": 1}}]"}
                       :type "native"}]
            (is (= {:rows [[0 "Crowberto" nil "the Brave"]
                           [1 "Rasta"     now nil]]
                    :columns ["_id" "name" "last_login" "alias"]}
                   (mt/rows+column-names (qp/process-query query))))))
        (testing "Columns can be suppressed"
          (let [query {:database (mt/id)
                       :native
                       {:collection "users"
                        :query "[{\"$project\": {\"name\": 2, \"last_login\": 1,
                                  \"suppressed0\": 0, \"supressed-false\": false}},
                                 {\"$match\": {\"id\": {\"$lt\": 42}}}]"}
                       :type "native"}]
            (is (= {:rows [[0 "Crowberto" nil "the Brave"]
                           [1 "Rasta"     now nil]]
                    :columns ["_id" "name" "last_login" "alias"]}
                   (mt/rows+column-names (qp/process-query query))))))))))

(defn- running-on-server?
  "Whether the server has an operation in progress for the session with ID `lsid`."
  [^MongoClient client lsid]
  (let [cmd (doto (BsonDocument. "currentOp" BsonBoolean/TRUE)
              (.append "lsid.id" lsid))]
    (boolean (seq (.get (.runCommand (.getDatabase client "admin") cmd) "inprog")))))

(defn- cancel-when-running
  "Cancel the query through `canceled-chan` once the server is running it.
  Runs in a future that returns whether it sent the cancel.
  Waits for `started` to hold the client and session ID of the query, and gives up once `done` is realized."
  [started done canceled-chan]
  (future
    (when-let [[client lsid] @started]
      (loop []
        (cond
          (realized? done)                 false
          (running-on-server? client lsid) (a/>!! canceled-chan ::streaming-response/request-canceled)
          :else                            (do (Thread/sleep 10) (recur)))))))

(deftest ^:parallel kill-an-in-flight-query-test
  (mt/test-driver :mongo
    (mt/dataset test-data
      ;; Cancel only once the aggregate is running on the server. A cancel that comes sooner is either taken by the
      ;; pipeline's own `canceled?` check, so the query returns nil without reaching Mongo, or it kills the session
      ;; before the aggregate is sent, and the aggregate then runs to completion.
      (let [canceled-chan (a/promise-chan)
            started       (promise)
            done          (promise)
            aggregate     @#'mongo.execute/*aggregate*
            query         (mt/mbql-query orders
                            {:aggregation [[:sum $total]]
                             :breakout    [!month.created_at]
                             :order-by    [[:asc !month.created_at]]
                             :joins       [{:alias        "People_User"
                                            :strategy     :left-join
                                            :condition    [:!= $user_id &People_User.people.id]
                                            :source-table $$people}]})
            canceller     (cancel-when-running started done canceled-chan)]
        (binding [qp.pipeline/*canceled-chan* canceled-chan
                  mongo.execute/*aggregate*   (fn [db coll ^ClientSession session stages timeout-ms]
                                                ;; Read the session ID here: the driver creates the server session
                                                ;; lazily, and not safely across threads.
                                                (let [lsid (.. session getServerSession getIdentifier (get "id"))]
                                                  (deliver started [mongo.connection/*mongo-client* lsid])
                                                  (aggregate db coll session stages timeout-ms)))]
          (testing "Cancel signal kills the in progress query"
            (try
              (is (thrown-with-msg? Throwable
                                    #"Command.*failed.*11601"
                                    (qp/process-query query)))
              (finally
                (deliver started nil)
                (deliver done true)))
            (is (true? @canceller)
                "The cancel was sent while the aggregate was running")))))))

(deftest ^:synchronized question-base-on-native-model-cache-test
  (testing "Question based on native model is cacheable (#43901)"
    (mt/test-drivers
      #{:mongo}
      (mt/with-temp
        [:model/Card c {:type :model
                        :dataset_query {:database (mt/id)
                                        :type     :native
                                        :native   {:template_tags {}
                                                   :collection "orders"
                                                   :query (str "[{\"$addFields\": {}}\n"
                                                               " {\"$limit\":1}]")}}}]
        (mt/with-temporary-setting-values [enable-query-caching true]
          (let [orig-freeze! (mt/original-fn #'middleware.cache.impl/freeze!)
                freeze-started (atom false)
                thrown-data (atom [])]
            (mt/with-dynamic-fn-redefs [middleware.cache.impl/freeze! (fn [& args]
                                                                        (reset! freeze-started true)
                                                                        (try
                                                                          (apply orig-freeze! args)
                                                                          (catch Throwable t
                                                                            (swap! thrown-data conj t)
                                                                            (throw t))))]
              (let [model-based-query (-> (mt/mbql-query orders {:source-table (str "card__" (:id c))})
                                          (update :cache_strategy assoc
                                                  ;; Enable caching for current query
                                                  :avg-execution-ms   5000
                                                  :min_duration_ms 1
                                                  :multiplier 100000
                                                  :type :ttl))]
                (qp/process-query model-based-query)
                (testing "Sanity: freeze! caching function ran"
                  (is (true? @freeze-started)))
                (testing "No exception was thrown during results cache serialization"
                  (is (zero? (count @thrown-data))))))))))))
