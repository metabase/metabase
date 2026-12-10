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
  "The `:where` for the dynamically registered clients matching `filters`, active by default. Date ranges are
  half-open: `after` inclusive, `before` exclusive. `:user-id` keeps the clients that user can still use at `now-ms`."
  [{:keys [status ids user-id query registered-before registered-after revoked-before revoked-after
           last-used-before last-used-after]}
   :- ::ocm.schema/client-filters
   now-ms :- :int]
  (into [:and
         ;; static clients, such as the JWT bearer grant's, are configured, not registered, and a revoke of one
         ;; could not be undone
         [:= :c.registration_type "dynamic"]]
        (cond-> (status-conditions status)
          ;; an explicitly empty id list matches nothing; Postgres and MySQL refuse `IN ()`
          (some? ids)
          (conj (if (seq ids) [:in :c.client_id ids] [:inline false]))

          user-id
          (conj (oauth-server/user-holds-token-expr user-id now-ms))

          (not (str/blank? query))
          (conj (client-search-where query))

          registered-after  (conj [:>= :c.created_at registered-after])
          registered-before (conj [:< :c.created_at registered-before])

          revoked-after     (conj [:>= :c.revoked_at revoked-after])
          revoked-before    (conj [:< :c.revoked_at revoked-before])

          ;; not [[oauth-server/client-last-used-expr]]: a never-used client must match neither bound
          last-used-after   (conj [:>= :c.last_used_at last-used-after])
          last-used-before  (conj [:< :c.last_used_at last-used-before]))))

(mu/defn revoke-where :- ::funnysql.schema/expr
  "The `:where` for the clients a revoke by `filters` acts on: always active, and not `current-client-id` when
  `exclude-current?`."
  [filters           :- ::ocm.schema/client-filters
   current-client-id :- [:maybe :string]
   exclude-current?  :- :boolean
   now-ms            :- :int]
  (let [active (client-where (assoc filters :status :active) now-ms)]
    (if (and exclude-current? current-client-id)
      [:and active [:not= :c.client_id current-client-id]]
      active)))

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
