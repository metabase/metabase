(ns metabase.api.macros.worktrees-test
  (:require
   [clojure.test :refer :all]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.util.malli.schema :as ms]))

(defn- call-endpoint
  "`[:responded response]` or `[:raised exception]`, what the endpoint of this namespace at `route` does with a POST of
  `body`."
  [route body]
  (let [result (promise)]
    ((api.macros/ns-handler 'metabase.api.macros.worktrees-test)
     {:request-method :post, :uri route, :path-info route, :body body}
     #(deliver result [:responded %])
     #(deliver result [:raised %]))
    (deref result 10000 [:timeout])))

(api.macros/defendpoint :post "/default-only" :- :any
  "Only the default worktree can call this."
  {:default-worktree-only true}
  [_route-params
   _query-params
   {:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  {:id id})

(api.macros/defendpoint :post "/any" :- :any
  "Every worktree can call this."
  []
  {:ok true})

(deftest ^:parallel worktrees-test
  (let [outcome  (fn [route & [body]]
                   (let [[kind value] (call-endpoint route (or body {:id 1}))]
                     (if (= :raised kind)
                       [kind (:status-code (ex-data value)) (ex-message value)]
                       [kind])))
        other-id (inc mdb/default-worktree-id)
        refused  [:raised 400 "This can only be done in the default worktree."]]
    (testing "`:default-worktree-only` refuses a request in another worktree, before it reads the parameters"
      (is (= refused
             (mdb/with-worktree-scope other-id (outcome "/default-only"))
             (mdb/with-worktree-scope other-id (outcome "/default-only" {:id "no id"})))))
    (testing "`:default-worktree-only` lets through the default worktree, and a request in every worktree at once"
      (is (= [:responded]
             (mdb/with-default-worktree-scope (outcome "/default-only"))
             (mdb/with-all-worktrees-scope (outcome "/default-only")))))
    (testing "an endpoint without it lets every worktree through"
      (is (= [:responded]
             (mdb/with-worktree-scope other-id (outcome "/any"))
             (mdb/with-default-worktree-scope (outcome "/any")))))))

(deftest ^:parallel invalid-worktrees-test
  (testing "a value other than true does not compile"
    (is (thrown? Exception
                 (macroexpand `(api.macros/defendpoint :post "/x" "x" {:default-worktree-only false} [] nil))))))
