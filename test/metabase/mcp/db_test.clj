(ns metabase.mcp.db-test
  (:require
   [clojure.test :refer [are deftest is testing use-fixtures]]
   [metabase.auth-identity.models.auth-identity :as models.auth-identity]
   [metabase.mcp.db :as mcp.db]
   [metabase.session.models.session :as models.session]
   [metabase.session.query :as session.query]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli.fn :as mu.fn]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(deftest ^:parallel user-id->tenant-id-refuses-non-integer-ids-test
  (testing "the ids are spliced into an `[:in …]` clause, and HoneySQL renders a non-numeric element as SQL
            rather than binding it as a parameter — so a string, a raw form or a nested query reaching this
            fn is an injection vector, not merely a type error. The guard refuses everything that is not an
            integer id, and refuses it before any SQL is built."
    (testing "the argument schema refuses them first in dev and test"
      (are [ids] (thrown-with-msg? clojure.lang.ExceptionInfo
                                   #"Invalid input"
                                   (mcp.db/user-id->tenant-id ids))
        [[:raw "1) OR 1=1 --"]]
        [1 2 "3"]
        nil))
    ;; In prod a failed schema check only logs a warning, so the guard is what refuses these there.
    (binding [mu.fn/*enforce* false]
      (testing "a collection carrying anything but integers"
        (are [ids] (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"user ids must be a collection of integers"
                                     (mcp.db/user-id->tenant-id ids))
          ["1"]
          [:1]
          [nil]
          [1.5]
          [1M]
          ;; the shapes HoneySQL reads as syntax rather than as a value: a vector is a function call
          ;; (`[:raw …]` renders verbatim, `[:inline …]` inlines a literal), a map is a subquery, and a
          ;; keyword is an identifier. These are the injection vectors the guard exists for.
          [[:raw "1) OR 1=1 --"]]
          [[:inline "1) OR 1=1 --"]]
          [{:select [:id] :from [(t2/table-name :model/User)]}]
          ['user_id]
          ;; one bad element among good ones is still refused
          [1 2 "3"]))
      (testing "a value that is not a collection at all"
        (are [ids] (thrown-with-msg? clojure.lang.ExceptionInfo
                                     #"user ids must be a collection of integers"
                                     (mcp.db/user-id->tenant-id ids))
          1
          "1"
          nil
          :ids))
      (testing "the offending values ride ex-data rather than the message, so nothing caller-controlled
                lands in a log line"
        (is (= {:invalid ["1"]}
               (select-keys (ex-data (try (mcp.db/user-id->tenant-id [1 "1"])
                                          (catch clojure.lang.ExceptionInfo e e)))
                            [:invalid])))))))

(deftest user-id->tenant-id-test
  (testing "integer ids are accepted and resolved to their tenants"
    (let [rasta     (mt/user->id :rasta)
          crowberto (mt/user->id :crowberto)]
      (is (= {rasta nil crowberto nil}
             (mcp.db/user-id->tenant-id [rasta crowberto])))))
  (testing "an empty collection asks nothing of the database — `[:in ()]` is not valid SQL"
    (are [ids] (= {} (mcp.db/user-id->tenant-id ids))
      []
      #{})))

(defn- get-or-create-core-session!
  [key-hashed user-id]
  (models.session/get-or-create-mcp-session!
   key-hashed user-id
   (:id (models.auth-identity/get-or-create-auth-identity! user-id session.query/mcp-provider))))

(deftest get-or-create-core-session-stamps-the-mcp-provider-test
  (testing "MCP-created sessions are stamped with the `mcp` provider so session management can exclude them"
    (mt/with-temp [:model/User {user-id :id} {}]
      (let [key-hashed (str "mcp-test-" (random-uuid))
            session    (get-or-create-core-session! key-hashed user-id)]
        (try
          (is (some? (:auth_identity_id session)))
          (is (= session.query/mcp-provider
                 (t2/select-one-fn :provider :model/AuthIdentity :id (:auth_identity_id session))))
          (testing "a second handshake reuses the same auth identity rather than tripping the unique constraint"
            (let [again (get-or-create-core-session! (str "mcp-test-" (random-uuid)) user-id)]
              (try
                (is (= (:auth_identity_id session) (:auth_identity_id again)))
                (finally
                  (t2/delete! (t2/table-name :model/Session) :id (:id again))))))
          (testing "the stamped session is not live, so it can never be listed or revoked by criteria"
            (is (empty? (t2/query (merge (session.query/session-from-and-joins)
                                         {:select [[:session.id :id]]
                                          :where  (into [:and [:= :session.user_id user-id]]
                                                        (session.query/live-session-conditions
                                                         (session.query/liveness-params)))})))))
          (finally
            (t2/delete! (t2/table-name :model/Session) :id (:id session))
            (t2/delete! :model/AuthIdentity :user_id user-id :provider session.query/mcp-provider)))))))

(deftest partitioned-reads-match-single-statement-reads-test
  (let [table-ids (t2/select-pks-vec :model/Table :db_id (mt/id) {:order-by [[:id :asc]]})
        user-ids  (t2/select-pks-vec :model/User {:order-by [[:id :asc]]})
        read-all  (fn []
                    {:fields  (mcp.db/active-visible-fields-for-tables table-ids)
                     :tables  (set (map :id (mcp.db/active-tables-by-ids table-ids)))
                     :tenants (mcp.db/user-id->tenant-id user-ids)
                     :users   (mcp.db/active-user-ids user-ids)})
        single    (read-all)
        partition-reads (fn [] (mt/with-partition-size 2
                                 (read-all)))]
    (is (seq (:fields single)))
    (is (= (sort-by (juxt :position :id) (:fields single)) (:fields single)))
    (is (= single (partition-reads)))
    (is (< (t2/with-call-count [calls] (read-all) (calls))
           (t2/with-call-count [calls] (partition-reads) (calls))))))
