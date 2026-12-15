(ns metabase-enterprise.metabot.doctor.tools.settings
  "The doctor's `settings` tool: it reads any setting of the whole instance, by its name, by its environment variable
  or by words of its description.

  Each line gives the value in effect and where it comes from: an environment variable, a value saved in Metabase, or
  the default. [[metabase-enterprise.metabot.doctor.tools.setting-disclosure]] decides which values show. For the
  other settings, a line shows only whether the setting is set, so a weak model still sees a setting that an
  environment variable sets.

  With no argument the tool shows every setting, and each argument only narrows the result, so the model decides how
  much it reads. The tool sets no limit of its own.

  The tool reads a value only for a line that shows it, and reads it with `read-setting`, which does not run the `:init`
  function of a setting. The getters of `instance-creation` and `gsheets` save a first value when there is none, and the
  getter of `search-engine` can test whether the application database can hold pgvector, in a transaction that it rolls
  back. Each page that an admin opens runs the same getters, so the tool changes nothing that a page does not. The match
  runs on the setting definitions."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase-enterprise.metabot.doctor.tools.setting-disclosure :as disclosure]
   [metabase.metabot.tools.core :as tools]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.quoting :as quoting]
   [metabase.util.string :as u.str])
  (:import
   (java.time.temporal Temporal)))

(set! *warn-on-reflection* true)

(def ^:private max-described
  "The most settings for which a call also shows the first sentence of the description."
  12)

(def ^:private max-value-length
  "The longest text or JSON value that a line shows."
  300)

(defn- site-wide?
  "Whether `setting` has a value for the whole instance, and the settings list of Admin shows it."
  [{:keys [user-local database-local include-in-list?]}]
  (and (not= :only user-local)
       (not= :only database-local)
       include-in-list?))

(defn- readable-settings
  "The definitions of the settings that the tool reads, by name."
  []
  (into (sorted-map) (filter (comp site-wide? val)) @setting/registered-settings))

(defn- explicitly-set?
  "Whether an environment variable or a value saved in Metabase sets `setting`. A default does not set it."
  [setting]
  (contains? #{:env :database} (setting/get-raw-value-source setting)))

(mu/defn source-text :- :string
  "Where the value of `setting`, a setting definition, comes from, as text."
  [setting :- [:map [:name :keyword]]]
  (case (setting/get-raw-value-source setting)
    :env      (str "set by the environment variable " (first (setting/env-var-source setting))
                   " on this node, so it cannot be changed in Admin settings")
    :database "saved in Metabase"
    :default  "the default"
    "no value"))

(def ^:private flag-legends
  "The flags that a line can end with, each with its explanation. The output explains a flag once, not on each line."
  {"env-only"  (str "only its environment variable (`MB_` and the name in upper case, with `_` for `-`) changes it, "
                    "not Admin settings")
   "read-only" (str "Admin settings cannot change it, as Metabase computes it or only its environment variable sets "
                    "it")})

(defn- change-flag
  "The flag, a key of [[flag-legends]], of a `setting` that Admin settings cannot change, else nil. A setting that an
  environment variable sets has no flag, as its [[source-text]] says the same."
  [{:keys [setter custom-getter? can-read-from-env?] :as setting}]
  (when (= :none setter)
    (case (setting/get-raw-value-source setting)
      :env     nil
      :default (if (and can-read-from-env? (not custom-getter?)) "env-only" "read-only")
      "read-only")))

(defn- without-url-credentials
  "`text` with the user name, password and query string of each URL in it removed, as they can hold a token."
  [text]
  (-> text
      (str/replace #"(?i)\b([a-z][a-z0-9+.-]*://)[^/\s@\"]*@" "$1")
      (str/replace #"(?i)(\b[a-z][a-z0-9+.-]*://[^\s\"?]*)\?[^\s\"]*" "$1?[query not shown]")))

(defn- plain-value?
  "Whether `value` cannot hold a secret. A custom getter can return a value of another type than its setting has."
  [value]
  (or (nil? value) (boolean? value) (number? value) (keyword? value) (instance? Temporal value)))

(defn- value-text
  "`value` as a line shows it."
  [value]
  (cond
    (nil? value)                     "no value"
    (keyword? value)                 (name value)
    (plain-value? value)             (str value)
    (and (string? value)
         (str/blank? value))         "\"\""
    :else                            (quoting/quoted
                                      (u.str/elide (without-url-credentials (if (string? value)
                                                                              value
                                                                              (json/encode value)))
                                                   max-value-length))))

(defn- read-value
  "The value of `setting` in effect, or `::unreadable` when its getter throws."
  [{setting-name :name}]
  (try
    (setting/read-setting setting-name)
    (catch Throwable e
      (log/debugf e "The doctor could not read the setting %s" setting-name)
      ::unreadable)))

(def ^:private compared-types
  "The setting types whose stored text equals the text of their value, so a line can tell when the value in effect is
  another value."
  #{:boolean :integer :positive-integer :keyword :string})

(defn- override-text
  "When the value in effect of `setting` is not the value that an environment variable or Metabase stores, a text that
  says so and why, else nil."
  [{:keys [type feature] :as setting} value]
  (when (and (explicitly-set? setting) (compared-types type))
    (let [stored (str/trim (str (setting/get-raw-value setting)))]
      (when (not= stored (str/trim (if (keyword? value) (name value) (str value))))
        (str "; the stored value is " (value-text stored) ", but "
             (if (and feature (not (premium-features/has-feature? feature)))
               (str "the license has no `" (name feature) "` feature, so Metabase uses the default")
               "Metabase computes the value in effect from it and from other settings"))))))

(defn- description-text
  "The first sentence of the English description of `setting`."
  [{:keys [description]}]
  (let [text (binding [i18n/*user-locale* "en"]
               (str/replace (str (description)) #"\s+" " "))]
    (u.str/elide (first (str/split text #"(?<=\.)\s" 2)) 200)))

(defn- setting-line
  "The line of `setting`, with the first sentence of its description when `describe?`."
  [{setting-name :name :as setting} describe?]
  (let [kind  (disclosure/disclosure setting)
        value (when (= :show kind) (read-value setting))
        kind  (cond
                (= ::unreadable value)                                                         :unreadable
                (and (= :show kind) (disclosure/plain-type? setting) (not (plain-value? value))) :withheld
                :else                                                                          kind)]
    (str "- " (name setting-name)
         (if (= :show kind)
           (cond
             (setting/get-raw-value-source setting)
             (str " = " (value-text value) "; " (source-text setting) (override-text setting value))

             (some? value)
             (str " = " (value-text value) "; computed")

             :else
             ": no value")
           (str ": " (source-text setting) "; "
                (case kind
                  :unreadable     "Metabase could not read its value"
                  :secret         "a secret, so its value is not shown"
                  :sign-in-status "`sign_in_status` reads its value"
                  "its value is not shown")))
         (when-let [flag (change-flag setting)]
           (str "; " flag))
         (when describe?
           (str ". " (description-text setting))))))

(defn- haystack
  "The text that a query matches for `setting`: its name, its environment variable, its namespace and its English
  description, in lower case."
  [{setting-name :name :keys [namespace] :as setting}]
  (u/lower-case-en (str/join " " [(name setting-name) (setting/env-var-name setting-name) namespace
                                  (description-text setting)])))

(defn- matches?
  "Whether each word of `query` is in the [[haystack]] of `setting`."
  [query setting]
  (let [text (haystack setting)]
    (every? #(str/includes? text %) (str/split (u/lower-case-en (str/trim query)) #"\s+"))))

(defn- by-key
  "The setting definition of `k`, a setting name or an environment variable, from `settings`, or nil."
  [settings k]
  (let [k (u/lower-case-en (str/trim k))]
    (if (str/starts-with? k "mb_")
      (some (fn [[setting-name setting]]
              (when (= k (u/lower-case-en (setting/env-var-name setting-name))) setting))
            settings)
      (get settings (keyword (str/replace k #"^:" ""))))))

(defn- near-names
  "Up to 5 names of `settings` that share the most parts with `k`."
  [settings k]
  (let [parts (into #{} (filter #(>= (count %) 3)) (str/split (u/lower-case-en k) #"[^a-z0-9]+"))]
    (->> (keys settings)
         (map (fn [setting-name]
                [setting-name (count (filter #(str/includes? (name setting-name) %) parts))]))
         (filter (comp pos? second))
         (sort-by (juxt (comp - second) first))
         (take 5)
         (map (comp name first)))))

(defn- missing-line
  "The line for `k`, a name that is not a setting that the tool reads."
  [settings k]
  (let [registered (by-key @setting/registered-settings k)]
    (str "- " (doctor.common/quoted-name k) ": "
         (cond
           (= :only (:user-local registered))
           "a setting of each user, which this tool does not read"

           (= :only (:database-local registered))
           "a setting of each database, which this tool does not read"

           registered
           "a setting that Metabase does not list in its settings, which this tool does not read"

           (str/starts-with? (u/upper-case-en (str/trim k)) "MB_")
           (str "no setting reads this environment variable. It can be startup configuration, such as of the "
                "application database or the web server, which this tool does not read")

           :else
           (str "no setting has this name"
                (when-let [near (seq (near-names settings k))]
                  (str ". Near names: " (str/join ", " near))))))))

(defn- ordered
  "`found` with the settings that are set first, else in the same order."
  [found]
  (let [{is-set true not-set false} (group-by explicitly-set? found)]
    (concat is-set not-set)))

(defn- found-settings
  "The title of the result, the settings that it has, and the names in `ks` that are not settings that the tool reads."
  [settings {ks :keys :keys [query only_set]}]
  (if (seq ks)
    (let [pairs (map (juxt identity (partial by-key settings)) (distinct ks))]
      ["The settings that you named" (distinct (keep second pairs)) (map first (remove second pairs))])
    (let [query (u/trimmed-string query)]
      [(str (if only_set
              "The settings that an environment variable or a value saved in Metabase sets"
              "The settings of this instance")
            (when query
              (str " that match " (doctor.common/quoted-name query))))
       (ordered (cond->> (vals settings)
                  query    (filter (partial matches? query))
                  only_set (filter explicitly-set?)))
       nil])))

(defn- settings-text
  "The lines of the settings that `args` select, at most `:limit` of them when it is given."
  [{:keys [limit] :as args}]
  (let [settings              (readable-settings)
        [title found missing] (found-settings settings args)
        shown                 (cond->> found limit (take limit))
        more                  (- (count found) (count shown))]
    (str/join
     "\n"
     (concat
      [(str title " (" (count found) (when (pos? more) (str ", " (count shown) " shown")) "). Each line: "
            "the name, the value in effect, and where the value comes from."
            (str/join (for [flag (sort (distinct (keep change-flag shown)))]
                        (str " `" flag "`: " (flag-legends flag) "."))))]
      (map #(setting-line % (<= (count shown) max-described)) shown)
      (when (and (empty? found) (empty? missing))
        ["- none. Call again with other words, or with fewer of them."])
      (map (partial missing-line settings) missing)
      (when (pos? more)
        [(str "(" more " more. Call again with a higher `limit` or with none to see them.)")])))))

(defrecord SettingsTool []
  tools/Tool
  (declaration [_]
    {:name        "settings"
     :description (str "Read settings of this instance: the value in effect of each, and whether an environment "
                       "variable, a value saved in Metabase or the default gives it. Give `keys` to read settings "
                       "by name, such as `site-url`, or by environment variable, such as `MB_SITE_URL`, or give "
                       "`query` to find settings: each word must be in the name, the environment variable, the "
                       "module or the description, such as `saml` or `smtp host`. With neither, it reads all "
                       "settings, about 600 lines. `only_set` leaves out the settings that have their default, so "
                       "`only_set` alone shows what this instance changed. `limit` cuts a long result, with the "
                       "settings that are set first. A secret and a few other values show only whether they are "
                       "set.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:keys {:optional true}
                    [:maybe [:sequential {:description "Setting names or environment variables."}
                             [:string {:min 1}]]]]
                   [:query {:optional true}
                    [:maybe [:string {:description "Words that each setting that the tool returns contains."}]]]
                   [:only_set {:optional true}
                    [:maybe [:boolean {:description (str "Only settings that an environment variable or a value "
                                                         "saved in Metabase sets. It does not apply to `keys`.")}]]]
                   [:limit {:optional true}
                    [:maybe [:int {:min 1 :description "The most settings to return. All of them by default."}]]]]})
  (handle [_ args _ctx]
    (doctor.common/tool-output (settings-text args))))

(def settings-tool
  "The `settings` tool."
  (->SettingsTool))
