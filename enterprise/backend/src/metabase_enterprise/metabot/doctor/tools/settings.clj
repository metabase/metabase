(ns metabase-enterprise.metabot.doctor.tools.settings
  "The doctor's `settings` tool: it reads any setting of the whole instance, by its name, by its environment variable
  or by words of its description.

  Each line gives the value in effect and where it comes from: an environment variable, a value saved in Metabase, the
  default, or other settings. When the value in effect is not the one that its source gives, the line says why.
  [[metabase-enterprise.metabot.doctor.tools.setting-disclosure]] decides which values show. For the other settings, a
  line shows only whether the setting is set.

  With no argument the tool shows every setting, and each argument only narrows the result. The tool sets no limit of
  its own.

  The tool also reads a value that it does not show, to tell whether the setting is set. To read a value, it runs the
  getter of the setting, and a getter can save a value."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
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
  "Whether `setting` has a value for the whole instance, and Metabase lists it with its settings."
  [{:keys [user-local database-local include-in-list?]}]
  (and (not= :only user-local)
       (not= :only database-local)
       include-in-list?))

(defn- readable-settings
  "The definitions of the settings that the tool reads, by name."
  []
  (into (sorted-map) (filter (comp site-wide? val)) @setting/registered-settings))

(def ^:private flag-legends
  "The flags that a line can end with, each with its explanation. The output explains a flag once, not on each line."
  {"env-only"  (str "only its environment variable (`MB_` and the name in upper case, with `_` for `-`) changes it, "
                    "not Admin settings")
   "read-only" (str "Admin settings cannot change it, as Metabase computes it or only its environment variable sets "
                    "it")
   "internal"  (str "a setting for the people who run the server, or one that Metabase keeps for itself. Metabase "
                    "shows it nowhere else, so do not send an admin to Admin settings for it. At most its environment "
                    "variable changes it, which on Metabase Cloud only Metabase support can set")})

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
                                      (u.str/elide (doctor.common/without-url-credentials (if (string? value)
                                                                                            value
                                                                                            (json/encode value)))
                                                   max-value-length))))

(defn- read-value
  "The value of `setting` in effect, or `::unreadable` when its getter throws."
  [{setting-name :name}]
  (try
    ;; `read-setting` does not run the `:init` function of the setting. The getters of `instance-creation` and `gsheets`
    ;; save a first value when there is none. The getter of `search-engine` can test whether the application database
    ;; can hold pgvector, in a transaction that it rolls back. A page that an admin opens runs the same getters.
    (setting/read-setting setting-name)
    (catch Throwable e
      (log/debugf e "The doctor could not read the setting %s" setting-name)
      ::unreadable)))

(defn- source-value
  "The value that the environment variable, the saved value or the default of `setting` gives, as the type of the
  setting reads it, or `::unreadable` when its type cannot read it."
  [{setting-type :type :as setting}]
  (try
    (setting/get-value-of-type setting-type setting)
    (catch Throwable _
      ::unreadable)))

(defn- reading
  "What the tool knows of `setting`: the `:source` of its value, the `:source-value` that this source gives, and the
  `:value` in effect. The two values differ when the getter gives another value, or when there is a `:gate`, as
  [[setting/explain]] gives it. `:unused-saved-value?` says that an environment variable hides a saved value."
  [setting]
  (let [{[source :as candidates] :candidates, :keys [gate]} (setting/explain setting)]
    {:setting      setting
     :source       source
     :gate         gate
     :unused-saved-value? (and (= :env source) (boolean (some #{:database} candidates)))
     ;; With no source, `get-value-of-type` runs the `:init` function of the setting, which can save a value.
     :source-value (when source (source-value setting))
     :value        (read-value setting)}))

(mu/defn missing-feature :- [:maybe :string]
  "The name of the license feature that `setting`, a setting definition, needs and this instance does not have, else
  nil. Without it, the setting has its default."
  [{:keys [feature]} :- [:map [:name :keyword]]]
  (when (and feature (not (premium-features/has-feature? feature)))
    (name feature)))

(defn- overridden?
  "Whether the value in effect of a [[reading]] is not the one that its source gives. An empty list or map is the same
  as no value."
  [{:keys [source-value value]}]
  (let [or-nil (fn [x] (when-not (and (coll? x) (empty? x)) x))]
    (and (not= ::unreadable value)
         (not= (or-nil source-value) (or-nil value)))))

(defn- override-text
  "Why the value in effect is not the one that an environment variable or Metabase stores. It shows the stored value
  only when the disclosure `kind` is `:show`."
  [{:keys [gate source-value]} kind]
  (str (when (= :show kind)
         (str "; the stored value is " (value-text source-value)))
       ", but "
       (case (:reason gate)
         :missing-feature (str "the license has no `" (name (:feature gate)) "` feature, so Metabase uses the default")
         :disabled        "this instance cannot use the setting now, so Metabase uses the default"
         "Metabase computes the value in effect from it and from other settings")))

(defn- origin-text
  "Where the value in effect of a [[reading]] comes from. It holds a value only when the disclosure `kind` is `:show`."
  [{:keys [setting source source-value unused-saved-value?] :as a-reading} kind]
  (let [overridden (overridden? a-reading)]
    (case source
      :env      (str "set by the environment variable " (first (setting/env-var-source setting))
                     " on this node, so it cannot be changed in Admin settings"
                     (when unused-saved-value? ", and the value saved in Metabase is not used")
                     (when overridden (override-text a-reading kind)))
      :database (str "saved in Metabase" (when overridden (override-text a-reading kind)))
      (cond
        ;; Metabase does not compute a credential, so another setting holds it, for example `llm-providers`.
        (and overridden (= :secret kind))                   "set through another setting"
        (and overridden (= :show kind) (= :default source)) (str "computed, the default is "
                                                                 (value-text source-value))
        overridden                                          "computed"
        (= :default source)                                 "the default"
        :else                                               "no value"))))

(mu/defn origin-note :- [:maybe :string]
  "Where the value of `setting`, a setting definition, comes from, when an environment variable sets it or when its
  saved value is not the one in effect. Else nil."
  [setting :- [:map [:name :keyword]]]
  (let [{:keys [source] :as a-reading} (reading setting)]
    (when (or (= :env source)
              (and (= :database source) (overridden? a-reading)))
      (origin-text a-reading (disclosure/disclosure setting)))))

(defn- not-default?
  "Whether the value of a [[reading]] is not just the default: an environment variable or a saved value sets it, or a
  setting that can be changed gets its value through another setting."
  [{:keys [setting source] :as a-reading}]
  (or (contains? #{:env :database} source)
      (and (not= :none (:setter setting))
           (overridden? a-reading))))

(defn- flags
  "The flags of a [[reading]], keys of [[flag-legends]]. A setting that an environment variable sets has no `env-only`
  or `read-only`, as its [[origin-text]] says the same."
  [{{:keys [setter custom-getter? can-read-from-env? visibility]} :setting, :keys [source]}]
  (cond-> []
    (and (= :none setter) (not= :env source))
    (conj (if (and (= :default source) can-read-from-env? (not custom-getter?)) "env-only" "read-only"))

    (= :internal visibility)
    (conj "internal")))

(defn- description-text
  "The whole English description of `setting`, on one line."
  [{:keys [description]}]
  (binding [i18n/*user-locale* "en"]
    (str/replace (str (description)) #"\s+" " ")))

(defn- short-description
  "The first sentence of the [[description-text]] of `setting`, as a line shows it."
  [setting]
  (u.str/elide (first (str/split (description-text setting) #"(?<=\.)\s" 2)) 200))

(defn- value-and-origin
  "The part of the line of a [[reading]] after the name: its value, or why the line does not show it, and its origin."
  [{:keys [setting value] :as a-reading}]
  (let [kind (disclosure/disclosure setting)]
    (cond
      (and (= ::unreadable value) (:deprecated setting))
      (str ": removed in Metabase " (:deprecated setting) ", so it has no effect")

      (= ::unreadable value)
      (str ": " (origin-text a-reading :withheld) "; Metabase could not read its value")

      (and (= :show kind) (disclosure/plain-type? setting) (not (plain-value? value)))
      (str ": " (origin-text a-reading :withheld) "; its value is not shown")

      (= :show kind)
      (str (if (nil? value) ": " (str " = " (value-text value) "; ")) (origin-text a-reading kind))

      ;; The line says where a value that it does not show comes from, so a weak model still sees a setting that an
      ;; environment variable sets.
      :else
      (str ": " (origin-text a-reading kind) "; "
           (case kind
             :secret         "a secret, so its value is not shown"
             :sign-in-status "`sign_in_status` reads its value"
             :withheld       "its value is not shown")))))

(defn- setting-line
  "The line of a [[reading]], with the first sentence of the description of its setting when `describe?`."
  [{:keys [setting] :as a-reading} describe?]
  (str "- " (name (:name setting))
       (value-and-origin a-reading)
       (str/join (map #(str "; " %) (flags a-reading)))
       (when describe?
         (str ". " (short-description setting)))))

(defn- haystack
  "The text that a query matches for `setting`: its name, its environment variable, its namespace and its English
  description, in lower case."
  [{setting-name :name setting-ns :namespace :as setting}]
  (u/lower-case-en (str/join " " [(name setting-name) (setting/env-var-name setting-name) setting-ns
                                  (description-text setting)])))

(defn- query-words
  "The words of the trimmed `query`, in lower case."
  [query]
  (str/split (u/lower-case-en query) #"\s+"))

(defn- matches?
  "Whether each of `words`, the [[query-words]] of a query, is in the [[haystack]] of `setting`."
  [words setting]
  (let [text (haystack setting)]
    (every? #(str/includes? text %) words)))

(defn- by-key
  "The setting definition of `k`, a setting name or an environment variable, from `settings`, or nil. The environment
  variable of the `:deprecated-name` of a setting also finds it."
  [settings k]
  (let [k (u/lower-case-en (str/trim k))]
    (if (str/starts-with? k "mb_")
      (m/find-first (fn [{setting-name :name :keys [deprecated-name]}]
                      (some #(= k (u/lower-case-en (setting/env-var-name %)))
                            (remove nil? [setting-name deprecated-name])))
                    (vals settings))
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
  "The line for `k`, a name that is not a setting that the tool reads. It names `k` by its `position` in the `keys` of
  the call, from 1 on, and does not quote it, as [[doctor.common/tool-output]] tells."
  [settings [position k]]
  (let [registered (by-key @setting/registered-settings k)]
    (str "- name " position " of `keys`: "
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

(defn- found-settings
  "The title of the result, the [[reading]] of each setting that it has, and for each name in `ks` that is not a
  setting that the tool reads, its position in `ks`, from 1 on, and the name."
  [settings {ks :keys only-set? :only_set :keys [query]}]
  (if (seq ks)
    ["The settings that you named"
     (map reading (distinct (keep (partial by-key settings) ks)))
     (->> (map-indexed (fn [i k] [(inc i) k]) ks)
          (m/distinct-by second)
          (remove (comp (partial by-key settings) second)))]
    (let [query (u/trimmed-string query)]
      [(str (if only-set?
              "The settings that do not have their default"
              "The settings of this instance")
            (when query
              " that match the `query` of the call"))
       ;; The settings that are set come first. The sort is stable, so the rest of the order stays.
       (sort-by (complement not-default?)
                (cond->> (map reading (cond->> (vals settings)
                                        query (filter (partial matches? (query-words query)))))
                  only-set? (filter not-default?)))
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
            (str/join (for [flag (sort (distinct (mapcat flags shown)))]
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
                       "variable, a value saved in Metabase, the default or other settings give it. Give `keys` to "
                       "read settings by name, such as `site-url`, or by environment variable, such as `MB_SITE_URL`, "
                       "or give "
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
                    [:maybe [:boolean {:description (str "Only settings that do not have their default. It does "
                                                         "not apply to `keys`.")}]]]
                   [:limit {:optional true}
                    [:maybe [:int {:min 1 :description "The most settings to return. All of them by default."}]]]]})
  (handle [_ args _ctx]
    (doctor.common/tool-output (settings-text args))))

(def settings-tool
  "The `settings` tool."
  (->SettingsTool))
