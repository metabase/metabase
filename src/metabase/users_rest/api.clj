(ns metabase.users-rest.api
  "/api/user endpoints"
  (:require
   [clojure.set :as set]
   [java-time.api :as t]
   [metabase.api-scope.data-app :as api-scope]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.appearance.core :as appearance]
   [metabase.auth-identity.core :as auth-identity]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.settings :as channel.settings]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group-membership :as perms-group-membership]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.request.core :as request]
   [metabase.session.core :as session]
   [metabase.sso.core :as sso]
   [metabase.system.core :as system]
   [metabase.tenants.core :as tenants]
   [metabase.transforms.core :as transforms]
   [metabase.users-rest.db :as users-rest.db]
   [metabase.users.core :as users]
   [metabase.users.models.user :as user]
   [metabase.users.schema :as users.schema]
   [metabase.users.settings :as users.settings]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.secret :as u.secret]
   [throttle.core :as throttle]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent Semaphore)))

(set! *warn-on-reflection* true)

(defn check-not-internal-user
  "Check that `user-id` is not the id of the Internal User."
  [user-id]
  {:pre [(integer? user-id)]}
  (api/check (not= user-id config/internal-mb-user-id)
             [400 (tru "Not able to modify the internal user")]))

(defn- updated-user-name [user-before-update changes]
  (let [[previous current] (map #(select-keys % [:first_name :last_name]) [user-before-update changes])
        updated-names (merge previous current)]
    (when (not= previous updated-names)
      updated-names)))

(defn- maybe-update-user-personal-collection-name! [user-before-update changes]
  ;; If the user name is updated, we shall also update the personal collection name (if such collection exists).
  (when-some [{:keys [first_name last_name]} (updated-user-name user-before-update changes)]
    (when-some [collection (collection/user->existing-personal-collection (u/the-id user-before-update))]
      (let [{email :email} user-before-update
            new-collection-name (collection/format-personal-collection-name first_name last_name email :site)]
        (when-not (= new-collection-name (:name collection))
          (collection/update-collections! [{:id (:id collection) :name new-collection-name}] nil))))))

;;; ------------ Serialize User Attribute Provenance ------------------

(def ^:private SimpleAttributes
  "Basic attributes for users and tenants are a map of string keys to string values."
  [:map-of :string :string])

(def ^:private SystemAttributes
  "Attributes generated from system properties must be prefixed with @."
  [:map-of [:re #"@.*"] :string])

(def ^:private AttributeStatus
  "Describes a possible value of an attribute and where it is sourced from."
  [:map
   [:source [:enum :user :jwt :system :tenant]]
   [:frozen boolean?]
   [:value :string]])

(def ^:private CombinedAttributes
  "Map of user attributes to their current value and metadata describing where they are sourced from."
  [:map-of :string
   [:merge AttributeStatus
    [:map
     [:original {:optional true}
      AttributeStatus]]]])

(def ^:private attribute-merge-order
  "What order to merge attributes in when used with combine"
  [:jwt :tenant :user])

(mu/defn- combine :- CombinedAttributes
  "Combines user, tenant, and system attributes. User can override "
  [attributes :- [:map {:closed true}
                  [:jwt    {:optional true} [:maybe SimpleAttributes]]
                  [:tenant {:optional true} [:maybe SimpleAttributes]]
                  [:user   {:optional true} [:maybe SimpleAttributes]]]
   system :- [:maybe SystemAttributes]]
  (letfn [(value-map [s f vs] (into {}
                                    (for [[k v] vs]
                                      [k {:source s :frozen f :value v}])))
          (shadow [original new] (if original (assoc new :original original) new))
          (error [original new] (if original
                                  (throw (ex-info "Cannot clobber"
                                                  {:bad-attribute original
                                                   :attribute new}))
                                  new))]
    (merge-with error
                (apply merge-with shadow
                       (map #(value-map % false (get attributes %))
                            attribute-merge-order))
                (value-map :system true system))))

(defn- add-structured-attributes
  [{:keys [login_attributes jwt_attributes] :as user}]
  (let [tenant (tenants/user->tenant user)]
    (assoc user :structured_attributes
           (combine {:jwt jwt_attributes
                     :user login_attributes
                     :tenant (:attributes tenant)}
                    (when-let [slug (:slug tenant)]
                      {"@tenant.slug" slug})))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                   Fetching Users -- GET /api/user, GET /api/user/current, GET /api/user/:id                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- user-visible-columns
  "Columns of user table visible to current caller of API."
  []
  (cond
    api/*is-superuser?*
    user/admin-or-self-visible-columns

    api/*is-group-manager?*
    user/group-manager-visible-columns

    :else
    user/non-admin-or-self-visible-columns))

(defn- just-me
  "Return only the current user as a paginated response."
  []
  {:data   [(users/fetch-user :id api/*current-user-id*)]
   :total  1
   :limit  (request/limit)
   :offset (request/offset)})

;; TODO (Cam 10/28/25) -- fix this endpoint so it uses kebab-case for query parameters for consistency with the rest
;; of the REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-query-params-use-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/"
  "Fetch a list of `Users` for admins or group managers.
  By default returns only active users for admins/data-analysts and only active users within groups that the group manager is
  managing for group managers.

   - If `status` is `deactivated`, include deactivated users only.

   - If `status` is `all`, include all users (active and inactive).

   - Also supports `include_deactivated`, which if true, is equivalent to `status=all`; If is false, is equivalent to
     `status=active`. `status` and `include_deactivated` requires superuser permissions.

   - `include_deactivated` is a legacy alias for `status` and will be removed in a future release, users are advised
     to use `status` for better support and flexibility.

   If both params are passed, `status` takes precedence.
  - if a `tenant_id` is passed, only users with that tenant_id will be returned.

  For users with segmented permissions, return only themselves.

  Takes `limit`, `offset` for pagination.

  Takes `query` for filtering on first name, last name, email.

  Also takes `group_id`, which filters on group id.

  If the user is a sandboxed user, only return themselves regardless of the query parameters."
  [_route-params
   {:keys [status query group_id include_deactivated tenant_id tenancy is_data_analyst can_access_data_studio] :as params}
   :- [:map {:closed true}
       [:status                  {:optional true} [:maybe :string]]
       [:query                   {:optional true} [:maybe :string]]
       [:group_id                {:optional true} [:maybe ms/PositiveInt]]
       [:include_deactivated     {:default false} [:maybe ms/BooleanValue]]
       [:is_data_analyst         {:optional true} [:maybe ms/BooleanValue]]
       [:can_access_data_studio  {:optional true} [:maybe ms/BooleanValue]]
       [:tenancy                 {:optional true} [:maybe
                                                   [:enum :all :internal :external]]]
       [:tenant_id               {:optional true} [:maybe ms/PositiveInt]]]]
  (or api/*is-superuser?*
      (api/entitled-data-analyst?)
      (if group_id
        (perms/check-manager-of-group group_id)
        (perms/check-group-manager)))
  (if (perms/sandboxed-user?)
    (just-me)
    (do
      (api/check-400 (not (every? #(contains? params %) [:tenant_id :tenancy]))
                     (tru "You cannot specify both `tenancy` and `tenant_id`"))
      (let [tenant-filter (cond
                            (not api/*is-superuser?*)     (:tenant_id @api/*current-user*)
                            (contains? params :tenant_id) tenant_id
                            (= tenancy :all)               :all
                            (= tenancy :external)           :external
                            :else                           nil)
            filters {:status                  status
                     :query                   query
                     :group-ids               (when group_id [group_id])
                     :include-deactivated     include_deactivated
                     :is-data-analyst?        is_data_analyst
                     :can-access-data-studio? can_access_data_studio
                     :tenant-filter           tenant-filter
                     :sort                    :first-name
                     :limit                   (request/limit)
                     :offset                  (request/offset)}]
        {:data   (cond-> (users-rest.db/users-with-columns
                          (user-visible-columns)
                          filters)
                   ;; For admins also include the IDs of Users' Personal Collections
                   api/*is-superuser?*
                   (t2/hydrate :personal_collection_id :tenant_collection_id :has_used_password)

                   (or api/*is-superuser?*
                       api/*is-group-manager?*)
                   (t2/hydrate :group_ids)
                   ;; if there is a group_id clause, make sure the list is deduped in case the same user is in
                   ;; multiple groups
                   group_id
                   distinct)
         :total  (-> (users-rest.db/distinct-user-count filters)
                     first
                     :count)
         :limit  (request/limit)
         :offset (request/offset)}))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/recipients"
  "Fetch a list of `Users`. Returns only active users. Meant for non-admins unlike GET /api/user.

   - If user-visibility is :all or the user is an admin, include all users.
   - If user-visibility is :group, include only users in the same group (excluding the all users group).
   - If user-visibility is :none or the user is sandboxed, include only themselves."
  []
  ;; defining these functions so the branching logic below can be as clear as possible
  (letfn [(recipient-tenant-filter [] (cond
                                        (not api/*is-superuser?*) (:tenant_id @api/*current-user*)
                                        (not (perms/use-tenants)) nil
                                        :else                     :all))
          (all [] (let [filters {:tenant-filter (recipient-tenant-filter)
                                 :sort          :last-name}]
                    {:data   (users-rest.db/users-with-columns (user-visible-columns) filters)
                     :total  (users-rest.db/user-count filters)
                     :limit  (request/limit)
                     :offset (request/offset)}))
          (within-group [] (let [user-ids (user/same-groups-user-ids api/*current-user-id*)
                                 filters  {:tenant-filter (recipient-tenant-filter)
                                           :user-ids      user-ids
                                           :sort          :last-name}]
                             {:data   (users-rest.db/users-with-columns (user-visible-columns) filters)
                              :total  (users-rest.db/user-count filters)
                              :limit  (request/limit)
                              :offset (request/offset)}))]
    (cond
      ;; if they're sandboxed OR if they're a superuser, ignore the setting and just give them nothing or everything,
      ;; respectively.
      (perms/sandboxed-user?)
      (just-me)

      api/*is-superuser?*
      (all)

      ;; otherwise give them what the setting says on the tin
      :else
      (case (users.settings/user-visibility)
        :none (just-me)
        :group (within-group)
        :all (all)))))

(defn- add-query-permissions
  "Add `:can_create_queries` and `:can_create_native_queries` flags to user based on their create-queries
  permissions across non-sample databases."
  [user]
  (let [{:keys [can-create-queries can-create-native-queries]}
        (perms/query-creation-capabilities (:id user))]
    (update user :permissions assoc
            :can_create_queries        can-create-queries
            :can_create_native_queries can-create-native-queries)))

(defenterprise current-user-can-create-python-libraries?
  "Whether the current user may create a Python library, which only the enterprise edition has."
  metabase-enterprise.transforms-python.models.python-library
  []
  false)

(defn- add-transforms-permissions
  "Add to the current `user` the flags of the transforms UI: whether they reach transforms, and which of its entities
  they may create, each as the entity's create endpoint checks it."
  [user]
  (update user :permissions assoc
          :can_access_transforms            (transforms/current-user-can-access-transforms?)
          :can_create_transforms            (transforms/current-user-can-create-transforms?)
          :can_create_transform_collections (transforms/current-user-can-create-transform-collections?)
          :can_create_transform_jobs        (transforms/current-user-can-create-transform-jobs?)
          :can_create_transform_tags        (transforms/current-user-can-create-transform-tags?)
          :can_create_python_libraries      (current-user-can-create-python-libraries?)))

(defenterprise maybe-add-advanced-permissions
  "If `advanced-permissions` is enabled, add to `user` a permissions map."
  metabase-enterprise.advanced-permissions.oss-hooks
  [user]
  user)

(defn- maybe-add-sso-source
  "Adds `sso_source` key to the `User`, so FE could determine if the user is logged in via SSO."
  [{:keys [id] :as user}]
  (if (premium-features/enable-any-sso?)
    (assoc user :sso_source (users-rest.db/user-sso-source id))
    user))

(defn- collection-user-info
  "The user info of `user` for the Collection permission filters."
  [user]
  {:user-id          (:id user)
   :is-superuser?    (boolean (:is_superuser user))
   :is-data-analyst? (boolean (:is_data_analyst user))})

(defn- add-has-question-and-dashboard
  "True when the user has permissions for at least one un-archived question and one un-archived dashboard, excluding
  internal/automatically-loaded content."
  [user]
  (-> user
      (assoc :has_question_and_dashboard
             (and (users-rest.db/has-visible-card? (collection-user-info user) nil)
                  (users-rest.db/has-visible-dashboard? (collection-user-info user))))
      (assoc :has_model (users-rest.db/has-visible-card? (collection-user-info user) "model"))))

(defn- add-first-login
  "Adds `first_login` key to the `User` with the oldest timestamp from that user's login history. Otherwise give the current time, as it's the user's first login."
  [{:keys [id] :as user}]
  (let [ts (or
            (:timestamp (users-rest.db/first-login id))
            (t/offset-date-time))]
    (assoc user :first_login ts)))

(defn add-custom-homepage-info
  "Adds custom homepage dashboard information to the current user."
  [user]
  (let [enabled? (appearance/custom-homepage)
        id       (appearance/custom-homepage-dashboard)
        dash     (users-rest.db/dashboard id)
        valid?   (and enabled? id (some? dash) (not (:archived dash)) (mi/can-read? (t2/hydrate dash :can_read)))]
    (assoc user
           :custom_homepage (when valid? {:dashboard_id id}))))

(defn- add-can-write-any-collection
  "Adds a key to the user reflecting whether they have permission to write *any* collection in the instance so that the
  FE can appropriately hide/show elements (e.g., we shouldn't try to let them save a new question if they don't have
  anywhere to save *to*)"
  [user]
  (assoc user :can_write_any_collection
         (or (:is_superuser user)
             (= :read-and-write (perms/some-collection-permission-for-user (collection-user-info user))))))

(mr/def ::user-permissions
  "Permission flags for the current user, used by the FE to decide which UI elements to show. `is_data_analyst`,
  `is_group_manager`, and every `can_access_*` flag except `can_access_transforms` are only included when
  `advanced-permissions` is enabled; the transforms flags always are."
  [:map
   [:can_create_queries               :boolean]
   [:can_create_native_queries        :boolean]
   [:can_access_setting               {:optional true} :boolean]
   [:can_access_subscription          {:optional true} :boolean]
   [:can_access_monitoring            {:optional true} :boolean]
   [:can_access_data_model            {:optional true} :boolean]
   [:can_access_db_details            {:optional true} :boolean]
   [:can_access_transforms            :boolean]
   [:can_create_transforms            :boolean]
   [:can_create_transform_collections :boolean]
   [:can_create_transform_jobs        :boolean]
   [:can_create_transform_tags        :boolean]
   [:can_create_python_libraries      :boolean]
   [:is_data_analyst                  {:optional true} :boolean]
   [:is_group_manager                 {:optional true} :boolean]])

(mr/def ::current-user-response
  "Response for `GET /api/user/current`."
  [:map
   [:id                         ms/PositiveInt]
   [:email                      ms/NonBlankString]
   [:first_name                 [:maybe :string]]
   [:last_name                  [:maybe :string]]
   [:common_name                [:maybe :string]]
   [:date_joined                :any]
   [:last_login                 [:maybe :any]]
   [:updated_at                 [:maybe :any]]
   [:first_login                :any]
   [:is_superuser               :boolean]
   [:is_data_analyst            :boolean]
   [:is_qbnewb                  :boolean]
   [:is_active                  :boolean]
   [:is_installer               :boolean]
   [:has_invited_second_user    :boolean]
   [:has_question_and_dashboard :boolean]
   [:has_model                  :boolean]
   [:slack_account_status       [:maybe [:enum "active" "inactive"]]]
   [:can_write_any_collection   :boolean]
   [:sso_source                 [:maybe :keyword]]
   [:has_used_password          :boolean]
   [:locale                     [:maybe :string]]
   [:tenant_id                  [:maybe ms/PositiveInt]]
   [:tenant_collection_id       [:maybe ms/PositiveInt]]
   [:worktree                   [:maybe ::remote-sync.schema/worktree]]
   ;; nil for API-key users, who have no personal collection
   [:personal_collection_id     [:maybe ms/PositiveInt]]
   [:group_ids                  [:set ms/PositiveInt]]
   [:login_attributes           [:maybe [:map-of :string :any]]]
   [:jwt_attributes             [:maybe [:map-of :string :any]]]
   [:attributes                 [:map-of :string :any]]
   [:permissions                ::user-permissions]
   [:custom_homepage            [:maybe [:map [:dashboard_id ms/PositiveInt]]]]])

(api.macros/defendpoint :get "/current" :- ::current-user-response
  "Fetch the current `User`."
  {:scope api-scope/data-app}
  []
  (-> (api/check-404 @api/*current-user*)
      ;; `:type` is selected for the current user so attribute resolution can check it, but isn't part of this
      ;; endpoint's response
      (dissoc :type)
      (t2/hydrate :personal_collection_id :group_ids :is_installer :has_invited_second_user :tenant_collection_id
                  :has_used_password :worktree)
      add-has-question-and-dashboard
      add-first-login
      add-query-permissions
      add-transforms-permissions
      maybe-add-advanced-permissions
      maybe-add-sso-source
      add-custom-homepage-info
      add-can-write-any-collection
      (assoc :slack_account_status (sso/slack-account-status api/*current-user-id*))))

(api.macros/defendpoint :delete "/:id/slack" :- ::api/generic-204-no-content
  "Remove the current user's Slack Connect link."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-403 (= id api/*current-user-id*))
  (sso/disconnect-slack-account! id)
  api/generic-204-no-content)

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/:id"
  "Fetch a `User`. You must be fetching yourself *or* be a superuser *or* a Group Manager.
  Only personal users can be fetched this way; API-key users and the internal user 404."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/read-check (users/fetch-user :id id))
  (-> (api/check-404 (users/fetch-user :id id, :type :personal))
      (t2/hydrate :user_group_memberships)
      (cond-> (or api/*is-superuser?* (= id api/*current-user-id*)) (t2/hydrate :has_used_password))
      add-structured-attributes))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Creating a new User -- POST /api/user                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :post "/"
  "Create a new `User`, return a 400 if the email address is already taken"
  [_route-params
   _query-params
   body :- [:map {:closed true}
            [:first_name             {:optional true} [:maybe ms/NonBlankString]]
            [:last_name              {:optional true} [:maybe ms/NonBlankString]]
            [:email                  ms/Email]
            ;; `invite-user!` passes this through to `create-and-invite-user!`; without it the new user gets a random
            ;; password and can never log in. Deliberately not `ms/ValidPassword`: admins provisioning accounts here
            ;; have never been held to the complexity rules that `PUT /api/user/:id/password` enforces.
            [:password               {:optional true} [:maybe ms/NonBlankString]]
            [:user_group_memberships {:optional true} [:maybe [:sequential ::users.schema/user-group-membership]]]
            [:login_attributes       {:optional true} [:maybe users.schema/LoginAttributesInput]]
            [:source                 {:optional true, :default :admin} [:maybe keyword?]]
            [:tenant_id              {:optional true} [:maybe ms/PositiveInt]]
            [:invite_target          {:optional true} [:maybe users.schema/InviteTarget]]]]
  (api/create-check :model/User body)
  (users/invite-user! (set/rename-keys body {:first_name             :first-name
                                             :last_name              :last-name
                                             :user_group_memberships :user-group-memberships
                                             :login_attributes       :login-attributes
                                             :tenant_id              :tenant-id
                                             :invite_target          :invite-target})))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      Updating a User -- PUT /api/user/:id                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- valid-name-update?
  "This predicate tests whether or not the user is allowed to update the first/last name associated with this account.
  If the user is an SSO user, no name edits are allowed, but we accept if the new names are equal to the existing names."
  [{:keys [sso_source] :as user} name-key new-name]
  (or
   (= (get user name-key) new-name)
   (not sso_source)))

(defn- reset-magic-group-membership!
  [user-id tenant-id]
  (perms/allow-changing-all-users-group-members
    (perms/allow-changing-all-external-users-group-members
     (perms-group-membership/remove-users-from-groups! [user-id] (vec (user/group-ids user-id)))
     (when tenant-id
       (perms-group-membership/add-users-to-groups! [{:user user-id :group (perms/all-external-users-group)}]))
     (when (nil? tenant-id)
       (perms-group-membership/add-users-to-groups! [{:user user-id :group (perms/all-users-group)}])))))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id"
  "Update an existing, active `User`.
  Self or superusers can update user info and groups.
  Group Managers can only add/remove users from groups they are manager of.
  Only personal users can be updated this way; API-key users 404 (manage them via `/api/api-key` instead)."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [email first_name last_name user_group_memberships is_superuser is_data_analyst] :as body}
   :- [:map {:closed true}
       [:email                  {:optional true} [:maybe ms/Email]]
       [:first_name             {:optional true} [:maybe ms/NonBlankString]]
       [:last_name              {:optional true} [:maybe ms/NonBlankString]]
       [:user_group_memberships {:optional true} [:maybe [:sequential ::users.schema/user-group-membership]]]
       [:is_superuser           {:optional true} [:maybe :boolean]]
       [:is_data_analyst        {:optional true} [:maybe :boolean]]
       [:is_group_manager       {:optional true} [:maybe :boolean]]
       [:login_attributes       {:optional true} [:maybe users.schema/LoginAttributesInput]]
       [:locale                 {:optional true} [:maybe ms/ValidLocale]]
       [:tenant_id              {:optional true} [:maybe ms/PositiveInt]]]]
  (api/read-check (users/fetch-user :id id))
  (check-not-internal-user id)
  ;; only allow updates if the specified account is active
  (api/let-404 [user-before-update (users/fetch-user :id id, :is_active true, :type :personal)]
    (let [updatable (user/updatable-columns user-before-update)
          changes   (u/select-keys-when body
                                        :present (set/intersection #{:first_name :last_name :locale :login_attributes :tenant_id}
                                                                   updatable)
                                        :non-nil (set/intersection #{:email :is_superuser} updatable))]
      (when (seq changes)
        (api/update-check user-before-update changes))
      ;; SSO users (JWT, SAML, LDAP, Google) can't change their first/last names
      (when (contains? body :first_name)
        (api/checkp (valid-name-update? user-before-update :first_name first_name)
                    "first_name" (tru "Editing first name is not allowed for SSO users.")))
      (when (contains? body :last_name)
        (api/checkp (valid-name-update? user-before-update :last_name last_name)
                    "last_name" (tru "Editing last name is not allowed for SSO users.")))
      ;; can't change email if it's already taken BY ANOTHER ACCOUNT
      (when email
        (api/checkp (not (users-rest.db/other-user-with-email-exists? email id))
                    "email" (tru "Email address already associated to another user.")))
      (t2/with-transaction [_conn]
        (when (seq changes)
          (user/update-users! [(assoc changes :id id)])
          (when (contains? changes :tenant_id)
            (api/check-400 (not (and (:tenant_id changes) (:is_superuser changes)))
                           "Superusers cannot be tenant users")
            (reset-magic-group-membership! id (:tenant_id changes)))
          (maybe-update-user-personal-collection-name! user-before-update changes))
        ;; Handle is_data_analyst by updating Data Analysts group membership
        (when (and (contains? updatable :is_data_analyst) (contains? body :is_data_analyst))
          (let [data-analyst-group-id (:id (perms/data-analyst-group))]
            (if is_data_analyst
              (perms-group-membership/add-users-to-groups! [{:user id :group data-analyst-group-id}])
              (perms-group-membership/remove-users-from-groups! [id] [data-analyst-group-id]))))
        (users/maybe-set-user-group-memberships! id user_group_memberships is_superuser))))
  (-> (users/fetch-user :id id)
      (t2/hydrate :user_group_memberships)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                              Reactivating a User -- PUT /api/user/:id/reactivate                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- reactivate-user! [existing-user]
  (user/update-users! [{:id            (u/the-id existing-user)
                        :is_active     true
                        :is_superuser  false
                        ;; if the user originally logged in via Google Auth/LDAP and it's no longer enabled, convert them into a regular user
                        ;; (see metabase#3323)
                        :sso_source   (case (:sso_source existing-user)
                                        :google (when (sso/google-auth-enabled) :google)
                                        :ldap   (when (sso/ldap-enabled) :ldap)
                                        (:sso_source existing-user))}])
  ;; now return the existing user whether they were originally active or not
  (users/fetch-user :id (u/the-id existing-user)))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id/reactivate"
  "Reactivate user at `:id`"
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (check-not-internal-user id)
  (let [user (users-rest.db/personal-user-columns id)]
    (api/check-404 user)
    ;; Can only reactivate inactive users
    (api/check (not (:is_active user))
               [400 {:message (tru "Not able to reactivate an active user")}])
    (api/check (tenants/tenant-is-active? (:tenant_id user))
               [400 {:message (tru "Not able to reactivate a user in a deactivated tenant")}])
    (reactivate-user! (dissoc user [:email :first_name :last_name]))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                               Updating a Password -- PUT /api/user/:id/password                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defonce ^:private password-change-throttler
  (throttle/make-throttler :user-id :attempts-threshold 10))

;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
;;
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :put "/:id/password"
  "Update a user's password."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   {:keys [password old_password]} :- [:map {:closed true}
                                       [:password     ms/ValidPassword]
                                       [:old_password {:optional true} [:maybe :string]]]
   request]
  (api/write-check (users/fetch-user :id id))
  (api/let-404 [user (users-rest.db/active-personal-user-login-columns id)]
    ;; admins can't give a password to an SSO-only user (see `sso/sso-only-user?`); that would let them log in as that
    ;; user while bypassing SSO. A user who already logs in with a password gains no new way in.
    (when api/*is-superuser?*
      (api/check-404 (not (sso/sso-only-user? id (:email user) (:sso_source user)))))
    ;; admins are allowed to reset anyone's password (in the admin people list) so no need to check the value of
    ;; `old_password` for them regular users have to know their password, however
    (when-not api/*is-superuser?*
      (when-not (config/config-bool :mb-disable-session-throttle)
        (throttle/check password-change-throttler id))
      (api/checkp (true? (:success? (auth-identity/authenticate :provider/password {:email    (:email user)
                                                                                    :password old_password})))
                  "old_password"
                  (tru "Invalid password")))
    ;; We want to propagate MFA info from the old session so that users aren't auto-logged out.
    ;; This needs to be done before we delete the old session.
    (let [mfa-auth-identity-id (some-> request
                                       :metabase-session-key
                                       session/hash-session-key
                                       users-rest.db/mfa-auth-identity-id-from-hashed-key
                                       :mfa_auth_identity_id)]
      ;; set-password! invalidates the user's existing sessions; a self-change gets a fresh one below
      (auth-identity/set-password! id (u.secret/expose password) {:ended-by api/*current-user-id*})
      (events/publish-event! :event/password-changed {:object user :user-id api/*current-user-id*})
      ;; after a successful password update go ahead and offer the client a new session that they can use
      (when (= id api/*current-user-id*)
        (let [{session-key :key, :as session} (auth-identity/create-session-with-auth-tracking!
                                               user
                                               (request/device-info request)
                                               :provider/password
                                               mfa-auth-identity-id)
              response                        {:success    true
                                               :session_id (str session-key)}]
          (request/set-session-cookies request response session (t/zoned-date-time (t/zone-id "GMT"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                    Password Reset URL -- POST /api/user/:id/password-reset-url                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(api.macros/defendpoint :post "/:id/password-reset-url" :- [:map [:password_reset_url :string]]
  "Generate a password reset URL for a user. Admins can share this URL directly with the user.
  The link expires in 48 hours."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  (let [user (api/check-404 (users-rest.db/user-active-type-and-sso-source id))]
    (api/check-404 (:is_active user))
    (api/check-404 (= :personal (:type user)))
    (api/check-404 (not (sso/sso-only-user? id (:email user) (:sso_source user))))
    (let [reset-token        (auth-identity/create-password-reset! id)
          password-reset-url (str (system/site-url) "/auth/reset_password/" reset-token)]
      (events/publish-event! :event/password-reset-initiated
                             {:object (assoc user :token (auth-identity/reset-token-hash id))})
      {:password_reset_url password-reset-url})))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                         Forcing a Password Reset -- POST /api/user/force-password-reset                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- sso-user?
  "Whether `user` signs in through an SSO provider that is still enabled. They get no reset link: it would let them
  bypass the provider."
  [{:keys [sso_source]}]
  (boolean (and sso_source (sso/sso-source-enabled? sso_source))))

(def ^:private max-concurrent-reset-emails
  "How many forced-reset emails may be sent at once, so a burst of resets doesn't open a burst of SMTP connections."
  4)

(defonce ^:private reset-email-permits
  (Semaphore. max-concurrent-reset-emails))

(defn- email-password-reset!
  "Email `user` a fresh password-reset link, waiting for a free slot first (see [[max-concurrent-reset-emails]]). A
  failure is logged rather than thrown: by now the user is locked out, which is what matters, and a link can still be
  sent from the people list."
  [{:keys [id email] :as user}]
  (Semaphore/.acquire reset-email-permits)
  (try
    (let [reset-token (auth-identity/create-password-reset! id)]
      (messages/send-admin-initiated-password-reset-email! email (str (system/site-url) "/auth/reset_password/" reset-token))
      (events/publish-event! :event/password-reset-initiated
                             {:object (assoc user :token (auth-identity/reset-token-hash id))}))
    (catch Exception e
      (log/errorf e "Failed to email a password reset link to user %d after forcing a password reset" id))
    (finally
      (Semaphore/.release reset-email-permits))))

(mr/def ::ForcePasswordResetResult
  [:map {:closed true}
   [:users_reset   ms/IntGreaterThanOrEqualToZero]
   [:emails_queued ms/IntGreaterThanOrEqualToZero]])

(mr/def ::ForcePasswordResetResponse
  ;; the second alternative is what a caller who included themselves gets: the same result inside a Ring response
  ;; that clears their session cookie, as `DELETE /api/session` does on logout. That is a transport detail, so
  ;; `:openapi/response-schema` documents the result alone.
  [:or {:openapi/response-schema ::ForcePasswordResetResult}
   ::ForcePasswordResetResult
   [:map {:closed true}
    [:status  [:= 200]]
    [:body    ::ForcePasswordResetResult]
    [:cookies [:map-of :string :map]]]])

(defn- record-forced-password-reset!
  "Write the audit trail for forcing `user` to reset their password. Never throws: by the time this runs the user is
  locked out, and an audit problem must not stop the rest of a bulk reset or report failure to the caller."
  [user]
  (try
    (events/publish-event! :event/password-reset-forced {:object user :user-id api/*current-user-id*})
    (catch Throwable e
      (log/warnf e "Error recording the forced password reset of user %d in the audit log" (:id user)))))

(mu/defn- force-password-reset-users! :- ::ForcePasswordResetResult
  "Lock all of `users` out until they set a new password, in one transaction (see
  `auth-identity/force-password-resets!`). When `send-email?`, then email each one who signs in with a password a link
  to set one, on a background thread."
  [users       :- [:sequential [:map {:closed true}
                                [:id         ::lib.schema.id/user]
                                [:email      :string]
                                [:sso_source [:maybe :keyword]]]]
   send-email? :- :boolean]
  (let [password-user-ids (auth-identity/force-password-resets! (mapv :id users) api/*current-user-id*)
        email?            (and send-email? (channel.settings/email-configured?))
        to-email          (filterv #(and email?
                                         (contains? password-user-ids (:id %))
                                         (not (sso-user? %)))
                                   users)]
    (run! record-forced-password-reset! users)
    (doseq [user to-email]
      (Thread/startVirtualThread (bound-fn [] (email-password-reset! user))))
    {:users_reset   (count users)
     :emails_queued (count to-email)}))

(api.macros/defendpoint :post "/force-password-reset" :- ::ForcePasswordResetResponse
  "Force users — the ones in `user_ids`, or with `all` every active user but you (and you too with `include_self`) —
  to set a new password before they can use Metabase again, for responding to a security incident. For each one this ends every session they have,
  stops their current password from working, and invalidates any password reset link already sent. Their new password
  must differ from the current one.

  Each person reset is also emailed a new reset link (unless `send_email` is false), in the background once their
  lockout is done; `emails_queued` says how many will be sent.

  A user who signs in through an enabled SSO provider is logged out but gets no email: their provider decides whether
  they can sign in again. LDAP passwords live in the directory and must be reset there.

  Exactly one of `user_ids` and `all` is required. `user_ids` may not include anyone who is not an active user. It may
  include you; `all` leaves you out unless `include_self`, which only goes with `all`. Everyone is locked out in one
  transaction. When you are among those reset, that ends the session this request was made with, so the response also
  clears your session cookie.

  `all` needs email to be set up: it locks out every admin but you, so without email nobody could get a link to set a
  new password, and an admin who included themselves could only get back in from the command line."
  [_route-params
   _query-params
   {:keys [user_ids all include_self send_email]} :- [:map {:closed true}
                                                      [:user_ids     {:optional true} [:maybe [:sequential {:min 1} ::lib.schema.id/user]]]
                                                      [:all          {:optional true} [:maybe :boolean]]
                                                      [:include_self {:optional true} [:maybe :boolean]]
                                                      [:send_email   {:optional true} [:maybe :boolean]]]]
  (api/check-superuser)
  (api/check (not= (boolean (seq user_ids)) (true? all))
             [400 (tru "Provide either user_ids or all, but not both.")])
  (api/check (or (not include_self) all)
             [400 (tru "include_self can only be used with all.")])
  (api/check (or (not all) (channel.settings/email-configured?))
             [400 (tru "Email must be set up to force everyone to reset their password.")])
  (let [user-ids (some-> user_ids distinct vec)
        users    (users-rest.db/active-personal-users-for-password-reset user-ids
                                                                         (when (and all (not include_self))
                                                                           api/*current-user-id*))
        self?    #(= (:id %) api/*current-user-id*)]
    (when user-ids
      (api/check (= (count users) (count user-ids))
                 [400 (tru "Every user in user_ids must be an active user.")]))
    (cond-> (force-password-reset-users! users (not (false? send_email)))
      (some self? users) request/clear-session-cookie)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                             Deleting (Deactivating) a User -- DELETE /api/user/:id                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(api.macros/defendpoint :delete "/:id" :- [:map {:closed true} [:success [:= true]]]
  "Disable a `User`.  This does not remove the `User` from the DB, but instead disables their account."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/check-superuser)
  ;; don't technically need to because the internal user is already 'deleted' (deactivated), but keeps the warnings consistent
  (check-not-internal-user id)
  (when (= :personal (:type (api/check-404 (users-rest.db/user-active-type-and-sso-source id))))
    (user/update-users! [{:id id :is_active false}]))
  {:success true})

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             Other Endpoints                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

;; TODO - This could be handled by PUT /api/user/:id, we don't need a separate endpoint
;;
(api.macros/defendpoint :put "/:id/modal/:modal" :- [:map {:closed true} [:success [:= true]]]
  "Indicate that a user has been informed about the vast intricacies of 'the' Query Builder."
  [{:keys [id modal]} :- [:map {:closed true}
                          [:id ms/PositiveInt]
                          [:modal [:enum "qbnewb" "datasetnewb"]]]]
  (let [k (or (get {"qbnewb"      :is_qbnewb
                    "datasetnewb" :is_datasetnewb}
                   modal)
              (throw (ex-info (tru "Unrecognized modal: {0}" modal)
                              {:modal modal
                               :allowable-modals #{"qbnewb" "datasetnewb"}})))]
    (api/update-check (api/check-404 (users/fetch-user :id id)) {k false})
    (check-not-internal-user id)
    (let [user-ids (api/check-500 (not-empty (user/user-ids-of-type [id] :personal)))]
      (user/update-users! (for [user-id user-ids] {:id user-id k false}))))
  {:success true})
