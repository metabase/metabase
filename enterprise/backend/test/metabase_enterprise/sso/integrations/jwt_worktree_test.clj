(ns metabase-enterprise.sso.integrations.jwt-worktree-test
  "Sign-ins whose JWT names the remote sync worktree that the session works in."
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.test :refer :all]
   [metabase-enterprise.sso.test-setup :as sso.test-setup]
   [metabase.app-db.core :as mdb]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.http-client :as client]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :web-server))

(defn- venues-query
  "A query of the rows of a table that the test users can read."
  []
  {:database (mt/id), :type :query, :query {:source-table (mt/id :venues), :limit 1}})

(defn- response-of
  "The status and body of the response that `thunk` returns, also of a 401, which the client throws."
  [thunk]
  (try
    (select-keys (thunk) [:status :body])
    (catch clojure.lang.ExceptionInfo e
      {:status (:status-code (ex-data e)), :body (:body (ex-data e))})))

(defn- sign-in!
  "The response of an SDK sign-in of `username` whose JWT has the extra `claims`."
  [username claims]
  (let [now   (quot (u/now-epoch-ms) 1000)
        token (jwt/sign (merge {:email (:email (mt/fetch-user username)), :iat now, :exp (+ 60 now)} claims)
                        sso.test-setup/default-jwt-secret)]
    (binding [client/*url-prefix* ""]
      (response-of #(client/client-real-response
                     :get "/auth/sso"
                     {:request-options {:headers {"x-metabase-client" "embedding-sdk-react"}}}
                     :jwt token)))))

(defn- session-of!
  "The session key of a sign-in of `username` whose JWT names `worktree-id`, or no worktree when it is nil."
  [username worktree-id]
  (let [{:keys [status body]} (sign-in! username (when worktree-id {"@worktree" worktree-id}))]
    (is (= 200 status))
    (:id body)))

(defn- request!
  "The status and body of a `method` request of `path` by the session with `session-key`, with `headers` and `body`."
  ([session-key method path]
   (request! session-key method path {} nil))
  ([session-key method path headers body]
   (response-of #(apply client/client-real-response session-key method path
                        {:request-options {:headers headers}}
                        (when body [body])))))

(defn- do-with-setup!
  "Calls `f` with two worktrees that each have a Collection with a Card, and the ids of the same in the main app, by
  `:main`, `:one` and `:two`, while JWT sign-in, the SDK and worktrees are on."
  [f]
  (sso.test-setup/with-jwt-default-setup!
    (mt/with-additional-premium-features #{:remote-sync}
      (mt/with-temporary-setting-values [enable-embedding-sdk true]
        (mt/with-temp [:model/RemoteSyncWorktree {one :id} {:branch (mt/random-name)}
                       :model/RemoteSyncWorktree {two :id} {:branch (mt/random-name)}]
          (letfn [(with-content [[[k worktree-id] & more] content]
                    (if-not k
                      (f content)
                      (mdb/with-worktree-scope worktree-id
                        (remote-sync/ensure-built-ins!)
                        (mt/with-temp [:model/Collection {collection-id :id} {:name (str "Collection of " (name k))}
                                       :model/Card {card-id :id} {:name          (str "Card of " (name k))
                                                                  :collection_id collection-id
                                                                  :dataset_query (venues-query)}]
                          (mdb/with-default-worktree-scope
                            (with-content more (assoc content k {:worktree-id   worktree-id
                                                                 :collection-id collection-id
                                                                 :card-id       card-id})))))))]
            (with-content [[:main mdb/default-worktree-id] [:one one] [:two two]] {})))))))

(deftest session-reads-its-worktree-test
  (do-with-setup!
   (fn [{:keys [main one two]}]
     (let [in-one (session-of! :rasta (:worktree-id one))
           in-two (session-of! :rasta (:worktree-id two))
           read   (fn [session-key {:keys [collection-id card-id]}]
                    [(:status (request! session-key :get (str "collection/" collection-id)))
                     (:status (request! session-key :get (str "card/" card-id)))])]
       (testing "two sessions of one user each read only their own worktree"
         (is (= [200 200] (read in-one one)))
         (is (= [404 404] (read in-one two)))
         (is (= [404 404] (read in-one main)))
         (is (= [200 200] (read in-two two)))
         (is (= [404 404] (read in-two one))))
       (testing "a session runs a Card of its worktree and of no other"
         (let [run #(:status (request! in-one :post (format "card/%d/query" (:card-id %)) {} {}))]
           (is (= 202 (run one)))
           (is (= 404 (run two)))))
       (testing "the listing of Collections shows those of the worktree"
         (let [names (set (map :name (:body (request! in-one :get "collection"))))]
           (is (contains? names "Collection of one"))
           (is (not (contains? names "Collection of two")))
           (is (not (contains? names "Collection of main")))))
       (testing "a session whose JWT names no worktree works in the main app"
         (is (= [404 404] (read (session-of! :rasta nil) one))))))))

(deftest session-writes-nothing-in-its-worktree-test
  (do-with-setup!
   (fn [{:keys [one]}]
     (let [session-key (session-of! :rasta (:worktree-id one))
           card        {:name                   "New"
                        :display                "table"
                        :visualization_settings {}
                        :dataset_query          (venues-query)}]
       (testing "the user changes no content of the worktree"
         (is (= 403 (:status (request! session-key :put (str "card/" (:card-id one)) {} {:name "Changed"}))))
         (is (= 403 (:status (request! session-key :put (str "collection/" (:collection-id one)) {} {:name "Changed"}))))
         (is (= 403 (:status (request! session-key :post "card" {} (assoc card :collection_id (:collection-id one)))))))
       (testing "nor adds any at the root"
         (is (= 403 (:status (request! session-key :post "card" {} card)))))))))

(deftest header-does-not-move-the-session-test
  (do-with-setup!
   (fn [{:keys [main one two]}]
     (doseq [username [:rasta :crowberto]
             :let     [session-key (session-of! username (:worktree-id one))
                       status      (fn [header]
                                     (:status (request! session-key :get (str "card/" (:card-id one))
                                                        {"x-metabase-worktree-id" (str header)} nil)))]]
       (testing username
         (testing "the header can name the worktree of the session"
           (is (= 200 (status (:worktree-id one)))))
         (testing "the header can name no other one"
           (is (= 403 (status (:worktree-id two))))
           (is (= 403 (status (:worktree-id main))))
           (is (= 403 (status 0)))))))))

(deftest refused-worktree-claim-test
  (do-with-setup!
   (fn [{:keys [one two]}]
     (let [sessions #(t2/count :model/Session :user_id (mt/user->id :rasta))
           refused? (fn [claim]
                      (let [before (sessions)]
                        (and (= 401 (:status (sign-in! :rasta {"@worktree" claim})))
                             (= before (sessions)))))]
       (testing "a claim that names no worktree refuses the sign-in"
         (is (refused? (+ 1000 (:worktree-id two))))
         (is (refused? "main"))
         (is (refused? (str (:worktree-id one))))
         (is (refused? nil)))
       (testing "so does one of another worktree than the default one while worktrees are not enabled"
         (mt/with-premium-features #{:sso-jwt}
           (is (refused? (:worktree-id one)))
           (is (= 200 (:status (sign-in! :rasta {"@worktree" mdb/default-worktree-id}))))))))))

(deftest session-of-disabled-worktrees-test
  (testing "a session of a worktree does not move to the main app when worktrees are turned off"
    (do-with-setup!
     (fn [{:keys [one]}]
       (let [session-key (session-of! :rasta (:worktree-id one))]
         (mt/with-premium-features #{:sso-jwt}
           (is (= 400 (:status (request! session-key :get "user/current"))))))))))

(deftest deleted-worktree-ends-its-sessions-test
  (do-with-setup!
   (fn [{:keys [one two]}]
     (let [in-one (session-of! :rasta (:worktree-id one))
           in-two (session-of! :rasta (:worktree-id two))]
       (t2/delete! :model/RemoteSyncWorktree :id (:worktree-id one))
       (is (= 401 (:status (request! in-one :get "user/current"))))
       (is (= 200 (:status (request! in-two :get "user/current"))))))))

(deftest worktree-claim-is-no-attribute-test
  (do-with-setup!
   (fn [{:keys [one]}]
     (is (= 200 (:status (sign-in! :rasta {"@worktree" (:worktree-id one), "color" "blue"}))))
     (is (= {"color" "blue"}
            (t2/select-one-fn :jwt_attributes :model/User :id (mt/user->id :rasta)))))))

(deftest sign-in-without-a-session-refuses-a-worktree-test
  (testing "a sign-in that makes no session has nothing to keep the worktree on"
    (do-with-setup!
     (fn [{:keys [one]}]
       (let [login #(auth-identity/login! :provider/jwt
                                          {:token         (jwt/sign (merge {:email (:email (mt/fetch-user :rasta))} %)
                                                                    sso.test-setup/default-jwt-secret)
                                           :session/skip? true})]
         (is (=? {:success? true} (login {})))
         (is (=? {:success? false, :error :worktree-without-session}
                 (login {"@worktree" (:worktree-id one)}))))))))
