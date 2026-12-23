(ns ^{:instrument/args true} metabase-enterprise.mfa.db
  "Application database queries for the mfa module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for transactions."
  (:require
   [clojure.string :as str]
   [metabase.funnysql.util :as funnysql.util]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private totp-provider "totp")

(defn- confirmed-totp-exists
  []
  ;; enrollment state is the auth_identity.confirmed_at COLUMN (queryable), not the encrypted credentials JSON
  [:exists ^:allow-subquery {:select [1]
                             :from   [[(t2/table-name :model/AuthIdentity) :ai]]
                             :where  [:and
                                      [:= :ai.user_id (u/qualified-key (t2/table-name :model/User) :id)]
                                      [:= :ai.provider totp-provider]
                                      [:not= :ai.confirmed_at nil]]}])

(defn- unenrolled-user-where
  []
  ;; active personal users without a confirmed TOTP enrollment
  [:and
   [:= (u/qualified-key (t2/table-name :model/User) :is_active) true]
   [:= (u/qualified-key (t2/table-name :model/User) :type) "personal"]
   [:not (confirmed-totp-exists)]])

(def ^:private list-columns
  [:id :email :first_name :last_name :sso_source :is_active :is_superuser])

(defn- enrolled-at-select
  []
  ;; a correlated scalar subselect rather than a join: the unique (user_id, provider) constraint guarantees at most
  ;; one row, and joining would force qualifying every selected column, since auth_identity also has
  ;; id/created_at/updated_at
  [[^:allow-subquery {:select [:ai.confirmed_at]
                      :from   [[(t2/table-name :model/AuthIdentity) :ai]]
                      :where  [:and
                               [:= :ai.user_id (u/qualified-key (t2/table-name :model/User) :id)]
                               [:= :ai.provider totp-provider]]}
    :enrolled_at]])

(defn- user-list-where
  "Where clause of the admin user lists: enrolled users (deliberately unfiltered beyond the enrollment itself, so
  deactivated users appear and an admin can still remove their enrollment) or unenrolled active personal users,
  optionally narrowed by a name or email `search` the way the People page searches. Uses untable-qualified
  `:%lower.x` columns since `.` in `:%lower.x` splits on the column name, not a table qualifier — fine here
  because neither list query joins."
  [enrolled? search]
  (cond-> [:and (if enrolled? (confirmed-totp-exists) (unenrolled-user-where))]
    (not (str/blank? search))
    (conj (let [pattern (funnysql.util/like-substring search)]
            [:or
             [:like [:lower :first_name] pattern]
             [:like [:lower :last_name]  pattern]
             [:like [:lower :email]      pattern]]))))

(mu/defn user
  "The User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one :model/User :id user-id))

(mu/defn user-email
  "The email of the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one-fn :email :model/User :id user-id))

(mu/defn lock-user
  "The `:id`, `:email` and `:is_active` of the User with `user-id`, locked for update, or nil."
  [user-id :- ::lib.schema.id/user]
  (when-not (pos-int? user-id)
    (throw (ex-info "user-id must be a positive integer" {:user-id user-id})))
  (t2/select-one [:model/User :id :email :is_active] :id user-id {:for :update}))

(mu/defn totp-identity
  "The TOTP AuthIdentity of the User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (when-not (pos-int? user-id)
    (throw (ex-info "user-id must be a positive integer" {:user-id user-id})))
  (t2/select-one :model/AuthIdentity :user_id user-id :provider totp-provider))

(mu/defn totp-identity-ids :- [:sequential ms/PositiveInt]
  "The ids of every TOTP AuthIdentity of the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (when-not (pos-int? user-id)
    (throw (ex-info "user-id must be a positive integer" {:user-id user-id})))
  (vec (t2/select-pks-vec :model/AuthIdentity :user_id user-id :provider totp-provider)))

(mu/defn lock-totp-identity
  "The TOTP AuthIdentity of the User with `user-id`, locked for update, or nil."
  [user-id :- ::lib.schema.id/user]
  (when-not (pos-int? user-id)
    (throw (ex-info "user-id must be a positive integer" {:user-id user-id})))
  (t2/select-one :model/AuthIdentity :user_id user-id :provider totp-provider {:for :update}))

(mu/defn password-credentials
  "The password credentials of the User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one-fn :credentials :model/AuthIdentity :user_id user-id :provider "password"))

(mu/defn confirmed-totp-count
  "The number of confirmed TOTP enrollments."
  []
  (t2/count :model/AuthIdentity :provider totp-provider :confirmed_at [:not= nil]))

(mu/defn unenrolled-user-count
  "The number of active personal Users without a confirmed TOTP enrollment."
  []
  (t2/count :model/User {:where (unenrolled-user-where)}))

(mu/defn user-list
  "The name-ordered admin list of enrolled (with their enrollment time) or unenrolled Users matching `search`, paged
  by the optional `limit` and `offset`."
  [enrolled? :- :boolean
   search    :- [:maybe :string]
   limit     :- [:maybe ms/PositiveInt]
   offset    :- [:maybe ms/IntGreaterThanOrEqualToZero]]
  (t2/select :model/User
             (cond-> {:select   (cond-> list-columns enrolled? (into (enrolled-at-select)))
                      :where    (user-list-where enrolled? search)
                      :order-by [[[:lower :first_name] :asc]
                                 [[:lower :last_name] :asc]
                                 [:id :asc]]}
               ;; a nil limit would emit `LIMIT NULL`
               limit (assoc :limit limit :offset offset))))

(mu/defn user-list-count
  "The number of enrolled or unenrolled Users matching `search`."
  [enrolled? :- :boolean
   search    :- [:maybe :string]]
  (t2/count :model/User {:where (user-list-where enrolled? search)}))
