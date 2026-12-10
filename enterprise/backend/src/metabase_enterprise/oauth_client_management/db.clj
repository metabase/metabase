(ns ^{:instrument/args true} metabase-enterprise.oauth-client-management.db
  "App-DB queries for OAuth client management. Reads only: revoking goes through
  [[metabase.oauth-server.core/revoke-clients!]]."
  (:require
   [metabase-enterprise.oauth-client-management.query :as ocm.query]
   [metabase-enterprise.oauth-client-management.schema :as ocm.schema]
   [metabase.funnysql.schema :as funnysql.schema]
   [metabase.oauth-server.core :as oauth-server]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(defn- client-select [now-ms]
  [[:c.client_id :client_id]
   [:c.client_name :client_name]
   [:c.client_uri :client_uri]
   [:c.redirect_uris :redirect_uris]
   [:c.scopes :scopes]
   [:c.application_type :application_type]
   [:c.created_at :created_at]
   [oauth-server/client-status-expr :status]
   [:c.revoked_at :revoked_at]
   [:c.last_used_at :last_used_at]
   [:c.revoked_by_user_id :revoked_by_user_id]
   [:revoker.email :revoked_by_email]
   [:revoker.first_name :revoked_by_first_name]
   [:revoker.last_name :revoked_by_last_name]
   [(oauth-server/live-token-count-expr now-ms) :live_access_tokens]
   [(oauth-server/live-token-user-count-expr now-ms) :user_count]])

(mu/defn clients :- [:sequential :map]
  "The registered clients matching `filters`, sorted and paged."
  [filters        :- ::ocm.schema/client-filters
   sort-column    :- ::ocm.schema/client-sort-column
   sort-direction :- [:enum :asc :desc]
   now-ms         :- :int
   limit          :- [:maybe ms/PositiveInt]
   offset         :- [:maybe ms/IntGreaterThanOrEqualToZero]]
  (t2/query
   (cond-> (merge (oauth-server/client-from-and-joins)
                  {:select   (client-select now-ms)
                   :where    (ocm.query/client-where filters now-ms)
                   :order-by (ocm.query/client-order-by sort-column sort-direction)})
     limit  (assoc :limit limit)
     offset (assoc :offset offset))))

(mu/defn client :- [:maybe :map]
  "The registered client under `client-id`, revoked or not, or nil."
  [client-id :- :string
   now-ms    :- :int]
  (t2/query-one
   (merge (oauth-server/client-from-and-joins)
          {:select (conj (client-select now-ms)
                         [:c.contacts :contacts])
           :where  (ocm.query/client-where {:ids [client-id], :status :all} now-ms)})))

(mu/defn client-token-holders :- [:sequential :map]
  "The users holding a live access token or a live refresh token of `client-id` at `now-ms`."
  [client-id :- :string
   now-ms    :- :int]
  (t2/query (oauth-server/client-token-holders-query client-id now-ms)))

(mu/defn- count-where :- ms/IntGreaterThanOrEqualToZero
  [where :- ::funnysql.schema/expr]
  (-> (t2/query (merge (oauth-server/client-from-and-joins)
                       {:select [[[:count [:inline 1]] :count]]
                        :where  where}))
      first
      :count
      long))

(mu/defn client-count :- ms/IntGreaterThanOrEqualToZero
  "How many clients match `filters`, `:status` included."
  [filters :- ::ocm.schema/client-filters
   now-ms  :- :int]
  (count-where (ocm.query/client-where filters now-ms)))

(mu/defn revocable-client-count :- ms/IntGreaterThanOrEqualToZero
  "How many active clients [[revocable-client-ids]] would return."
  [filters           :- ::ocm.schema/client-filters
   current-client-id :- [:maybe :string]
   exclude-current?  :- :boolean
   now-ms            :- :int]
  (count-where (ocm.query/revoke-where filters current-client-id exclude-current? now-ms)))

(mu/defn revocable-client-ids :- [:sequential :string]
  "The `client_id` of every active client matching `filters`, minus the current client when `exclude-current?`."
  [filters           :- ::ocm.schema/client-filters
   current-client-id :- [:maybe :string]
   exclude-current?  :- :boolean
   now-ms            :- :int]
  (mapv :client_id
        (t2/query (merge (oauth-server/client-from-and-joins)
                         {:select [[:c.client_id :client_id]]
                          :where  (ocm.query/revoke-where filters current-client-id exclude-current? now-ms)}))))
