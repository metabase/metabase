(ns metabase-enterprise.oauth-client-management.query
  "HoneySQL for filtering and sorting registered OAuth clients; [[metabase-enterprise.oauth-client-management.db]]
  runs it."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.oauth-client-management.schema :as ocm.schema]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.util.malli :as mu]))

(defn- status-conditions [status]
  (case (or status :active)
    :active  [[:= :c.revoked_at nil]]
    :revoked [[:not= :c.revoked_at nil]]
    :all     []))

(def ^:private client-name-expr [:coalesce :c.client_name [:literal ""]])

(defn- client-search-where [search]
  (into [:and]
        (for [term (str/split (str/trim search) #"\s+")
              :let [wildcard (funnysql.util/like-substring term)]]
          [:or
           [:like [:lower client-name-expr] wildcard]
           [:like [:lower :c.client_id] wildcard]
           [:like [:lower :c.redirect_uris] wildcard]])))

(mu/defn client-where :- ::funnysql.schema/expr
  "The `:where` for the dynamically registered clients matching `filters`, active by default."
  [{:keys [status query]} :- ::ocm.schema/client-filters]
  (into [:and
         ;; static clients, such as the JWT bearer grant's, are configured, not registered, and a revoke of one
         ;; could not be undone
         [:= :c.registration_type "dynamic"]]
        (cond-> (status-conditions status)
          (not (str/blank? query))
          (conj (client-search-where query)))))

(mu/defn client-order-by :- [:sequential :any]
  "The `:order-by` for the client list. `:live_access_tokens` and `:user_count` order by the `:select` aliases of those
  names, so the query has to select them."
  [sort-column    :- ::ocm.schema/client-sort-column
   sort-direction :- [:enum :asc :desc]]
  [[(case sort-column
      :client_name  [:lower client-name-expr]
      :live_access_tokens :live_access_tokens
      :user_count   :user_count
      :revoked_at   :c.revoked_at
      :last_used_at oauth-server/client-last-used-expr
      :c.created_at)
    sort-direction]
   [:c.id :desc]])
