(ns metabase.settings.models.setting
  (:refer-clojure :exclude [get])
  (:require
   [clojure.core :as core]
   [clojure.data :as data]
   [clojure.data.csv :as csv]
   [clojure.string :as str]
   [clojure.walk :as walk]
   [environ.core :as env]
   [malli.core :as mc]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.app-db.setting :as mdb.setting]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mutable]
   [metabase.global-system.system :as system]
   [metabase.premium-features.defenterprise :refer [defenterprise]]
   [metabase.serialization.core :as serialization]
   [metabase.settings.app-db-copy :as settings.app-db-copy]
   [metabase.settings.db :as settings.db]
   [metabase.settings.models.setting.cache :as setting.cache]
   [metabase.settings.models.setting.definition :as setting.definition]
   [metabase.settings.models.setting.snapshot :as setting.snapshot]
   [metabase.settings.schema :as settings.schema]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.encryption :as encryption]
   [metabase.util.i18n :refer [deferred-trs deferred-tru trs tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.time :as u.time]
   [methodical.core :as methodical]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo Keyword)
   (com.fasterxml.jackson.core JsonParseException)
   (com.fasterxml.jackson.core.io JsonEOFException)
   (java.io StringWriter)
   (java.time.temporal Temporal)
   (java.util.concurrent TimeUnit)
   (java.util.concurrent.locks ReentrantLock)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *database*
  "The database upon which we are operating, from which [[*database-local-values*]] are taken.
  This is used to do a just-in-time check whether a given setting is enabled for the given database, so that we can
  revert to the default value even if there is a vestigial value saved against it.

  This is normally bound automatically in Query Processor context by [[metabase.query-processor.setup/do-with-database]].
  You may need to manually bind it in other places where you want to use Database-local values."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *database-local-values*
  "Database-local Settings values (as a map of Setting name -> already-deserialized value). This comes from the value of
  `Database.settings` in the application DB. When bound, any Setting that *can* be Database-local will have a value
  from this map returned preferentially to the site-wide value.

  This is normally bound automatically in Query Processor context by [[metabase.query-processor.setup/do-with-database]].
  You may need to manually bind it in other places where you want to use Database-local values."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *user-local-values*
  "User-local Settings values (as a delay to a atom containing a map of Setting name -> already-deserialized value). This
  comes from the value of `User.settings` in the application DB. When bound, any Setting that *can* be User-local will
  have a value from this map returned preferentially to the site-wide value.

  This is a delay so that the settings for a user are loaded only if and when they are actually needed during a given
  API request.

  This is normally bound automatically by session middleware, in [[metabase.server.middleware.session]]."
  (delay (atom nil)))

(def ^:private retired-setting-names
  "A set of setting names which existed in previous versions of Metabase, but are no longer used. New settings may not
  use these names to avoid unintended side-effects if an application database still stores values for these settings."
  #{"-site-url"
    "enable-advanced-humanization"
    "metabot-enabled"
    "ldap-sync-admin-group"
    "user-recent-views"
    "most-recently-viewed-dashboard"
    "llm-max-tokens"
    "agent-api-enabled?"
    "deprecated-agent-api-enabled?"})

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *allow-retired-setting-names*
  "A dynamic val that controls whether it's allowed to use retired settings.
  Primarily used in test to disable retired setting check."
  false)

(declare get-value-of-type set-value-of-type!)

(methodical/defmethod t2/table-name :model/Setting [_model] :setting)

(doto :model/Setting
  (derive :metabase/model))

(methodical/defmethod t2/primary-keys :model/Setting [_model] [:key])

(defn- export-keys
  "Exports the keys of Settings as strings."
  [_store _settings ks _opts]
  (mapv name ks))

(defn- import-keys
  "Imports the keys of Settings as keywords."
  [_store _entities ks _opts]
  (mapv keyword ks))

(def ^:private Type
  [:fn
   {:error/message "Valid Setting :type"}
   (fn [a-type]
     (contains? (set (keys (methods get-value-of-type))) a-type))])

(def ^:private Visibility
  [:enum :public :authenticated :settings-manager :admin-write-public-read :admin-write-authed-read :admin :internal])

(defmulti default-tag-for-type
  "Type tag that will be included in the Setting's metadata, so that the getter function will not cause reflection
  warnings."
  {:arglists '([setting-type])}
  keyword)

(defmethod default-tag-for-type :default   [_] `Object)
(defmethod default-tag-for-type :string    [_] `String)
(defmethod default-tag-for-type :boolean   [_] `Boolean)
(defmethod default-tag-for-type :integer   [_] `Long)
(defmethod default-tag-for-type :double    [_] `Double)
(defmethod default-tag-for-type :timestamp [_] `Temporal)
(defmethod default-tag-for-type :keyword   [_] `Keyword)

(defn- validate-default-value-for-type
  "Check whether the `:default` value of a Setting (if provided) agrees with the Setting's `:type` and its `:tag` (which
  usually comes from [[default-tag-for-type]])."
  [{:keys [tag default] :as _setting-definition}]
  ;; the errors below don't need to be i18n'ed since they're definition-time errors rather than user-facing
  (when (some? tag)
    (assert ((some-fn symbol? string?) tag) (format "Setting :tag should be a symbol or string, got: ^%s %s"
                                                    (.getCanonicalName (class tag))
                                                    (pr-str tag))))
  (when (and (some? default)
             (some? tag))
    (let [klass (if (string? tag)
                  (try
                    (Class/forName tag)
                    (catch Throwable e
                      e))
                  (resolve tag))]
      (when-not (class? klass)
        (throw (ex-info (format "Cannot resolve :tag %s to a class. Is it fully qualified?" (pr-str tag))
                        {:tag klass}
                        (when (instance? Throwable klass) klass))))
      (when-not (instance? klass default)
        (throw (ex-info (format "Wrong :default type: got ^%s %s, but expected a %s"
                                (.getCanonicalName (class default))
                                (pr-str default)
                                (.getCanonicalName ^Class klass))
                        {:tag klass}))))))

(defn- warning?
  "Warnings don't block you saving a setting, but the value won't be used until the warning is resolved."
  [reason]
  (= (:type reason) :warning))

(defn disabled-for-db-reasons
  "Return the reasons, if any, for the given setting being disabled."
  [setting-def database]
  (when-let [f (:enabled-for-db? setting-def)]
    (try (when-not (f database)
           [{:key     :disabled-for-db
             :type    :error
             :message (tru "This database does not support this setting")}])
         (catch ExceptionInfo e
           (or (:setting/disabled-reasons (ex-data e))
               (throw e))))))

(defn- disabled-for-db-reasons? [setting-def database]
  (seq (remove warning? (disabled-for-db-reasons setting-def database))))

(defn custom-disabled-reasons!
  "Expose custom reasons for a setting being disabled to the admin panel.
  For convenience, we strip nil reasons, and no-op with a truthy return if nothing remains."
  [reasons]
  (if-let [reasons (seq (remove nil? reasons))]
    (throw (ex-info "Setting is not enabled for this database" {:setting/disabled-reasons reasons}))
    true))

;; This is called `LocalOption` rather than `DatabaseLocalOption` or something like that because we intend to also add
;; User-Local Settings at some point in the future. The will use the same options
(def ^:private LocalOption
  "Schema for valid values of `:database-local`. See [[metabase.settings.models.setting]] docstring for description of what these
  options mean."
  [:enum :only :allowed :never])

(def ^:private SettingDefinition
  [:map
   [:name        :keyword]
   [:munged-name :string]
   [:namespace   :symbol]
   ;; description is validated via the macro, not schema
   [:description :any]
   ;; Use `:doc` to include a map with additional documentation, for use when generating the environment variable docs
   ;; from source. To exclude a setting from documentation, set to `false`. See metabase.cmd.env-var-dox.
   [:doc     :any]
   [:default :any]
   ;; all values are stored in DB as Strings,
   [:type Type]
   ;; different getters/setters take care of parsing/unparsing
   [:getter ifn?]
   [:custom-getter? :boolean]
   [:setter ifn?]
   ;; an init function can be used to seed initial values
   [:init [:maybe ifn?]]
   ;; type annotation, e.g. ^String, to be applied. Defaults to tag based on :type
   [:tag :symbol]
   ;; is this sensitive (never show in plaintext), like a password? (default: false)
   [:sensitive? :boolean]
   ;; where this setting should be visible (default: :admin)
   [:visibility Visibility]
   ;; should this setting be encrypted. Available options are `:no` or `:when-encryption-key-set` (the setting will be
   ;; encrypted when `MB_ENCRYPTION_SECRET_KEY` is set, otherwise we can't encrypt). This is required for `:timestamp`,
   ;; `:json`, and `:csv`-typed settings. Defaults to `:no` for all other types.
   [:encryption [:enum :no :when-encryption-key-set]]
   ;; should this setting be serialized?
   [:export? :boolean]
   ;; should the getter always fetch this value "fresh" from the DB? (default: false)
   [:cache? :boolean]
   ;; if non-nil, contains the Metabase version in which this setting was deprecated
   [:deprecated [:maybe :string]]
   ;; whether this Setting can be Database-local or User-local. See [[metabase.settings.models.setting]] docstring for more info.
   [:database-local LocalOption]
   [:user-local     LocalOption]
   ;; should this setting be read from env vars?
   [:can-read-from-env? :boolean]
   ;; called whenever setting value changes, whether from update-setting! or a cache refresh. used to handle cases
   ;; where a change to the cache necessitates a change to some value outside the cache, like when a change the
   ;; `:site-locale` setting requires a call to `java.util.Locale/setDefault`
   [:on-change [:maybe ifn?]]
   ;; If non-nil, determines the Enterprise feature flag required to use this setting. If the feature is not enabled,
   ;; the setting will behave the same as if `enabled?` returns `false` (see below).
   [:feature [:maybe :keyword]]
   ;; Function which returns true if the setting should be enabled. If it returns false, the setting will throw an
   ;; exception when it is attempted to be set, and will return its default value when read. Defaults to always enabled.
   [:enabled? [:maybe ifn?]]
   ;; Keyword that determines what kind of audit log entry should be created when this setting is written. Options are
   ;; `:never`, `:no-value`, `:raw-value`, and `:getter`. User- and database-local settings are never audited. `:getter`
   ;; should be used for most non-sensitive settings, and will log the value returned by its getter, which may be a
   ;; the default getter or a custom one.
   ;; (default: `:no-value`)
   [:audit [:maybe [:enum :never :no-value :raw-value :getter]]]
   ;; If non-nil, determines the database driver feature required for this setting. This is only valid for database-local
   ;; settings. If the database driver doesn't support the required feature, setting this will throw an exception.
   [:driver-feature [:maybe :keyword]]
   ;; Function that takes a database and returns true if this setting should be enabled for that specific database.
   ;; If the function returns false, attempting to set this will fail.
   ;;
   ;; In cases where the admin panel should display specific reasons to the user, [[custom-disabled-reasons!]] can be
   ;; used to throw a custom exception. This supports multiple reasons, allowing the frontend to be authoritative over
   ;; display rules - for example, giving certain reasons higher precedence.
   ;;
   ;; This is only valid for database-local settings.
   [:enabled-for-db? [:maybe ifn?]]
   ;; A previous name for this setting whose env var (e.g. MB_OLD_NAME) and database
   ;; key are checked as a fallback when the primary source is not set. Logs a warning
   ;; when the env var fallback is in use.
   [:deprecated-name [:maybe :keyword]]])

(defonce ^{:doc "Map of loaded defsettings"}
  registered-settings
  (atom {}))

(defonce ^:private ^{:doc "Map of `:deprecated-name` (as a string) -> the name of the setting that declares it. A row
  stored under a name a setting used to have is still that setting's, and [[db-or-cache-value]] reads it as a
  fallback, so it has to resolve to the setting like the current name does."}
  settings-by-deprecated-name
  (atom {}))

(defprotocol ^:private Resolvable
  (resolve-setting [setting-definition-or-name]
    "Resolve the definition map for a Setting. `setting-definition-or-name` map be a map, keyword, or string."))

(extend-protocol Resolvable
  clojure.lang.IPersistentMap
  (resolve-setting [this] this)

  String
  (resolve-setting [s]
    (resolve-setting (keyword s)))

  clojure.lang.Keyword
  (resolve-setting [k]
    (or (@registered-settings k)
        (@registered-settings (u/->kebab-case-en k))
        (some->> (@settings-by-deprecated-name (name k)) (core/get @registered-settings))
        (throw (ex-info (tru "Unknown setting: {0}" k)
                        {::unknown-setting-error true
                         :registered-settings
                         (sort (keys @registered-settings))})))))

(defn registered?
  "Returns true if a setting is registered with the given name, or has the given name as its `:deprecated-name`."
  [setting-keyword-or-name]
  (or (contains? @registered-settings (keyword setting-keyword-or-name))
      (contains? @settings-by-deprecated-name (name setting-keyword-or-name))))

(defn without-shadowed-deprecated-names
  "`settings`, pairs of a setting name and a value, without each pair under a `:deprecated-name` whose setting
  `settings` also names by its current name, so that the current name wins."
  [settings]
  (let [current-names (into #{} (comp (map (comp keyword key)) (filter @registered-settings)) settings)]
    (remove (fn [[setting-name _]]
              (contains? current-names (@settings-by-deprecated-name (name setting-name))))
            settings)))

(defn- run-change-handlers! [settings old new]
  (let [[removed added] (data/diff old new)
        failure         (volatile! nil)]
    (doseq [k (into (set (keys removed)) (keys added))]
      (when-let [on-change (get-in settings [(keyword k) :on-change])]
        (try
          (on-change (core/get old k) (core/get new k))
          (catch Throwable e
            ;; A caller still gets the first exception, but every changed setting gets its handler.
            (if-let [first-error @failure]
              (when-not (identical? first-error e)
                (.addSuppressed ^Throwable first-error e))
              (vreset! failure e))))))
    (when-let [e @failure]
      (throw e))))

(defmethod setting.cache/call-on-change :default
  [old new]
  (when (some? new)
    (run-change-handlers! @registered-settings old new)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                      get                                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

(defprotocol ^:private SettingName
  (setting-name ^String [setting-definition-or-name]
    "String name of a Setting, e.g. `\"site-url\"`. Works with strings, keywords, or Setting definition maps."))

(extend-protocol SettingName
  clojure.lang.IPersistentMap
  (setting-name [this]
    (name (:name this)))

  String
  (setting-name [this]
    this)

  clojure.lang.Keyword
  (setting-name [this]
    (name this)))

(defn- database-local-only? [setting]
  (= (:database-local (resolve-setting setting)) :only))

(defn- user-local-only? [setting]
  (= (:user-local (resolve-setting setting)) :only))

(defn- allows-database-local-values? [setting]
  (#{:only :allowed} (:database-local (resolve-setting setting))))

(defn- database-local-value [setting-definition-or-name]
  (let [{setting-name :name, :as setting} (resolve-setting setting-definition-or-name)]
    (when (allows-database-local-values? setting)
      (core/get *database-local-values* setting-name))))

(defn- maybe-resolve-setting
  "Like [[resolve-setting]] but returns nil for a setting with no code definition (e.g. one written straight to the DB
  in a test) instead of throwing. A name a setting used to go by resolves to that setting."
  [setting-or-name]
  (try (resolve-setting setting-or-name)
       (catch clojure.lang.ExceptionInfo e
         (when-not (::unknown-setting-error (ex-data e))
           (throw e)))))

(defn- encrypts? [setting-or-name]
  (not= :no (:encryption (resolve-setting setting-or-name))))

(defn- allows-user-local-values? [setting]
  (#{:only :allowed} (:user-local (resolve-setting setting))))

(defn- allows-site-wide-values? [setting]
  (and
   (not (database-local-only? setting))
   (not (user-local-only? setting))))

(defn- allows-setting-via-env? [setting-definition-or-name]
  (:can-read-from-env? (resolve-setting setting-definition-or-name)))

(defn- site-wide-only? [setting]
  (and
   (not (allows-database-local-values? setting))
   (not (allows-user-local-values? setting))))

(defn- check-site-wide-value-allowed
  "Throws when `setting` takes no site-wide value, so that no row of the `setting` table may hold one."
  [setting]
  (when-not (allows-site-wide-values? setting)
    (throw (ex-info (tru "Site-wide values are not allowed for Setting {0}" (:name setting))
                    {:status-code 400
                     :setting     (:name setting)}))))

(defn user-local-values
  "User-local Settings values (as a map of Setting name -> already-deserialized value). This comes from the
  value of `User.settings` in the application DB. When bound, any Setting that *can* be User-local will have a value
  from this map returned preferentially to the site-wide value.

  See [[*user-local-values*]] for implementation details."
  []
  (loop [vs *user-local-values*]
    (if (instance? clojure.lang.IDeref vs)
      (recur (deref vs))
      vs)))

(defn- user-local-value [setting-definition-or-name]
  (let [{setting-name :name, :as setting} (resolve-setting setting-definition-or-name)]
    (when (allows-user-local-values? setting)
      (core/get @@*user-local-values* setting-name))))

(defn- should-set-user-local-value? [setting-definition-or-name]
  (let [setting (resolve-setting setting-definition-or-name)]
    (and (allows-user-local-values? setting)
         @@*user-local-values*)))

(def unreadable-user-settings-key
  "Metadata key flagging the map inside [[*user-local-values*]] as a stand-in for a `User.settings` column that did not
  read back as a map -- see [[metabase.users.models.user/settings-map]]."
  ::unreadable-user-settings)

(defn- warn-discarding-unreadable-settings!
  [user-local-values]
  (when (core/get (meta @user-local-values) unreadable-user-settings-key)
    (log/warnf "Discarding unreadable settings for user %s: the `settings` column did not read back as a map and is being overwritten."
               api/*current-user-id*)
    (swap! user-local-values vary-meta dissoc unreadable-user-settings-key)))

(defmulti store-user-local-values!
  "Store `settings-json`, the user-local setting values, on the row of `model` with `user-id`. The User model, whose
  namespace requires this one, implements it with its own write function."
  {:arglists '([model user-id settings-json])}
  (fn [model _user-id _settings-json] model))

(defn- set-user-local-value! [setting-definition-or-name value]
  (let [{setting-name :name} (resolve-setting setting-definition-or-name)]
    (warn-discarding-unreadable-settings! @*user-local-values*)
    ;; Update the atom in *user-local-values* with the new value before writing to the DB. This ensures that
    ;; subsequent setting updates within the same API request will not overwrite this value.
    (swap! @*user-local-values* u/assoc-dissoc setting-name value)
    (t2/resolve-model :model/User)
    (store-user-local-values! :model/User api/*current-user-id* (json/encode @@*user-local-values*))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *enforce-setting-access-checks*
  "A dynamic var that controls whether we should enforce checks on setting access. Defaults to false; should be
  set to true when settings are being written directly via /api/setting endpoints."
  false)

(defn- has-feature?
  [feature]
  ((requiring-resolve 'metabase.premium-features.core/has-feature?) feature))

(defenterprise has-advanced-setting-access?
  "If `advanced-permissions` is enabled, check if current user has permissions to edit `setting`.
  Return `false` for all non-admins when `advanced-permissions` is disabled. Return `true` for all admins."
  metabase-enterprise.advanced-permissions.common
  []
  (boolean api/*is-superuser?*))

(def ^:private admin-write-visibilities
  #{:admin :admin-write-public-read :admin-write-authed-read})

(def ^:private non-admin-write-visibilities
  #{:public :authenticated :settings-manager})

(def anonymous-readable-visibilities
  "Setting visibilities that anyone may read, logged in or not."
  #{:public :admin-write-public-read})

(def authenticated-readable-visibilities
  "Setting visibilities that any logged-in user may read, without Settings access or admin rights."
  (into anonymous-readable-visibilities #{:authenticated :admin-write-authed-read}))

(mu/defn admin-write-only? :- :boolean
  "Returns true if `setting-definition-or-name` has `:admin` or an `:admin-write-*` visibility.

  Returns false for `:internal`."
  [setting-definition-or-name :- [:or :map :keyword :string]]
  (contains? admin-write-visibilities (:visibility (resolve-setting setting-definition-or-name))))

(defn- current-user-can-access-setting?
  "This checks whether the current user should have the ability to read or write the provided setting.

  By default this function always returns `true`, but setting access control can be turned on the dynamic var
  `*enforce-setting-access-checks*`. This is because this enforcement is only necessary when settings are being
  accessed directly via the API, but not in most other places on the backend."
  [setting]
  (or (not *enforce-setting-access-checks*)
      (nil? api/*current-user-id*)
      api/*is-superuser?*
      (and (contains? non-admin-write-visibilities (:visibility setting))
           (or (has-advanced-setting-access?)
               (allows-user-local-values? setting)))))

(defn- munge-setting-name
  "Munge names so that they are legal for bash. Only allows for alphanumeric characters,  underscores, and hyphens."
  [setting-nm]
  (str/replace (name setting-nm) #"[^a-zA-Z0-9_-]*" ""))

(defn env-var-name
  "Get the env var corresponding to `setting-definition-or-name`. (This is used primarily for documentation purposes)."
  ^String [setting-definition-or-name]
  (str "MB_" (-> (setting-name setting-definition-or-name)
                 munge-setting-name
                 (str/replace "-" "_")
                 u/upper-case-en)))

(def ^:private env-var-translation-cache
  "A simple cache for remembering the translation of setting name `:foo-bar?` to Environ-style key `:mb-foo-bar`."
  (atom {}))

(defn setting-env-map-name
  "Correctly translate a setting to the keyword it will be found at in [[env/env]]."
  [setting-definition-or-name]
  (let [sname (setting-name setting-definition-or-name)]
    (or (@env-var-translation-cache sname)
        ((swap! env-var-translation-cache assoc sname (keyword (str "mb-" (munge-setting-name sname)))) sname))))

(defn env-var-source
  "Which env var supplies `setting-definition-or-name`'s value and what it holds, as `[env-var-name value]`, or nil
  when no env var supplies one.

  The name of the Setting is converted to uppercase and dashes to underscores; for example, a setting named
  `default-domain` can be set with the env var `MB_DEFAULT_DOMAIN`. Note that this strips out characters that are not
  legal for shells. Setting `foo-bar?` will expect to find the key `:mb-foo-bar` which will be sourced from the
  environment variable `MB_FOO_BAR`.

  When the primary env var is truly absent (nil from environ) and the setting has a `:deprecated-name`, the env var
  derived from that name is checked as a fallback, and is the one named -- so a message about the value points at
  the variable the operator actually set. An empty string for the primary env var means \"explicitly unset\" and
  blocks the fallback.

  Prefer [[env-var-value]] unless the name is needed too."
  [setting-definition-or-name]
  (let [setting (resolve-setting setting-definition-or-name)]
    (when (and (allows-site-wide-values? setting)
               (allows-setting-via-env? setting))
      (if-let [v (env/env (setting-env-map-name setting))]
        ;; primary env var is set — use it only if non-empty
        (when-let [v (not-empty v)]
          [(env-var-name setting) v])
        ;; primary env var is absent — try deprecated name
        (when-let [deprecated-name (:deprecated-name setting)]
          (when-let [v (not-empty (env/env (setting-env-map-name deprecated-name)))]
            [(env-var-name deprecated-name) v]))))))

(defn env-var-value
  "Get the value of `setting-definition-or-name` from the corresponding env var, if any.
  See [[env-var-source]], which this reads the value half of."
  ^String [setting-definition-or-name]
  (second (env-var-source setting-definition-or-name)))

(defn log-deprecated-env-var-usage!
  "Log warnings for any settings currently using a deprecated env var name.
  Should be called during startup after all settings are registered."
  []
  (doseq [[_ setting] @registered-settings
          :when (:deprecated-name setting)
          :when (and (allows-site-wide-values? setting)
                     (allows-setting-via-env? setting))
          :let [legacy-v (not-empty (env/env (setting-env-map-name (:deprecated-name setting))))]
          :when legacy-v]
    (let [primary-env (env-var-name setting)
          legacy-env  (env-var-name (:deprecated-name setting))
          primary-v   (not-empty (env/env (setting-env-map-name setting)))]
      (cond
        (and primary-v (not= primary-v legacy-v))
        (log/warnf "%s and deprecated %s have conflicting values; using %s. Remove %s."
                   primary-env legacy-env primary-env legacy-env)

        primary-v
        (log/warnf "%s and deprecated %s are both set. Remove %s."
                   primary-env legacy-env legacy-env)

        :else
        (log/warnf "Deprecated %s is set; rename it to %s."
                   legacy-env primary-env)))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *disable-init* false)

(declare get)
(declare set!)

(defn read-setting
  "Fetch the value of `setting-definition-or-name`. What this means depends on the Setting's `:getter`; by default, this
  looks for first for a corresponding env var, then checks the cache, then returns the default value of the Setting,
  if any.

  Note: This will bypass initialization, i.e. it could return nil for a nonce"
  [setting-definition-or-name]
  (binding [*disable-init* true]
    (get setting-definition-or-name)))

(defn- app-db-or-cache-value
  "Look up a single setting key in the app DB or its cache. Returns the raw (possibly empty) string, or nil."
  ^String [setting-name-str]
  (if config/*disable-setting-cache*
    (settings.db/setting-value setting-name-str)
    (let [cache-state (setting.cache/current-state)]
      ;; gotcha - returns immediately if another process is restoring it, i.e. before it's been populated
      (setting.cache/restore-cache-if-needed! :state cache-state)
      (let [cache (setting.cache/cache cache-state)]
        (if (nil? cache)
          ;; nil if we returned early above, and the cache is still being restored - in that case hit the db
          (settings.db/setting-value setting-name-str)
          (core/get cache setting-name-str))))))

(defn- stored-value
  "Look up a single setting key as this thread's transaction sees it, or in the app DB or its cache. Returns the raw
  (possibly empty) string, or nil."
  ^String [setting-name-str]
  (if-some [values (when-not config/*disable-setting-cache* (setting.cache/transaction-view))]
    (core/get values setting-name-str)
    (app-db-or-cache-value setting-name-str)))

(defn- db-or-cache-value*
  "Look up a single setting key in the snapshot of this thread's grouped read, or with [[stored-value]] outside one.
  Returns the raw (possibly empty) string, or nil."
  ^String [setting setting-name-str]
  (if-some [values (setting.snapshot/current-snapshot)]
    ;; A Setting with `:cache? false` is read afresh. Binding `*disable-setting-cache*` isn't a reason to: it made
    ;; [[take-snapshot]] read the app DB already.
    (if (:cache? setting)
      (core/get values setting-name-str)
      (settings.db/setting-value setting-name-str))
    (stored-value setting-name-str)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *deprecated-db-key-warned*
  "Set of deprecated DB keys that have already triggered a warning. Dynamic so tests can rebind it."
  (atom #{}))

(defn- db-or-cache-value
  "Get the value, if any, of `setting-definition-or-name` from the DB (using / restoring the cache as needed).
  When the primary key is absent and the setting has a `:deprecated-name`, the deprecated key is checked as a fallback."
  ^String [setting-definition-or-name]
  (let [setting (resolve-setting setting-definition-or-name)]
    ;; cannot use db (and cache populated from db) if db is not set up
    (when (and (app-db/db-is-set-up?) (allows-site-wide-values? setting))
      (or (not-empty (db-or-cache-value* setting (setting-name setting)))
          (when-let [deprecated-name (:deprecated-name setting)]
            (when-let [v (not-empty (db-or-cache-value* setting (setting-name deprecated-name)))]
              (let [dep-key (setting-name deprecated-name)
                    [old-warned _] (swap-vals! *deprecated-db-key-warned* conj dep-key)]
                (when-not (contains? old-warned dep-key)
                  (log/warnf "Deprecated setting key %s found in database; set %s to move its value to the new key."
                             dep-key (setting-name setting))))
              v))))))

(defn db-stored-value
  "Return the raw value persisted in the DB/cache for `setting-definition-or-name`, or nil if none.

  Unlike [[get-raw-value]], this does not consult user-local values, database-local values, env vars, defaults, or
  init functions."
  ^String [setting-definition-or-name]
  (db-or-cache-value setting-definition-or-name))

(defonce ^:private ^ReentrantLock init-lock (ReentrantLock.))

(declare get-raw-value)

(def ^:private initializing-key
  (system/mutable-component-handle ::initializing-key (constantly nil)))

(defn- recover-initialized-value
  "After a duplicate insert, read the winner. Another node may also be converting the legacy row, so retry
  transient conflicts and check for an authenticated value on each attempt."
  [setting-key read-stored initialize! cause]
  (cluster-lock/with-cluster-lock {:lock ::init-setting, :retry-transient? true}
    (if-some [stored (binding [config/*disable-setting-cache* true] (read-stored))]
      (do (setting.cache/restore-cache!)
          stored)
      ;; H2's cluster lock alone does not open a transaction.
      (t2/with-transaction [_conn]
        (setting.cache/write-in-transaction!
         (fn [_]
           (let [result (app-db/migrate-legacy-setting! setting-key)
                 stored (binding [config/*disable-setting-cache* true] (read-stored))]
             (when (and (nil? stored) (not= :empty result))
               (throw (ex-info (format (str "Cannot initialize the setting %s: an older version of Metabase stored an "
                                            "unreadable legacy value for it. Check that MB_ENCRYPTION_SECRET_KEY is "
                                            "right, and that MB_DISABLE_LEGACY_STARTUP_ENCRYPTION is not set.")
                                       setting-key)
                               {:setting-key setting-key}
                               cause)))
             {setting-key stored}))
         true)
        (or (core/get (setting.cache/transaction-view) setting-key)
            (initialize!))))))

(defn- init!
  "Initialize a setting that read no value, returning its raw value, as [[get-raw-value]] does."
  [setting-definition-or-name]
  (let [{:keys [init] :as setting} (resolve-setting setting-definition-or-name)
        ;; the raw value, not the getter's: a custom getter may mask it, and the caller may be reading past the mask
        read-stored                #(binding [*disable-init* true]
                                      (get-raw-value setting))
        ;; H2's cluster lock is local too, but a waiter waits for it without a limit. The other databases need no second
        ;; lock, and one would stall them: a transaction that initialized a setting holds the cluster lock until it
        ;; ends, so to initialize another it would wait for a thread that holds this lock, until that thread gives up on
        ;; the cluster lock and fails.
        local-lock?                #(= (app-db/db-type) :h2)
        generated                  (delay (init))
        initialize!                (fn []
                                     (when-some [value @generated]
                                       ;; Use the normal setter and audit path, but never overwrite a competing value.
                                       #_{:clj-kondo/ignore [:discouraged-var]}
                                       (mutable/with-bindings {initializing-key (setting-name setting)}
                                         (metabase.settings.models.setting/set! setting value :bypass-read-only? true))))]
    (when init
      (when (not (app-db/db-is-set-up?))
        (throw (ex-info "Cannot initialize setting before the db is set up" {:setting setting})))
      ;; We do not need to interact with the settings cache state's `:restore-lock`, as it is OK to race with it.
      (if-not (or (not (local-lock?)) (.tryLock init-lock 30 TimeUnit/SECONDS))
        (throw (ex-info "Unable to get initialization lock" {:setting setting-definition-or-name}))
        (try
          (u/or-with some?
            ;; another thread may have initialized it while this one waited for the lock
            (read-stored)
            ;; another instance may have initialized it since this one loaded its cache, or be doing so now, and the
            ;; write below would overwrite its value: under a lock every instance takes, read the app DB itself, and
            ;; make a value only when it holds none.
            ;; On MariaDB Galera the lock doesn't reach other nodes and the losing write fails as a deadlock, so retry
            ;; it: the retry reads the app DB again, and finds the winner's value.
            (try
              (cluster-lock/with-cluster-lock {:lock ::init-setting, :retry-transient? true}
                (if-some [stored (binding [config/*disable-setting-cache* true]
                                   (read-stored))]
                  (do
                    ;; so later reads find it without coming back here
                    (setting.cache/restore-cache!)
                    stored)
                  (initialize!)))
              (catch Throwable e
                ;; A node outside the lock may have committed before our insert. Read after the failed transaction.
                (if (sql-errors/duplicate-key? e)
                  (recover-initialized-value (setting-name setting) read-stored initialize! e)
                  (throw e)))))
          (finally
            (when (local-lock?)
              (.unlock init-lock))))))))

(defn- realize
  "Parsing a setting may result in a lazy value. Use this to ensure we finish parsing."
  [value]
  (when (coll? value)
    (dorun (map realize value)))
  value)

(defn default-value
  "Get the `:default` value of `setting-definition-or-name` if one was specified."
  [setting-definition-or-name]
  (let [{:keys [default]} (resolve-setting setting-definition-or-name)]
    default))

(defmacro ^:private or-some [& clauses]
  ;; Like `clojure.core/or` but for the first non-nil value.
  (let [[x & rst] clauses]
    (if (empty? rst)
      x
      `(if-some [x# ~x] x# (or-some ~@rst)))))

(defn get-raw-value
  "Get the raw value of a Setting from wherever it may be specified. Value is fetched by trying the following sources in
  order:

  1. From [[*user-local-values*]] if this Setting is allowed to have User-local values
  2. From [[*database-local-values*]] if this Setting is allowed to have Database-local values
  3. From the corresponding env var (excluding empty string values)
  4. From the application database (i.e., set via the admin panel) (excluding empty string values)
  5. The default value, if one was specified

  !!!!!!!!!! The value returned MAY OR MAY NOT be a String depending on the source !!!!!!!!!!

  This is the underlying function powering all the other getters such as methods of [[get-value-of-type]]. These
  getter functions *must* be coded to handle either String or non-String values. You can use the three-arity version
  of this function to do that.

  Three-arity version can be used to specify how to parse non-empty String values (`parse-fn`) and under what
  conditions values can be returned directly (`pred`) -- see [[get-value-of-type]] for `:boolean` for example usage."
  ([setting-definition-or-name]
   (let [setting (resolve-setting setting-definition-or-name)]
     (or-some (user-local-value setting)
              (database-local-value setting)
              (env-var-value setting)
              (db-or-cache-value setting)
              (:default setting)
              (when (and (:init setting) (not *disable-init*))
                (init! setting)))))

  ([setting-definition-or-name pred parse-fn]
   (let [parse     (fn [v]
                     (try
                       (realize (parse-fn v))
                       (catch Throwable e
                         (let [{setting-name :name} (resolve-setting setting-definition-or-name)]
                           (throw (ex-info (tru "Error parsing Setting {0}: {1}" setting-name (ex-message e))
                                           {:setting setting-name}
                                           e))))))
         raw-value (get-raw-value setting-definition-or-name)
         v         (cond-> raw-value
                     (string? raw-value) parse)]
     (when (pred v)
       v))))

(defn get-raw-value-source
  "Get the source of the raw value of a Setting from wherever it may be specified.
  Priority order is specified in `get-raw-value`."
  ([setting-definition-or-name]
   (let [setting (resolve-setting setting-definition-or-name)]
     (cond
       (some? (user-local-value setting)) :user-local
       (some? (database-local-value setting)) :database-local
       (some? (env-var-value setting)) :env
       (some? (db-or-cache-value setting)) :database
       (some? (:default setting)) :default
       :else nil))))

(defmulti get-value-of-type
  "Get the value of `setting-definition-or-name` as a value of type `setting-type`. This is used as the default getter
  for Settings with `setting-type`.

  Impls should call [[get-raw-value]] to get the underlying possibly-serialized value and parse it appropriately if it
  comes back as a String; impls should only return values that are of the correct type (e.g. the `:boolean` impl
  should only return [[Boolean]] values)."
  {:arglists '([setting-type setting-definition-or-name])}
  (fn [setting-type _]
    (keyword setting-type)))

(defmethod get-value-of-type :string
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name string? identity))

(mu/defn string->boolean :- [:maybe :boolean]
  "Interpret a `string-value` of a Setting as a boolean."
  [string-value :- [:maybe :string]]
  (when (seq string-value)
    (case (u/lower-case-en string-value)
      "true"  true
      "false" false
      (throw (Exception.
              (tru "Invalid value for string: must be either \"true\" or \"false\" (case-insensitive)."))))))

(defn- csv-entries
  "The entries in `row`, a parsed CSV row or a list of values, as strings without surrounding spaces or blank entries."
  [row]
  (into [] (comp (map (comp str/trim str)) (remove str/blank?)) row))

(defn- csv-rows
  "The rows of `csv-string`, lazily, without blank rows after the first.
   Realizing a row that is not valid CSV throws."
  [csv-string]
  (let [rows (csv/read-csv csv-string)]
    (lazy-seq
     ;; `first` and `rest`, not destructuring, which would parse the second row too.
     (when-let [rows (seq rows)]
       (cons (first rows) (remove #(every? str/blank? %) (rest rows)))))))

(defn- parse-string-value
  "The value of `setting-type` that its stored string form `string-value` encodes."
  [setting-type ^String string-value]
  (case (keyword setting-type)
    :boolean                     (string->boolean string-value)
    (:integer :positive-integer) (Long/parseLong string-value)
    :double                      (Double/parseDouble string-value)
    :keyword                     (keyword string-value)
    :timestamp                   (u.date/parse string-value)
    :json                        (json/decode+kw string-value)
    ;; Only the first line is read. [[validate-settings-formatting!]] warns about the rest of an env var.
    :csv                         (some-> (first (csv/read-csv string-value)) csv-entries)
    string-value))

(defn- random-uuid-str []
  (str (random-uuid)))

;; This base allows the bundling of a number of attributes together. In some sense it is defining a subtype / mixin.
(def uuid-nonce-base
  "A random uuid value that should never change again"
  {:type   :string
   :setter :none
   :audit  :never
   :init   random-uuid-str})

;; Strings are parsed as follows:
;;
;; * `true`  if *lowercased* string value is `true`
;; * `false` if *lowercased* string value is `false`.
;; * Otherwise, throw an Exception.
(defmethod get-value-of-type :boolean
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name boolean? (partial parse-string-value :boolean)))

(defmethod get-value-of-type :integer
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name integer? (partial parse-string-value :integer)))

(defmethod get-value-of-type :positive-integer
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name pos-int? (partial parse-string-value :positive-integer)))

(defmethod get-value-of-type :double
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name double? (partial parse-string-value :double)))

(defmethod get-value-of-type :keyword
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name keyword? (partial parse-string-value :keyword)))

(defmethod get-value-of-type :timestamp
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name #(instance? Temporal %) (partial parse-string-value :timestamp)))

(defmethod get-value-of-type :json
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name coll? (partial parse-string-value :json)))

(defmethod get-value-of-type :csv
  [_setting-type setting-definition-or-name]
  (get-raw-value setting-definition-or-name sequential? (partial parse-string-value :csv)))

(defn- default-getter-for-type [setting-type]
  (partial get-value-of-type (keyword setting-type)))

(defn- throw-or-log
  "Given an error that should never happen, throw it for us, log it for customers."
  [e]
  (if config/is-prod? (log/warn (ex-message e)) (throw e)))

(defn get
  "Fetch the value of `setting-definition-or-name`. What this means depends on the Setting's `:getter`; by default, this
  looks for first for a corresponding env var, then checks the cache, then returns the default value of the Setting,
  if any.

  Note: If the setting has an initializer, and this is the first time accessing, a value will be generated and saved
  unless *disable-init* has been bound to a truthy value."
  [setting-definition-or-name]
  (let [setting-def                       (resolve-setting setting-definition-or-name)
        {:keys [getter enabled? feature]} setting-def
        disable-cache?                    (or config/*disable-setting-cache* (not (:cache? setting-def)))]
    ;; Reading database-local settings is failure prone, so catch easy mistakes.
    (when (= :only (:database-local setting-def))
      (cond
        (not *database-local-values*)
        (throw-or-log
         (ex-info (format "Trying to read database-local setting %s without surrounding [[setting/with-database]] call."
                          (:name setting-def))
                  {:setting setting-def}))

        ;; This likely means we're in a test using hand-crafted metadata. Just stub the instance too.
        (and (:enabled-for-db? setting-def) (not *database*))
        (log/warnf "Skipping enabled-for-db? check for %s as we don't have the underlying toucan2 db instance."
                   (:name setting-def))))
    (if (or (and feature (not (has-feature? feature)))
            (and enabled? (not (enabled?)))
            (and *database* (disabled-for-db-reasons? setting-def *database*)))
      (:default setting-def)
      (if (= config/*disable-setting-cache* disable-cache?) ;; Optimization: only bind dynvar if necessary.
        (getter)
        (binding [config/*disable-setting-cache* disable-cache?]
          (getter))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                      set!                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(declare create-setting! update-setting! delete-setting! write-setting-value)

(defn- initialize-row! [setting-name new-value]
  ;; Never overwrite a value inserted by an older node during a rolling upgrade.
  (let [columns (write-setting-value {:key setting-name :value new-value})]
    (when (zero? (settings.db/initialize-empty-setting! setting-name (dissoc columns :key)))
      ;; A duplicate here means another writer won. Let init! reread after rollback.
      (create-setting! setting-name new-value))))

(defn- update-existing-setting! [setting-name new-value]
  ;; Toucan can skip an unchanged row. Only treat a zero count as success if the value is actually there.
  (or (pos? (update-setting! setting-name new-value))
      (= new-value (settings.db/setting-value setting-name))))

(defn- set-new-setting!
  "Insert a new row for a Setting. Used internally by [[set-value-of-type!]] for `:string` below; do not use directly."
  [setting-name new-value]
  (try
    ;; A concurrent insert can win after the batch reads its first snapshot. On Postgres a failed statement
    ;; aborts the transaction, so roll back to a savepoint before trying the update.
    (if (app-db/in-transaction?)
      (t2/with-transaction [_conn]
        (create-setting! setting-name new-value))
      (create-setting! setting-name new-value))
    (catch Throwable e
      (when-not (and (sql-errors/duplicate-key? e)
                     (update-existing-setting! setting-name new-value))
        (throw e)))))

(defn obfuscated-value?
  "Whether `v` looks like a value already obfuscated by [[obfuscate-value]], i.e. the client echoed back a masked
  value rather than entering a new one.

  `(?s)` so the trailing `.` can also match newlines, e.g. JSON file contents that end with a newline."
  [v]
  (when (seq v)
    (boolean (re-matches #"(?s)^\*{10}.{2}$" v))))

(defn obfuscate-value
  "Obfuscate the value of sensitive Setting. We'll still show the last 2 characters so admins can still check that the
  value is what's expected (e.g. the correct password).

    (obfuscate-value \"sensitivePASSWORD123\") ;; -> \"**********23\""
  [s]
  (str "**********" (str/join (take-last 2 (str s)))))

(defmulti set-value-of-type!
  "Set the value of a `setting-type` `setting-definition-or-name`. A `nil` value deletes the current value of the
  Setting (when set in the application database). Returns `new-value`.

  Impls of this method should ultimately call the implementation for `:string`, which handles the low-level logic of
  updating the cache and application database."
  {:arglists '([setting-type setting-definition-or-name new-value])}
  (fn [setting-type _ _]
    (keyword setting-type)))

(defn- write-rows!
  "Store `new-value`, a non-empty string or nil, in the app DB rows of `setting`, given the stored `values` by name.
  Returns the change, as a map of setting name to string or nil."
  [setting new-value values]
  (let [setting-name (setting-name setting)]
    (cond
      (= setting-name @initializing-key)
      (do (initialize-row! setting-name new-value)
          {setting-name new-value})

      (nil? new-value)
      ;; also clear the deprecated-name key so that fallback doesn't resurface an old value
      (let [names (cond-> [setting-name]
                    (:deprecated-name setting) (conj (core/name (:deprecated-name setting))))]
        (run! delete-setting! names)
        (zipmap names (repeat nil)))

      :else
      (do
        ;; Another transaction can delete a row after the first write loaded the transaction view.
        (when-not (and (contains? values setting-name)
                       (update-existing-setting! setting-name new-value))
          (set-new-setting! setting-name new-value))
        {setting-name new-value}))))

(defn- write-raw-to-app-db!
  "Store `new-value`, a non-empty string or nil, as the raw value of `setting` in the app DB and its cache. Inside a
  transaction, the cache takes it when the transaction commits."
  [setting new-value]
  ;; Settings that don't use the cache leave the `last-updated` marker alone, because a new one makes other instances
  ;; reload theirs needlessly.
  (let [cached? (:cache? setting)]
    (if (app-db/in-transaction?)
      (setting.cache/write-in-transaction! #(write-rows! setting new-value %) cached?)
      (do
        ;; always update the cache entirely when updating a Setting.
        (setting.cache/restore-cache!)
        (let [writes (cond-> (write-rows! setting new-value (setting.cache/cache))
                       cached? (assoc setting.cache/settings-last-updated-key nil))]
          (try
            ;; A reload between invalidating the marker and publishing the writes could confirm a mixed cache.
            (setting.cache/update-cache! writes)
            (finally
              ;; a change handler can throw, but the rows are stored, so other instances still need to hear of them
              (when cached?
                (setting.cache/update-settings-last-updated!)))))))))

(defn- check-write-allowed [setting]
  (when (setting.snapshot/current-snapshot)
    (throw (ex-info "Settings can't be written during a grouped read" {:setting (:name setting)}))))

(mu/defmethod set-value-of-type! :string
  [_setting-type setting-definition-or-name new-value :- [:maybe :string]]
  (let [new-value                         (when (seq new-value)
                                            new-value)
        {:keys [sensitive? deprecated]
         :as setting}                     (resolve-setting setting-definition-or-name)
        obfuscated?                       (and sensitive? (obfuscated-value? new-value))
        setting-name                      (setting-name setting)]
    ;; if someone attempts to set a sensitive setting to an obfuscated value (probably via a misuse of the `set-many!` function, setting values that have not changed), ignore the change. Log a message that we are ignoring it.
    (if obfuscated?
      (log/infof "Attempted to set Setting %s to obfuscated value. Ignoring change." setting-name)
      (do
        (when (and deprecated (not (nil? new-value)))
          (log/warnf "Setting %s is deprecated as of Metabase %s and may be removed in a future version."
                     setting-name deprecated))
        (when (and
               (= :only (:user-local setting))
               (not (should-set-user-local-value? setting)))
          (log/warnf "Setting %s can only be set in a user-local way, but there are no *user-local-values*." setting-name))
        ;; Some callers use set-value-of-type! directly.
        (check-write-allowed setting)
        (if (should-set-user-local-value? setting)
          ;; If this is user-local and this is being set in the context of an API call, we don't want to update the
          ;; site-wide value or write or read from the cache
          (set-user-local-value! setting-name new-value)
          (do
            (check-site-wide-value-allowed setting)
            (write-raw-to-app-db! setting new-value)))
        ;; Now return the `new-value`.
        new-value))))

(defmethod set-value-of-type! :keyword
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type!
   :string setting-definition-or-name
   (u/qualified-name new-value)))

(defmethod set-value-of-type! :boolean
  [setting-type setting-definition-or-name new-value]
  (if (string? new-value)
    (set-value-of-type! setting-type setting-definition-or-name (string->boolean new-value))
    (let [s (case new-value
              true  "true"
              false "false"
              nil   nil)]
      (set-value-of-type! :string setting-definition-or-name s))))

(defmethod set-value-of-type! :integer
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type!
   :string setting-definition-or-name
   (when new-value
     (assert (or (integer? new-value)
                 (and (string? new-value)
                      (re-matches #"^-?\d+$" new-value))))
     (str new-value))))

(defmethod set-value-of-type! :positive-integer
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type!
   :string setting-definition-or-name
   (when new-value
     (assert (or (pos-int? new-value)
                 (and (string? new-value)
                      (re-matches #"^[1-9]\d*$" new-value))))
     (str new-value))))

(defmethod set-value-of-type! :double
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type!
   :string setting-definition-or-name
   (when new-value
     (assert (or (number? new-value)
                 (and (string? new-value)
                      (re-matches #"[+-]?([0-9]*[.])?[0-9]+" new-value))))
     (str new-value))))

(defmethod set-value-of-type! :json
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type!
   :string setting-definition-or-name
   (some-> new-value json/encode)))

(defmethod set-value-of-type! :timestamp
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type!
   :string
   setting-definition-or-name
   (when (some? new-value) ; nils are written through directly
     ;; But if there is a value, then it must be one we can coerce to a timestamp.
     (if-let [timestamp (u.time/coerce-to-timestamp new-value)]
       (u.date/format timestamp)
       (throw (ex-info "Malformed value for :timestamp setting" {:value new-value}))))))

(defn csv-string-entries
  "The entries in `csv-string`, a CSV string of one line, without surrounding spaces or blank entries.
   This is how a `:csv` setting reads a string it is given to store, so a custom setter can check the entries first.
   Throws a 400 for a string that is not valid CSV or spans several lines."
  [csv-string]
  (let [rows (try
               (doall (csv-rows csv-string))
               (catch Exception _
                 ;; Leave the parse error out: it can quote part of the value, which may be secret.
                 (throw (ex-info (tru "Invalid comma-separated value.") {:status-code 400}))))]
    ;; Every read of a `:csv` value parses only its first line, so storing more would silently drop the rest.
    (when (next rows)
      (throw (ex-info (tru "Put comma-separated values on one line.") {:status-code 400})))
    (csv-entries (first rows))))

(defn- serialize-csv
  "The stored form of `value`, a list of entries or a CSV string of one line.
   Returns nil, which stores nothing so the default applies, for nil or a value with no entries, such as `[]` or `,`.
   Any other value is stored as printed.
   Throws a 400 for a string that is not valid CSV or spans several lines."
  [value]
  (cond
    (string? value)
    (serialize-csv (csv-string-entries value))

    (sequential? value)
    (let [entries (csv-entries value)]
      (when (seq entries)
        (with-open [writer (StringWriter.)]
          ;; Write the row without its line ending. An entry with a newline in it is quoted, so it stays in this row.
          (csv/write-csv writer [entries] :newline :lf)
          (str/replace (str writer) #"\n\z" ""))))

    (nil? value)
    nil

    :else
    (str value)))

(defmethod set-value-of-type! :csv
  [_setting-type setting-definition-or-name new-value]
  (set-value-of-type! :string setting-definition-or-name (serialize-csv new-value)))

(defn- default-setter-for-type [setting-type]
  (partial set-value-of-type! (keyword setting-type)))

(defn- audit-setting-change!
  [{:keys [name audit sensitive?]} previous-value new-value]
  (let [maybe-obfuscate #(cond-> % sensitive? obfuscate-value)]
    (events/publish-event!
     :event/setting-update
     {:details (merge {:key name}
                      (when (not= audit :no-value)
                        {:previous-value (maybe-obfuscate previous-value)
                         :new-value      (maybe-obfuscate new-value)}))
      :user-id api/*current-user-id*
      :model  :model/Setting})))

(defn- should-audit?
  "Returns true if the setting change should be written to the `audit_log`."
  [setting]
  (not= (:audit setting) :never))

(defn- set-with-audit-logging!
  "Calls the setting's setter with `new-value`, and then writes the change to the `audit_log` table if necessary."
  [{:keys [getter audit setter] setting-type :type :as setting} new-value bypass-read-only?]
  (let [setter (if (and bypass-read-only? (= :none setter))
                 (partial set-value-of-type! setting-type setting)
                 setter)]
    (if (should-audit? setting)
      ;; read with initialization disabled: initializing calls this function, so a read that initializes recurses
      (let [audit-value-fn #(binding [*disable-init* true]
                              (condp = audit
                                :no-value nil
                                :raw-value (get-raw-value setting)
                                :getter (getter)))
            previous-value (audit-value-fn)]
        (u/prog1 (setter new-value)
          (audit-setting-change! setting previous-value (audit-value-fn))))
      (setter new-value))))

(defn validate-settable
  "Check whether the given setting can be set, in general. For :database-local writes use [[validate-settable-for-db]]"
  ([setting]
   (validate-settable setting false))
  ([setting-definition-or-name bypass-read-only?]
   (let [{:keys [setter enabled? feature] :as setting} (resolve-setting setting-definition-or-name)
         s-name (setting-name setting)]
     (when (and feature (not (has-feature? feature)))
       (throw (ex-info (tru "Setting {0} is not enabled because feature {1} is not available" s-name feature)
                       {:status-code   402
                        :status        "error-premium-feature-not-available"
                        :setting       s-name
                        :feature       feature
                        :response/keys #{:status}})))
     (when (and enabled? (not (enabled?)))
       (throw (ex-info (tru "Setting {0} is not enabled" s-name)
                       {:status-code 400
                        :setting     s-name})))
     (when-not (current-user-can-access-setting? setting)
       (throw (ex-info (tru "You do not have access to the setting {0}" s-name)
                       {:status-code 400
                        :setting     s-name})))
     (when-not bypass-read-only?
       (when (= setter :none)
         (throw (UnsupportedOperationException. (tru "You cannot set {0}; it is a read-only setting." s-name))))))))

(defn validate-driver-feature-for-db
  "Throws a 400 unless `database`'s driver has the driver feature the setting needs, as `driver-supports?` answers it."
  [setting-definition-or-name database driver-supports?]
  (let [{:keys [driver-feature] :as setting} (resolve-setting setting-definition-or-name)
        s-name (setting-name setting)]
    (when (and driver-feature (not (driver-supports? database driver-feature)))
      (throw (ex-info (tru "Setting {0} requires driver feature {1}, but the database does not support it" s-name driver-feature)
                      {:status-code      400
                       :setting          s-name
                       :required-feature driver-feature
                       :database-id      (:id database)})))))

(defn validate-settable-for-db
  "Throws a 400 unless the setting can be set on `database`, the Database as the write leaves it: a `:string` setting
  holds a string, its driver has the setting's driver feature, and the setting's `:enabled-for-db?` gives no reason
  against it other than warnings."
  [setting-definition-or-name database driver-supports?]
  (let [setting (resolve-setting setting-definition-or-name)
        s-name  (setting-name setting)
        value   (get-in database [:settings (keyword s-name)])]
    (when (and (= :string (:type setting)) (some? value) (not (string? value)))
      (throw (ex-info (tru "Setting {0} must be a string." s-name)
                      {:status-code 400
                       :setting     s-name
                       :database-id (:id database)})))
    (validate-driver-feature-for-db setting database driver-supports?)
    ;; Warnings are only for display and shouldn't block writing the setting.
    ;; They imply that the setting won't work until the issue is resolved, but often it is a transient problem.
    (when-let [reasons (disabled-for-db-reasons setting database)]
      (when (not-every? warning? reasons)
        (throw (ex-info (tru "Setting {0} is not enabled for this database" s-name)
                        {:status-code 400
                         :setting     s-name
                         :database-id (:id database)
                         :reasons     reasons}))))))

(defn set!
  "Set the value of `setting-definition-or-name`. What this means depends on the Setting's `:setter`; by default, this
  just updates the Settings cache and writes its value to the DB.

    (set :mandrill-api-key \"xyz123\")

  Style note: prefer using the setting directly instead:

    (mandrill-api-key \"xyz123\")

  This method will throw an exception if trying to update a read-only setting, unless `:bypass-read-only?` is set."
  [setting-definition-or-name new-value & {:keys [bypass-read-only?]}]
  (let [{:keys [cache?] :as setting} (resolve-setting setting-definition-or-name)
        new-value                    (cond-> new-value
                                       (and (= (:type setting) :json) (coll? new-value))
                                       walk/keywordize-keys)]
    ;; Custom setters can have side effects before they reach the storage layer.
    (check-write-allowed setting)
    (validate-settable setting bypass-read-only?)
    (binding [config/*disable-setting-cache* (not cache?)]
      (set-with-audit-logging! setting new-value bypass-read-only?))))

(defn set-string!
  "Sets `setting-definition-or-name` with [[set!]] to the value of its type that `string-value`, the stored string form
  [[exportable-settings]] exports, encodes, unless the application database already stores `string-value`; throws when
  an environment variable sets the setting."
  [setting-definition-or-name string-value]
  (let [setting      (resolve-setting setting-definition-or-name)
        string-value (not-empty string-value)]
    (when (not= string-value (db-stored-value setting))
      (when-let [[env-var] (env-var-source setting)]
        (throw (ex-info (tru "Setting {0} is set by the environment variable {1}." (setting-name setting) env-var)
                        {:status-code 400
                         :setting     (setting-name setting)})))
      (metabase.settings.models.setting/set! setting (some->> string-value (parse-string-value (:type setting)))))))

(defn- extract-encryption-or-default
  "Encryption is turned off or on according to (in order of preference):

  - the value you specify in `defsetting`,

  - ON for settings marked as `sensitive?`

  - OFF for types unlikely to contain secrets. As of this writing, that's booleans, numbers, keywords, and timestamps

  If none of these conditions are met (a non-`:sensitive?` string/json/csv value you're storing in the database, and
  you didn't provide a value) then we'll throw an exception telling you that you need to provide it. This way, when we
  add new settings, we'll think about their sensitivity level and make a conscious decision about whether they need to
  be encrypted or not."
  [setting]
  (or
   (:encryption setting)
   ;; NOTE: if none of the below conditions is met, users of `defsetting` will be required to
   ;; provide a value for `:encryption`.
   ;;
   ;; if a setting is `:sensitive?`, default to encrypting it
   (when (:sensitive? setting)
     :when-encryption-key-set)
   ;; if the setting isn't a type likely to contain secrets, default to plaintext
   (when (contains? #{:boolean :integer :positive-integer :double :keyword :timestamp} (:type setting))
     :no)
   (throw (ex-info (trs "`:encryption` is a required option for setting {0}" (:name setting))
                   {:setting setting}))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               register-setting!                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- with-default-accessors
  "`definition` as a [[setting.definition/Definition]], with the default getter and setter unless `options` has its own.
  They take the finished definition, accessors included, so calling them looks nothing up by name."
  [options {setting-type :type, :as definition}]
  (let [self   (volatile! nil)
        getter (default-getter-for-type setting-type)
        setter (default-setter-for-type setting-type)]
    (vreset! self (merge (setting.definition/map->Definition definition)
                         {:getter (fn [] (getter @self))
                          :setter (fn [new-value] (setter @self new-value))}
                         (select-keys options [:getter :setter])))))

(defn register-setting!
  "Register a new Setting with a map of [[SettingDefinition]] attributes. Returns its definition, a
  [[setting.definition/Definition]] with defaults for the rest. This is used internally by [[defsetting]]; you
  shouldn't need to use it yourself."
  [{setting-name :name, setting-ns :namespace, setting-type :type, default :default, :as setting}]
  (let [munged-name (munge-setting-name (name setting-name))]
    (u/prog1 (let [setting-type (mc/assert Type (or setting-type :string))]
               (with-default-accessors
                 setting
                 (merge
                  {:name               setting-name
                   :munged-name        munged-name
                   :namespace          setting-ns
                   :description        nil
                   :doc                nil
                   :type               setting-type
                   :default            default
                   :on-change          nil
                   :custom-getter?     (contains? setting :getter)
                   :init               nil
                   :tag                (default-tag-for-type setting-type)
                   :visibility         :admin
                   :encryption         (extract-encryption-or-default setting)
                   :export?            false
                   :sensitive?         false
                   :cache?             true
                   :feature            nil
                   :database-local     :never
                   :user-local         :never
                   :driver-feature     nil
                   :enabled-for-db?    nil
                   :deprecated-name    nil
                   :deprecated         nil
                   :enabled?           nil
                   :can-read-from-env? true
                   :include-in-list?   true
                   ;; Disable auditing by default for user- or database-local settings
                   :audit              (if (site-wide-only? setting) :no-value :never)}
                  (dissoc setting :name :type :default))))
      (mc/assert SettingDefinition <>)
      (validate-default-value-for-type <>)
      ;; eastwood complains about (setting-name @registered-settings) for shadowing the function `setting-name`
      (when-let [registered-setting (core/get @registered-settings setting-name)]
        (when (not= setting-ns (:namespace registered-setting))
          ;; not i18n'ed because this is supposed to be developer-facing only.
          (throw (ex-info (format "Setting %s already registered in %s. You can remove the old definition with (swap! %s dissoc %s)"
                                  setting-name
                                  (:namespace registered-setting)
                                  `registered-settings
                                  (keyword setting-name))
                          {:existing-setting (dissoc registered-setting :on-change :getter :setter)}))))
      (when-let [same-munge (first (filter (comp #{munged-name} :munged-name)
                                           (vals @registered-settings)))]
        (when (not= setting-name (:name same-munge)) ;; redefinitions are fine
          (throw (ex-info (tru "Setting names would collide: {0} and {1}"
                               setting-name (:name same-munge))
                          {:existing-setting (dissoc same-munge :on-change :getter :setter)
                           :new-setting      (dissoc <> :on-change :getter :setter)}))))
      (when (and (retired-setting-names (name setting-name)) (not *allow-retired-setting-names*))
        (throw (ex-info (tru "Setting name ''{0}'' is retired; use a different name instead" (name setting-name))
                        {:retired-setting-name (name setting-name)
                         :new-setting          (dissoc <> :on-change :getter :setter)})))
      (when (and (allows-user-local-values? setting) (allows-database-local-values? setting))
        (throw (ex-info (tru "Setting {0} allows both user-local and database-local values; this is not supported"
                             setting-name)
                        {:setting setting})))
      (when (and (some? (:default setting)) (:init setting))
        (throw (ex-info (tru "Setting {0} uses both :default and :init options, which are mutually exclusive"
                             setting-name)
                        {:setting setting})))
      (when (and (:enabled? setting) (:feature setting))
        (throw (ex-info (tru "Setting {0} uses both :enabled? and :feature options, which are mutually exclusive"
                             setting-name)
                        {:setting setting})))
      (when (and (:driver-feature setting) (not (database-local-only? setting)))
        (throw (ex-info (tru "Setting {0} requires a driver feature, but is not limited to only database-local values"
                             setting-name)
                        {:setting setting})))
      (when (and (:enabled-for-db? setting) (not (database-local-only? setting)))
        (throw (ex-info (tru "Setting {0} uses :enabled-for-db?, but is not limited to only database-local values"
                             setting-name)
                        {:setting setting})))
      ;; a redefinition may drop or change its deprecated name, so drop the alias it had before
      (swap! settings-by-deprecated-name
             (fn [aliases]
               (cond-> (m/remove-vals #{setting-name} aliases)
                 (:deprecated-name setting) (assoc (name (:deprecated-name setting)) setting-name))))
      (swap! registered-settings assoc setting-name <>))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                defsetting macro                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- setting-fn-docstring [{:keys [default description], setting-type :type, :as setting}]
  ;; indentation below is intentional to make it clearer what shape the generated documentation is going to take.
  (str
   (description) \newline
   \newline
   (format "`%s` is a `%s` Setting. You can get its value by calling:\n" (setting-name setting) setting-type)
   \newline
   (format "    (%s)\n"                                                  (setting-name setting))
   \newline
   "and set its value by calling:\n"
   \newline
   (format "    (%s! <new-value>)\n"                                     (setting-name setting))
   \newline
   (format "You can also set its value with the env var `%s`.\n"         (env-var-name setting))
   \newline
   "Clear its value by calling:\n"
   \newline
   (format "    (%s! nil)\n"                                             (setting-name setting))
   \newline
   (format "Its default value is `%s`."                                  (pr-str default))))

(defn setting-fn-metadata
  "Impl for [[defsetting]]. Create metadata for [[setting-fn]]."
  [getter-or-setter {:keys [tag deprecated], :as setting}]
  {:arglists   (case getter-or-setter
                 :getter (list (with-meta [] {:tag tag}))
                 :setter (list (with-meta '[new-value] {:tag tag})))
   :deprecated deprecated
   :doc        (setting-fn-docstring setting)})

(defn setting-fn
  "Impl for [[defsetting]]. Create the automatically defined `getter-or-setter` function for Settings defined
  by [[defsetting]]."
  [getter-or-setter setting]
  (case getter-or-setter
    :getter (fn setting-getter* []
              (get setting))
    :setter (fn setting-setter* [new-value]
              ;; need to qualify this or otherwise the reader gets this confused with the set! used for things like
              ;; (set! *warn-on-reflection* true)
              ;; :refer-clojure :exclude doesn't seem to work in this case
              (metabase.settings.models.setting/set! setting new-value))))

;; The next few functions are for validating the Setting description (i.e., docstring) at macroexpansion time. They
;; check that the docstring is a valid deferred i18n form (e.g. [[metabase.util.i18n/deferred-tru]]) so the Setting
;; description will be localized properly when it shows up in the FE admin interface.

(def ^:private allowed-deferred-i18n-forms
  #{`deferred-trs `deferred-tru})

(defn- is-form?
  "Whether `form` is a function call/macro call form starting with a symbol in `symbols`.

    (is-form? #{`deferred-tru} `(deferred-tru \"wow\")) ; -> true"
  [symbols form]
  (when (and (list? form)
             (symbol? (first form)))
    ;; resolve the symbol to a var and convert back to a symbol so we can get the actual name rather than whatever
    ;; alias the current namespace happens to be using
    (let [symb (symbol (resolve (first form)))]
      ((set symbols) symb))))

(defn- valid-trs-or-tru? [desc]
  (is-form? allowed-deferred-i18n-forms desc))

(defn- validate-description-form*
  "Check that `description-form` is a i18n form (e.g. [[metabase.util.i18n/deferred-tru]]).
   If not, return a form for an exception to throw at a later stage.
   The reason for this strange behaviour is that we need to build the exception at compile time, but will only know
   whether we should throw it once all the macro arguments have been evaluated at runtime."
  [description-form]
  (when-not (valid-trs-or-tru? description-form)
    ;; this doesn't need to be i18n'ed because it's a compile-time error.
    `(ex-info (str "defsetting docstrings must be a *deferred* i18n form unless the Setting has"
                   " `:visibility` `:internal`, `:setter` `:none`, or is defined in a test namespace."
                   (format " Got: ^%s %s"
                           (some-> ~description-form class (.getCanonicalName))
                           (pr-str ~description-form)))
              {:description-form ~description-form})))

;; This exists as its own method so that we can stub it in tests
(defn- ns-in-test? [ns-name] (str/ends-with? ns-name "-test"))

(defn- requires-i18n?
  [setting-definition]
  (and (not= (:visibility setting-definition) :internal)
       (not= (:setter setting-definition) :none)
       (not (ns-in-test? (:namespace setting-definition)))))

(defn merge-base
  "Use values in the optional `:base` map as default values for `setting-options`"
  [{:keys [base] :as setting-options}]
  (if-not base
    setting-options
    (do (assert (not (contains? base :export)) ":export? must not be set in :base")
        (merge base (dissoc setting-options :base)))))

(defmacro defsetting
  "Defines a new Setting that will be added to the DB at some point in the future.
  Conveniently can be used as a getter/setter as well

  (defsetting mandrill-api-key (trs \"API key for Mandrill.\"))
  (mandrill-api-key)            ; get the value
  (mandrill-api-key! new-value) ; update the value
  (mandrill-api-key! nil)       ; delete the value

  It also defines `mandrill-api-key-setting`, which holds the Setting's definition. Pass that to the functions in
  [[metabase.settings.definitions]] to get and set the Setting as a value.

  A setting can be set from the Admin Panel or via the corresponding env var, eg. `MB_MANDRILL_API_KEY` for the
  example above.

  You may optionally pass any of the `options` below:

  ###### `:default`

  The default value of the setting. This must be of the same type as the Setting type, e.g. the default for an
  `:integer` setting must be some sort of integer. (default: `nil`)

  ###### `:init`

  A optional 0-arity function which returns the same type as the Setting type, e.g. for an `:integer` setting must be
  some sort of integer. This function will be used to generate an initial value for the setting the first time it is
  accessed. This value will be saved, in case the function is expensive or non-deterministic.

  ###### `:type`

  `:string` (default) or one of the other types that implement [[get-value-of-type]] and [[set-value-of-type]].
  Non-`:string` Settings have special default getters and setters that automatically coerce values to the correct
  types.

  ###### `:visibility`

  Controls where this setting is visible, and who can update it. Possible values are:

    Visibility               | Who Can See It?              | Who Can Update It?
    ------------------------ | ---------------------------- | --------------------
    :public                  | The entire world             | Admins and Settings Managers
    :authenticated           | Logged-in Users              | Admins and Settings Managers
    :settings-manager        | Admins and Settings Managers | Admins and Settings Managers
    :admin-write-public-read | The entire world             | Admins
    :admin-write-authed-read | Logged-in Users              | Admins
    :admin                   | Admins                       | Admins
    :internal                | Nobody                       | No one (usually for env-var-only settings)

  'Settings Managers' are non-admin users with the 'settings' permission, which gives them access to the Settings page
  in the Admin Panel.

  ###### `:export?`

  Whether this Setting is included in the `settings.yaml` of a serialization export, and whether an import sets it.
  See [[unexportable-reason]] for the other conditions.
  It does not apply to Database-local values: the export of their Database decides which of those to include.

  ###### `:getter`

  A custom getter fn, which takes no arguments. Overrides the default implementation. (This can in turn call functions
  in this namespace like methods of [[get-value-of-type]] to invoke the 'parent' getter behavior.)

  ###### `:setter`

  A custom setter fn, which takes a single argument, or `:none` for read-only settings. Overrides the default
  implementation. (This can in turn call methods of [[set-value-of-type!]] to invoke 'parent' setter behavior. Keep in
  mind that the custom setter may be passed `nil`, which should clear the values of the Setting.)

  ###### `:cache?`

  Should this Setting be cached? (default `true`)? Be careful when disabling this, because it could have a very
  negative performance impact. Without it, even [[metabase.settings.core/with-grouped-read]] reads the current value.

  ###### `:sensitive?`

  Is this a sensitive setting, such as a password, that we should never return in plaintext? (Default: `false`).
  Obfuscation is not done by getter functions, but instead by functions that ultimately return these values via the
  API, such as [[writable-settings]] below. (In other words, code in the backend can continue to consume
  sensitive Settings normally; sensitivity is a purely user-facing option.)

  ###### `:database-local`

  The ability of this Setting to be /Database-local/. Valid values are `:only`, `:allowed`, and `:never`. Default:
  `:never`. See docstring for [[metabase.settings.models.setting]] for more information.

  ###### `:driver-feature`

  If non-nil, determines the database driver feature required to use this setting. This is only valid for database-local
  settings (those with `:database-local` set to `:only`). When setting a database-local setting, the system will check
  if the database driver supports the specified feature. If not, an exception will be thrown.

  ###### `:enabled-for-db?`

  Function which takes a specific database, and returns true if this setting should be enabled for it.
  This is only valid for database-local settings. When setting a database-local setting, the system will call this
  function with the database. If it returns false, an exception will be thrown.

  Useful for disabling settings based on database-specific conditions like routing configuration.

  The [[custom-disabled-reasons!]] method can be used to override this exception with explicit reasons, in the case that
  we want to communicate them within the admin panel. This supports multiple reasons so that the frontend can be
  authoritative over their \n  precedence.

  ###### `:user-local`

  Whether this Setting is /User-local/. Valid values are `:only`, `:allowed`, and `:never`. Default: `:never`. See
  docstring for [[metabase.settings.models.setting]] for more info.

  ###### `:deprecated-name`

  A keyword naming a previous version of this setting whose env var and database key are checked as a fallback when
  the primary source is not set. For example, `:deprecated-name :my-old-setting` means `MB_MY_OLD_SETTING` will be
  tried when `MB_MY_NEW_SETTING` is absent, and the `my-old-setting` database key will be tried when `my-new-setting`
  has no value. A deprecation warning is logged when a fallback value is found. The env-var fallback only applies
  when `:can-read-from-env?` is true (the default). The previous name also resolves to this setting wherever a setting
  is looked up by name, such as a `config.yml` file and the settings API; when both names are given together, the
  current one wins. (Default: `nil`).

  ###### `:deprecated`

  If this setting is deprecated, this should contain a string of the Metabase version in which the setting was
  deprecated. A deprecation notice will be logged whenever the setting is written. (Default: `nil`).

  ###### `:on-change`

  Do you want to update something else when this setting changes? Takes a function of 2 arguments, the `old` and `new`
  values as stored: a string, or nil for a setting with no value. Every instance calls it once its cache has the new
  value, so it can't reject the change. By default, nothing happens.

  On the instance that made the change, after a change made in a transaction, as [[set-many!]] makes, it runs on
  another thread once the transaction commits, in the order that the changes reached the cache, and an exception is
  only logged. After a change made outside one, it runs before the write returns, and the caller gets its exception,
  unless handlers of earlier changes have yet to finish: then it waits for them on the other thread.

  On any other instance, it runs when that instance reloads its cache, however the change was made. It runs on another
  thread if the reload happens in a transaction, or if handlers of earlier changes have yet to finish. Otherwise it
  runs on the thread that reloads, which gets its exception.

  ###### `:feature`

  If non-nil, determines the Enterprise feature flag required to use this setting. If the feature is not enabled,
  the setting will behave the same as if `enabled?` returns `false` (see below).

  ###### `enabled?`

  Function which returns true if the setting should be enabled. If it returns false, the setting will throw an
  exception when it is attempted to be set, and will return its default value when read. Defaults to always enabled.

  ###### `audit`

  Keyword that determines what kind of audit log entry should be created when this setting is written. Options are
  `:never`, `:no-value`, `:raw-value`, and `:getter`. User- and database-local settings are never audited. `:getter`
  should be used for most non-sensitive settings, and will log the value returned by its getter, which may be
  the default getter or a custom one. `:raw-value` will audit the raw string value of the setting in the database.
  (default: `:no-value` for most settings; `:never` for user- and database-local settings, settings with no setter,
  and `:sensitive` settings.)

  ###### `include-in-list?`

  Boolean that determines if this setting is included in the list of all settings when settings are listed through
  either the `GET /api/session/properties` or `GET /api/setting` endpoints. `true` by default but should be set to
  false for settings with very large sizes or that are only used in specific places.

  ###### `base`

  A map which can provide values for any of the above options, except for :export?.
  Any top level options will override what's in this base map.
  The use case for this map is sharing strongly coupled options between similar settings, see [[uuid-nonce-base]].

  ##### `:can-read-from-env?`

  Boolean that determines if this setting can be configured from an environment variable.
  If false, a value set in an environment variable will be ignored.
  "
  {:style/indent 1}
  [setting-symbol description & {:as options}]
  {:pre [(symbol? setting-symbol)
         (not (namespace setting-symbol))
         ;; don't put exclamation points in your Setting names. We don't want functions like `exciting!` for the getter
         ;; and `exciting!!` for the setter.
         (not (str/includes? (name setting-symbol) "!"))]}
  (let [;; we need the compile-time description form to check whether it supports i18n
        ;; we only build the ex for now - we must check the runtime expanded setting-definition for whether i18n is required
        maybe-i18n-exception     (validate-description-form* description)
        setting-metadata         {:name        (keyword setting-symbol)
                                  ;; wrap the description form in a thunk, so its result updates with its dependencies
                                  :description `(fn [] ~description)
                                  :namespace   (list 'quote (ns-name *ns*))}
        ;; create symbols for the getter and setter functions e.g. `my-setting` and `my-setting!` respectively.
        ;; preserve metadata from the `setting-symbol` passed to `defsetting`.
        setting-getter-fn-symbol setting-symbol
        setting-setter-fn-symbol (-> (symbol (str (name setting-symbol) \!))
                                     (with-meta (meta setting-symbol)))
        setting-definition-symbol (gensym "setting-")
        definition-var-symbol     (-> (symbol (str (name setting-symbol) "-setting"))
                                      (with-meta (select-keys (meta setting-symbol) [:private])))]
    `(let [setting-options#          (merge (merge-base ~options) ~setting-metadata)
           ~setting-definition-symbol (register-setting! setting-options#)]
       ~@(when maybe-i18n-exception
           [`(when (#'requires-i18n? ~setting-definition-symbol)
               (throw ~maybe-i18n-exception))])
       (def ~definition-var-symbol
         ~(format "The definition of the `%s` Setting, for [[metabase.settings.definitions]]." (name setting-symbol))
         ~setting-definition-symbol)
       (-> (def ~setting-getter-fn-symbol (setting-fn :getter ~setting-definition-symbol))
           (alter-meta! merge (setting-fn-metadata :getter ~setting-definition-symbol)))
       ;; unfortunately we can't evaluate this condition at compile time, as the options might contain runtime forms.
       (when (not= (:setter ~setting-definition-symbol) :none)
         ;; therefore we need to do some runtime skullduggery to ensure the var is only created conditionally
         (-> (intern (:namespace ~setting-definition-symbol)
                     '~setting-setter-fn-symbol
                     (setting-fn :setter ~setting-definition-symbol))
             (alter-meta! merge (setting-fn-metadata :setter ~setting-definition-symbol)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 EXTRA UTIL FNS                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn set-many!
  "Set the value of several Settings at once.

    (set-many! {:mandrill-api-key \"xyz123\", :another-setting \"ABC\"})

  If one can't be set, none of them change. Their `:on-change` handlers run later, on another thread, and can't fail the
  call: see [[defsetting]]."
  [settings]
  ;; the cache takes the changes only once they commit, so a failure leaves nothing in it to undo
  (t2/with-transaction [_conn]
    (doseq [[k v] (without-shadowed-deprecated-names settings)]
      (if (registered? k)
        (metabase.settings.models.setting/set! k v)
        (log/infof "Skipping unregistered setting: %s" (name k)))))
  settings)

(defn- take-snapshot
  "The stored values of one moment, for a grouped read. See [[setting.snapshot/current-snapshot]]."
  []
  ;; A transaction reads the app DB even when it has a view of its own. The view holds the values from its first write
  ;; and its own writes, so it can lack what other transactions committed since.
  (if (app-db/db-is-set-up?)
    (or (when-not (or config/*disable-setting-cache* (app-db/in-transaction?))
          (setting.cache/reloaded-values))
        (settings.db/setting-values-by-key))
    {}))

(defn do-with-grouped-read
  "Calls `thunk` with every Setting read, by any getter, coming from the values stored at one moment. It sees this
  thread's uncommitted writes, initializes no Setting, and refuses writes. A nested call keeps the outer snapshot.
  A Setting that opts out of the cache is read from the app DB, so it can be newer than the others."
  [thunk]
  (if (setting.snapshot/current-snapshot)
    (thunk)
    ;; Copy the user-local values, so that a future that outlives the grouped read doesn't see later changes to the
    ;; caller's atom.
    (let [local-values (atom (user-local-values))]
      (setting.snapshot/do-with-snapshot
       (take-snapshot)
       #(binding [*disable-init*      true
                  *user-local-values* (delay local-values)]
          (thunk))))))

(defn user-facing-value
  "Get the value of a Setting that should be displayed to a User (i.e. via `/api/setting/` endpoints): for Settings set
  via env vars, or Settings whose value has not been set (i.e., Settings whose value is the same as the default value)
  no value is displayed; for sensitive Settings, the value is obfuscated.

  Accepts options:

  * `:getter` -- the getter function to use to fetch the Setting value. By default, uses `setting/get`, which will
  convert the setting to the appropriate type; you can use `(partial get-value-of-type :string)` to get all string
  values of Settings, for example."
  [setting-definition-or-name & {:keys [getter], :or {getter get}}]
  (let [{:keys [sensitive? visibility default], k :name, :as setting} (resolve-setting setting-definition-or-name)
        unparsed-value                                                (get-value-of-type :string k)
        parsed-value                                                  (getter k)
        ;; `default` and `env-var-value` are probably still in serialized form so compare
        value-is-default?                                             (= parsed-value default)
        value-is-from-env-var?                                        (some-> (env-var-value setting) (= unparsed-value))]
    (cond
      (not (current-user-can-access-setting? setting))
      (throw (ex-info (tru "You do not have access to the setting {0}" k) setting))

      ;; Settings set via an env var aren't returned for security purposes.
      (or value-is-default? value-is-from-env-var?)
      nil

      (= visibility :internal)
      (throw (Exception. (tru "Setting {0} is internal" k)))

      sensitive?
      (obfuscate-value parsed-value)

      :else
      parsed-value)))

(defn- set-via-env-var? [setting]
  (some? (env-var-value setting)))

(defn unexportable-reason
  "Why a serialization export never contains the setting, as text for a log message, or nil when it can contain it.
  An export also leaves out a value that an environment variable sets, which this does not check.
  Resolves a name the way a write does, so a snake_case or deprecated name is the setting it names.
  Throws for an unknown setting."
  [setting-definition-or-name]
  (let [setting (resolve-setting setting-definition-or-name)]
    (cond
      (= (:visibility setting) :internal)      "it is internal"
      (not (:export? setting))                 "it is not exported"
      (not (allows-site-wide-values? setting)) "it has no site-wide value")))

(defn- user-facing-info
  [{:keys [default description], k :name, :as setting} & {:as options}]
  (let [[source-env-var] (env-var-source setting)
        from-env?        (some? source-env-var)
        env-name         (or source-env-var (env-var-name setting))]
    {:key            k
     :value          (try
                       (m/mapply user-facing-value setting options)
                       (catch Throwable e
                         (log/errorf "Error fetching value of Setting: %s" (ex-message e))))
     :is_env_setting from-env?
     :env_name       env-name
     :description    (str (description))
     :default        (if from-env?
                       (tru "Using value of env var {0}" (str \$ env-name))
                       default)}))

(defn current-user-readable-visibilities
  "Returns a set of setting visibilities that the current user has read access to."
  []
  (set (concat (if @api/*current-user*
                 authenticated-readable-visibilities
                 anonymous-readable-visibilities)
               (when (has-advanced-setting-access?)
                 [:settings-manager])
               (when api/*is-superuser?*
                 [:admin]))))

(defn current-user-writable-visibilities
  "Returns a set of setting visibilities that the current user has write access to."
  []
  (set (concat []
               (when (has-advanced-setting-access?)
                 non-admin-write-visibilities)
               (when api/*is-superuser?*
                 admin-write-visibilities))))

(defn- user-facing-settings-matching
  "Returns the user facing view of the registered settings satisfying the given predicate"
  [pred options]
  (into
   []
   (comp (filter pred)
         (map #(m/mapply user-facing-info % options)))
   (sort-by :name (vals @registered-settings))))

(defn writable-settings
  "Return a sequence of site-wide Settings maps in a format suitable for consumption by the frontend.
  (For security purposes, this doesn't return the value of a Setting if it was set via env var).

  `options` are passed to [[user-facing-value]].

  This is currently used by `GET /api/setting` (admins and non-admins with Settings access; powers the Admin Settings
  page) so all admin-visible Settings should be included. We *do not* want to return env var values, since admins are
  not allowed to modify them.

  For non-admins with Settings access, only settings with the :public, :authenticated and :settings-manager
  visibilities are returned."
  [& {:as options}]
  ;; ignore Database-local values, but not User-local values
  (let [writable-visibilities (current-user-writable-visibilities)]
    (binding [*database-local-values* nil]
      (user-facing-settings-matching
       (fn [setting]
         (and (contains? writable-visibilities (:visibility setting))
              (not= (:database-local setting) :only)
              (:include-in-list? setting)))
       options))))

(defn exportable-settings
  "The settings that serialization exports, as `{:key :value}` maps with string values.
  Leaves out those with an [[unexportable-reason]], and those whose value an environment variable sets."
  []
  ;; ignore User-local and Database-local values
  (binding [*user-local-values*     (delay (atom nil))
            *database-local-values* nil]
    (into []
          (comp (remove :is_env_setting)
                (map #(select-keys % [:key :value])))
          (user-facing-settings-matching (comp nil? unexportable-reason) {:getter (partial get-value-of-type :string)}))))

(defn can-read-setting?
  "Returns true if a setting can be read according to the provided set of `allowed-visibilities`, and false otherwise.
   `allowed-visibilities` is a set of visibilities that the user can read."
  [setting allowed-visibilities]
  (let [setting (resolve-setting setting)]
    (boolean (and (not (:sensitive? setting))
                  (contains? allowed-visibilities (:visibility setting))))))

(defn user-readable-values-map
  "Returns Settings as a map of setting name -> site-wide value for a given set of [[Visibility]] keywords
  e.g. `#{:public :authenticated}`.

  Settings marked `:sensitive?` (e.g. passwords) are excluded.

  This is currently used by `GET /api/session/properties` and
  in [[metabase.server.routes.index/load-entrypoint-template]]. These are used as read-only sources of Settings for
  the frontend client. For that reason, these Settings *should* include values that come back from environment
  variables, *unless* they are marked `:sensitive?`."
  [visibilities]
  ;; ignore Database-local values, but not User-local values
  (binding [*database-local-values* nil]
    (into
     {}
     (comp (filter (fn [[_setting-name setting]]
                     (and (not (database-local-only? setting))
                          (can-read-setting? setting visibilities)
                          (:include-in-list? setting))))
           (map (fn [[setting-name]]
                  [setting-name (get setting-name)])))
     @registered-settings)))

(defn- redact-parse-ex
  "Substitute an opaque exception to ensure no sensitive information in the raw value is exposed"
  [ex]
  (ex-info (trs "Error of type {0} thrown while parsing a setting" (type ex))
           {:ex-type (type ex)}))

(defmulti may-contain-raw-token?
  "Indicate whether we must redact an exception to avoid leaking sensitive env vars"
  {:arglists '([ex setting])}
  (fn [_ex setting] (:type setting)))

;; fallback to redaction if we have not defined behaviour for a given format
(defmethod may-contain-raw-token? :default [_ _] false)

(defmethod may-contain-raw-token? :boolean [_ _] false)

;; Non EOF exceptions will mention the next character
(defmethod may-contain-raw-token? :csv [ex _] (not (instance? java.io.EOFException ex)))

;; Number parsing exceptions will quote the entire input
(defmethod may-contain-raw-token? :double [_ _] true)
(defmethod may-contain-raw-token? :integer [_ _] true)
(defmethod may-contain-raw-token? :positive-integer [_ _] true)

;; Date parsing may quote the entire input, or a particular sub-portion, e.g. a misspelled month name
(defmethod may-contain-raw-token? :timestamp [_ _] true)

;; Keyword parsing can never fail, but let's be paranoid
(defmethod may-contain-raw-token? :keyword [_ _] true)

(defmethod may-contain-raw-token? :json [ex _]
  (cond
    (instance? JsonEOFException ex) false
    (instance? JsonParseException ex) true
    :else (do (log/warnf "Unexpected exception while parsing JSON: %s" (ex-message ex))
              ;; err on the side of caution
              true)))

(defn- redact-sensitive-tokens [ex raw-value]
  (if (may-contain-raw-token? ex raw-value)
    (redact-parse-ex ex)
    ex))

(defn- validate-setting
  "Test whether the value configured for a given setting can be parsed as the expected type.
   Returns an map containing the exception if an issue is encountered, or nil if the value passes validation."
  [setting]
  (try
    (binding [*disable-init* true]
      (get-value-of-type (:type setting) setting))
    nil
    (catch clojure.lang.ExceptionInfo e
      (let [parse-error (or (ex-cause e) e)
            parse-error (redact-sensitive-tokens parse-error setting)
            env-var?    (set-via-env-var? setting)]
        (assoc (select-keys setting [:name :type])
               :parse-error parse-error
               :env-var? env-var?)))))

(defn warn-about-ignored-csv-lines!
  "Logs a warning when `setting-definition-or-name`, a `:csv` setting, has an env var with lines after the first,
   which are not read.
   [[validate-settings-formatting!]] calls this for every `:csv` setting without a custom getter. A setting whose
   custom getter reads its value with `get-value-of-type :csv` also ignores later lines, so its startup logic can call
   this too."
  [setting-definition-or-name]
  (when-let [[env-var value] (let [setting (resolve-setting setting-definition-or-name)]
                               (and (= :csv (:type setting))
                                    (env-var-source setting)))]
    ;; A first line that does not parse is reported by [[validate-setting]]. Later lines are ignored whether or not
    ;; they parse, so a parse error after the first line counts as one.
    (let [rows               (csv-rows value)
          first-line-parses? (try (some? (seq rows)) (catch Exception _ false))
          more-lines?        (try (some? (next rows)) (catch Exception _ true))]
      (when (and first-line-parses? more-lines?)
        (log/warnf "Only the first line of %s is used. Put comma-separated values on one line." env-var)))))

(defn validate-settings-formatting!
  "Check whether there are any issues with the format of application settings, e.g. an invalid JSON string.

   Note that this will only check settings whose [[defsetting]] forms have already been evaluated."
  []
  ;; A custom getter parses the raw value its own way, so later lines may not be ignored.
  (run! warn-about-ignored-csv-lines! (remove :custom-getter? (vals @registered-settings)))
  (doseq [invalid-setting (keep validate-setting (vals @registered-settings))]
    (if (:env-var? invalid-setting)
      (throw (ex-info (trs "Invalid {0} configuration for setting: {1}"
                           (u/upper-case-en (name (:type invalid-setting)))
                           (name (:name invalid-setting)))
                      (dissoc invalid-setting :parse-error)
                      (:parse-error invalid-setting)))
      (log/warnf "Unable to parse setting %s: %s"
                 (name (:name invalid-setting))
                 (ex-message (:parse-error invalid-setting))))))

(defn- check-not-settings-last-updated
  "Throws for the `settings-last-updated` row, which only [[metabase.settings.models.setting.cache]] writes."
  [setting-key]
  (when (= (name setting-key) setting.cache/settings-last-updated-key)
    (throw (ex-info (tru "You cannot update `settings-last-updated` yourself! This is done automatically.")
                    {:status-code 400
                     :setting-key setting-key}))))

(defn- write-setting-value
  "Store a Setting's `:value` in `:value_with_aad`, encrypted under additional authenticated data naming the setting
  (see [[mdb.setting/setting-aad]]) whenever MB_ENCRYPTION_SECRET_KEY is set -- every setting's, whatever its
  `:encryption` says. That flag describes the legacy `value` column, which is written here too, exactly as it was
  before `value_with_aad` existed: nothing in this version reads it, but a version that predates the column does, and
  keeping it current is what lets that version run alongside this one and what makes rolling back to it lossless.

  A key with no `defsetting` is refused: [[read-setting-value]] would read the row back as no value at all, so there is
  no way to write one that means anything."
  [setting]
  (let [setting-key (:key setting)
        value       (:value setting)
        resolved    (or (maybe-resolve-setting setting-key)
                        (throw (ex-info (tru "Unknown setting: {0}" setting-key)
                                        {:setting-key setting-key})))]
    (check-not-settings-last-updated setting-key)
    (check-site-wide-value-allowed resolved)
    (assoc setting
           :value          (cond-> value (encrypts? resolved) encryption/maybe-encrypt)
           :value_with_aad (some-> value (encryption/maybe-encrypt {:aad (mdb.setting/setting-aad setting-key)})))))

(defn- read-setting-value
  "Take a Setting's `:value` from the `:value_with_aad` it is stored in: decrypted under the additional authenticated
  data naming this setting, strictly, with [[encryption/maybe-decrypt]]. With MB_ENCRYPTION_SECRET_KEY set that column
  is ciphertext for every setting, so a plaintext value -- forged via a direct DB write, or left by a row that has never
  been through `enable-encryption` -- is rejected rather than trusted, and so is a ciphertext moved here from another
  setting's row, since it was authenticated under that setting's name.

  Two rows read as no value at all. One with no `value_with_aad` is a row only a version predating the column has ever
  written. One whose key has no `defsetting` -- a retired setting, one belonging to an edition this instance is not
  running, or a row written straight to the DB in a test -- is not read at all, not even decrypted: nothing can ask
  for such a setting by name, so there is no value to produce and no reason to touch what is stored there."
  [setting]
  (let [setting-key (:key setting)]
    (if (maybe-resolve-setting setting-key)
      (try
        (assoc setting :value (some-> (:value_with_aad setting)
                                      (encryption/maybe-decrypt {:aad (mdb.setting/setting-aad setting-key)})))
        (catch Throwable e
          (throw (ex-info (format "Error reading setting \"%s\": %s" setting-key (ex-message e))
                          {:setting-key setting-key}
                          e))))
      (assoc setting :value nil))))

(t2/define-before-update :model/Setting
  [setting]
  (write-setting-value setting))

(t2/define-before-insert :model/Setting
  [setting]
  (write-setting-value setting))

(t2/define-after-select :model/Setting
  [setting]
  ;; Skip aggregate results (e.g. a `count` row) that carry no `:key` to resolve the setting by.
  (cond-> setting
    (some? (:key setting)) read-setting-value))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-setting! :- :map
  "Insert a Setting row for `setting-key` holding `value` and return it."
  [setting-key :- [:or :keyword :string]
   value       :- :string]
  (settings.db/insert-setting! setting-key value))

(mu/defn update-setting! :- :int
  "Set the value of the Setting with `setting-key` to `value`, returning the number updated."
  [setting-key :- [:or :keyword :string]
   value       :- :string]
  (settings.db/update-setting-value! setting-key value))

(mu/defn delete-setting! :- :int
  "Delete the Setting with `setting-key`, returning the number deleted."
  [setting-key :- [:or :keyword :string]]
  (settings.db/delete-setting! setting-key))

(mu/defn create-settings! :- [:sequential :map]
  "Insert the Setting `rows`, each a key and a value, and return the inserted instances in the order of `rows`."
  [rows :- [:sequential [:map {:closed true} [:key :string] [:value [:maybe :string]]]]]
  (t2/with-transaction [_conn]
    (into [] (mapcat #(settings.db/insert-settings! (vec %))) (partition-all app-db/create-partition-size rows))))

(mu/defn update-settings! :- :nil
  "Apply `rows`, each the key of a Setting and its new value, in one transaction."
  [rows :- [:sequential [:map {:closed true} [:key :string] [:value {:optional true} [:maybe :string]]]]]
  (t2/with-transaction [_conn]
    (settings.db/update-settings! rows))
  nil)

(mu/defn delete-settings! :- :nil
  "Delete the Settings with `setting-keys` in one transaction."
  [setting-keys :- [:sequential :string]]
  (t2/with-transaction [_conn]
    (settings.db/delete-settings! setting-keys))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Setting [_model]
  {:skip?     false
   :transform settings.app-db-copy/transform-setting
   :sequence  false})

(defmethod serialization/spec :model/Setting [_]
  {:schema       ::settings.schema/external-setting
   :identity     [:key]
   :copy         [:value]
   :skip         [:value_with_aad]
   :transform    {:key {:export export-keys
                        :import import-keys}}
   :rows-by-refs serialization/setting-rows-by-refs
   :insert!      create-settings!
   :update!      #(do (update-settings! %) %)
   :delete!      delete-settings!})
