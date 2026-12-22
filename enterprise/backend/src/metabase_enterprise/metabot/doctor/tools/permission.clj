(ns metabase-enterprise.metabot.doctor.tools.permission
  "The doctor tool that reads permissions: `permission_status`. It reads what one person, API key or group gets on one
  Database, Table or Collection, and which group gives it.

  Its output holds the names and ids of people, API keys, groups, Databases, Tables and Collections, the email of a
  person, the permission values, the names of the login attributes that row and column security, connection
  impersonation and database routing use, and whether a person has each attribute. It never holds the value of a login
  attribute, or the name of a routing destination Database, which can be such a value."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase-enterprise.permission-debug.core :as permission-debug]
   [metabase.api.common :as api]
   [metabase.metabot.tools.core :as tools]
   [metabase.util :as u]
   [metabase.warehouse-schema.core :as warehouse-schema]))

(set! *warn-on-reflection* true)

(def ^:private max-groups
  "How many groups of a person the tool lists."
  10)

(def ^:private max-tables
  "How many Tables of a Database the tool names."
  10)

(def ^:private max-policies
  "How many row and column security policies the tool lists."
  10)

(def ^:private kinds
  "The kinds of table permission, with their labels."
  [[:view-data "View data"] [:create-queries "Create queries"] [:download-results "Download results"]])

;;; ------------------------------------------------- Errors ---------------------------------------------------

(tools/defrecoverable invalid-arguments!
  "The arguments do not name exactly one person or group and exactly one Database, Table or Collection."
  {:payload [:map {:closed true} [:missing [:enum :subject :target]]]}
  [{:keys [missing]}]
  {:message  (case missing
               :subject "Give exactly one of `user`, `user_id`, `group` and `group_id`."
               :target  "Give exactly one of `database_id`, `table_id` and `collection_id`.")
   :recovery [{:uses #{"permission_status"} :text "Call `permission_status` again with the arguments fixed."}]})

(tools/defrecoverable subject-not-found!
  "No person, API key or group matches the `user` or `group` argument."
  {:payload [:map {:closed true} [:kind [:enum :user :group]]]}
  [{:keys [kind]}]
  {:message  (case kind
               :user  (str "No person or API key has this id, email or full name. Internal and stand-in users are "
                           "not checked.")
               :group "No group has this id or name.")
   :recovery (case kind
               :user  [{:uses #{"permission_status" "user_status"}
                        :text (str "For a person, call `user_status` with a part of the name or of the email to find "
                                   "the account, then call `permission_status` again with its user id as `user_id`.")}
                       {:uses #{"permission_status" "user_status"}
                        :text (str "For an API key, ask the admin for its exact name, as Admin > Settings > "
                                   "Authentication > API keys shows it, and call `permission_status` again with it as "
                                   "`user`. `user_status` finds people only, not API keys.")}]
               :group [{:uses #{"permission_status"}
                        :text (str "Ask the admin for the exact name of the group, and call `permission_status` "
                                   "again.")}])})

;;; --------------------------------------------- Who and what ---------------------------------------------------

(defn- positive-id
  "`text` as a positive id when it has only digits, else nil."
  [text]
  (when (re-matches #"\d{1,18}" text)
    (let [id (parse-long text)]
      (when (pos? id) id))))

(defn- find-subject
  "The person, API key or group that `text` names: `{:found row}`, or `{:candidates rows}` when more than one matches.
  `by-id` and `by-name` read one by id and up to a limit by name. A text of only digits can be an id and a name, as a
  group can be named \"42\", so it is looked up as both."
  [kind text by-id by-name]
  (let [text (str/trim text)
        rows (->> (concat (some-> (positive-id text) by-id vector)
                          (by-name text (inc doctor.common/max-candidates)))
                  (m/distinct-by :id))]
    (case (count rows)
      0 (subject-not-found! {:kind kind})
      1 {:found (first rows)}
      {:candidates rows})))

(defn- named
  "`entity-name`, a name that a person wrote, and `id`, as the tool names a thing."
  [entity-name id]
  (str (doctor.common/quoted-name entity-name) " (id " id ")"))

(defn- user-line [{:keys [id email type common_name is_active is_superuser]}]
  (str (if (= :api-key type) "API key: " "Person: ")
       (doctor.common/quoted-name common_name) " (user id " id ")"
       (when-not (= :api-key type) (str ", " email))
       (if is_active ", active" ", deactivated: cannot sign in")
       (if is_superuser ", an admin" ", not an admin")))

(defn- group-line [{:keys [id name]}]
  (str "Group: " (named name id)))

(defn- candidate-lines [kind rows]
  (if (= :user kind)
    (doctor.common/candidate-lines "People and API keys that match:" (map user-line rows)
                                   "Call again with user_id, which is read only as an id.")
    (doctor.common/candidate-lines "Groups that match:" (map group-line rows)
                                   "Call again with group_id, which is read only as an id.")))

(defn- named-group [{:keys [group-id group-name]}]
  (named group-name group-id))

(defn- table-name [{:keys [schema name]}]
  (str (some-> schema doctor.common/quoted-name (str ".")) (doctor.common/quoted-name name)))

(defn- router-lines
  "A destination Database of database routing has no permissions of its own: they are set on its router Database, and
  nobody, an admin included, can query it directly. The lines name the destination Database only by its id, because
  its name can be the value of a login attribute."
  [{router-id :router_database_id :keys [id]}]
  [(str "Database: id " id ", a destination database of database routing")
   (str "Nobody, an admin included, can query it directly: queries go through the router database (id " router-id
        "), where its permissions are set. Call again with database_id " router-id ".")])

;;; ------------------------------------------------- Values ---------------------------------------------------

(defn- value-text [value]
  (str/replace (name value) "-" " "))

(defn- counts-text
  "`table-values`, `{table-id value}`, as `value on N tables`, the most common value first."
  [table-values]
  (if (empty? table-values)
    "no active tables"
    (str/join ", " (for [[value n] (sort-by (comp - val) (frequencies (vals table-values)))]
                     (str (value-text value) " on " n " " (u/format-plural n "table"))))))

(defn- values-line [values]
  (str/join ", " (for [[kind label] kinds] (str label " " (value-text (get values kind))))))

(defn- counts-line [values]
  (str/join "; " (for [[kind label] kinds] (str label " " (counts-text (get values kind))))))

(defn- kind-lines
  "One line per kind of table permission, with its value in `values` written by `text`."
  [text values]
  (for [[kind label] kinds] (str label ": " (text (get values kind)))))

(defn- baseline-line
  "What a group gives with its `baseline` group, `with`, written by `text`, or \"the same\" when it is equal to what the
  group gives alone, `alone`. Nil when the group has no baseline group: then `with` is nil too."
  [baseline alone with text]
  (when baseline
    (str "With " (named-group baseline) ", which each member is also in: " (if (= alone with) "the same" (text with)))))

(def ^:private other-groups-note
  "Note: Another group of a member can give more access than this group. To check one person, call again with user.")

(defn- attribute-text
  "The login attribute of `policy`. For a person it says if the person has it; `missing?` is nil for a group."
  [{:keys [attribute missing?]}]
  (str "the login attribute " (doctor.common/quoted-name attribute)
       (case missing? true " (missing for this person)" false " (set)" nil "")))

(defn- effect-text
  "Whether `policy` is in effect, after `separator`. `opens` is what another group opens when it is not: \"the table\"
  or \"the database\". Nil for a policy of a group that is in effect."
  [{:keys [enforced? opened-by]} person? separator opens]
  (cond
    (not enforced?) (str separator " not in effect" (when-not person? " for members") ", "
                         (if opened-by (named-group opened-by) "another group") " opens " opens)
    person?         (str separator " in effect")))

(defn- sandbox-filter-text [{:keys [column] :as sandbox-filter}]
  (str "rows filtered by " (doctor.common/quoted-name column) " with " (attribute-text sandbox-filter)))

(defn- sandbox-lines
  "The row and column security `sandboxes`, each with the group that opens its table when it is not in effect. Those in
  effect are first, and of these the ones with a missing login attribute, so the limit does not cut them. For a person,
  `person?` is true and each policy says if it applies."
  [sandboxes person?]
  (if (empty? sandboxes)
    ["Row and column security: none"]
    (concat
     [(str "Row and column security (" (count sandboxes) "):")]
     (doctor.common/capped-lines
      (for [{:keys [table card-id filters] :as sandbox}
            (sort-by (juxt (complement :enforced?) #(not-any? :missing? (:filters %))) sandboxes)]
        (str "- " (named-group sandbox) " on " (table-name table)
             (when-not (:active? table) " (not active in Metabase)")
             (effect-text sandbox person? ":" "the table")
             (when (seq filters)
               (str ", " (str/join ", " (doctor.common/capped-lines
                                         (map sandbox-filter-text (sort-by (complement :missing?) filters))
                                         max-policies
                                         "filters"))))
             (when card-id
               (str ", the results of question id " card-id " replace the table, which can limit rows and columns"))))
      max-policies
      "policies"))))

(defn- impersonation-lines
  "The connection impersonation lines, with `person?` as [[sandbox-lines]] takes it."
  [impersonations person?]
  (if (empty? impersonations)
    ["Connection impersonation: none"]
    (concat
     [(str "Connection impersonation (" (count impersonations) "):")]
     (doctor.common/capped-lines
      (for [impersonation (sort-by (juxt (complement :enforced?) (complement :missing?)) impersonations)]
        (str "- " (named-group impersonation) ": the database role comes from " (attribute-text impersonation)
             (effect-text impersonation person? "," "the database")))
      max-policies
      "policies")
     (when (and (not person?) (some :enforced? impersonations))
       [(str "Note: A member without the login attribute gets an error when the impersonation applies. To check one "
             "member, call again with user.")]))))

(defn- route-lines
  "The database routing lines. A route of a group has no `status`."
  [routes]
  (if (empty? routes)
    ["Database routing: off"]
    (for [{:keys [attribute status destination-id]} routes]
      (str "Database routing: by the login attribute " (doctor.common/quoted-name attribute)
           (case status
             "router"         ", which sends this person's queries to the router database"
             "routed"         (str ", which sends this person's queries to destination database id " destination-id)
             "missing-value"  ", which this person does not have"
             "no-destination" ", whose value names no destination database"
             nil              nil)))))

(defn- refusal-note
  "What Metabase refuses, for one refusal of the policies. `tables` names the Tables with two policies in effect."
  [{:keys [kind message]} person? tables]
  (let [who   (if person? "this person" "each member")
        whose (if person? "of this person" "of a member")]
    (case kind
      "sandbox-and-impersonation"
      (str "Note: Row and column security applies to " who " on a table of this database, and a group has connection "
           "impersonation on it. Metabase refuses each query " whose " on this database: \"Conflicting sandboxing "
           "and impersonation policies found.\"")
      "impersonation-attributes"
      (str "Note: The connection impersonations in effect for " who " use different login attributes. Metabase "
           "refuses each query " whose " on this database: \"Multiple conflicting connection impersonation policies "
           "found for current user\"")
      ;; only a check of a person has it: a group has no value of the login attribute
      "impersonation-role"
      (str "Note: The connection impersonation in effect gives this person no database role that Metabase can use. "
           "Metabase refuses each query of this person on this database: \"" message "\"")
      "two-sandboxes"
      (str "Note: More than one row and column security policy is in effect for " who " on " tables ". A query on a "
           "table with two policies in effect fails."))))

(defn- refused-tables
  "The Tables of the `two-sandboxes` refusals, by the names that `sandboxes` give them."
  [refusals sandboxes]
  (let [id->table (u/index-by :table-id :table sandboxes)]
    (str/join ", " (doctor.common/capped-lines
                    (for [{:keys [table-id]} refusals :when table-id]
                      (str (table-name (id->table table-id)) " (id " table-id ")"))
                    max-tables
                    "tables"))))

(defn- policy-lines
  "The row and column security, connection impersonation and database routing lines, with `person?` as [[sandbox-lines]]
  takes it, and a note for each kind of refusal that the policies cause."
  [{:keys [sandboxes impersonations routes refusals]} person?]
  (concat (sandbox-lines sandboxes person?)
          (impersonation-lines impersonations person?)
          (route-lines routes)
          (for [refusal (m/distinct-by :kind refusals)]
            (refusal-note refusal person? (refused-tables refusals sandboxes)))))

;;; ------------------------------------------------ Collection ------------------------------------------------

(defn- collection-target
  "The Collection with `collection-id`, or nil for the root Collection, `\"root\"`."
  [collection-id]
  (when-not (= "root" collection-id)
    (tools/with-entity {:kind :collection :id collection-id}
      (api/check-404 (permission-debug/collection collection-id)))))

(defn- collection-lines [{:keys [collection-id name rule]}]
  [(str "Collection: " (if collection-id
                         (named name collection-id)
                         "Our analytics (the root collection, collection_id \"root\")")
        (case rule
          "personal"    ", a personal collection"
          "in-personal" ", in a personal collection"
          "tenant"      ", a tenant collection"
          nil           nil))])

(def ^:private collection-note
  (str "Note: Collection access opens the saved content. Its data also needs View data: for a question built in the "
       "query builder on each table that it reads, and for a SQL question, a SQL model or a question based on one, on "
       "every table of the database. A card of a dashboard also needs access to the collection of its own question."))

(defn- person-collection-lines [user collection-id]
  (let [{:keys [value by-rule groups] :as reasons} (permission-debug/collection-reasons (:id user) collection-id)]
    (concat (collection-lines reasons)
            [(str "Access: " value (when by-rule (str ", from a rule and not from a group, as for a personal or tenant "
                                                      "collection")))
             (str "Groups (" (count groups) "):")]
            (doctor.common/capped-lines (for [group (sort-by (complement :applies?) groups)]
                                          (str "- " (named-group group) ": " (:value group)))
                                        max-groups
                                        "groups")
            [collection-note])))

(defn- group-collection-lines [group collection-id]
  (let [{:keys [value baseline with-baseline rule] :as reasons}
        (permission-debug/group-collection-reasons group collection-id)]
    (concat (collection-lines reasons)
            [(str "Access: " value)
             (baseline-line baseline value with-baseline identity)
             (when rule
               (str "Note: Groups give no access to a personal or tenant collection, or to a collection in one. Its "
                    "owner, or each member of its tenant, gets access by a rule. To check one person, call again with "
                    "user."))
             collection-note])))

;;; -------------------------------------------------- Table ---------------------------------------------------

(defn- table-lines [{:keys [id] :as table} database active?]
  [(str "Table: " (table-name table) " (id " id "), database " (named (:name database) (:id database))
        (when-not active? ", not active in Metabase: the newest sync did not find it"))])

(defn- explaining-groups-first
  "`groups`, a person's groups with their `:values`, `{kind {table-id value}}`, with one group for each value of
  `effective`, the values of the person in the same shape, moved to the front: the first of those that give the value on
  the most Tables where the person has it. So the limit does not cut the group that explains an access, or the one that
  blocks View data. `:no` is not looked for, because it is what a group without the permission gives."
  [groups effective]
  (let [counted (for [group groups]
                  [group (frequencies (for [[kind]           kinds
                                            :let             [table-values (get-in group [:values kind])]
                                            [table-id value] (get effective kind)
                                            :when            (= value (get table-values table-id))]
                                        [kind value]))])
        firsts  (for [[kind] kinds
                      value  (distinct (vals (get effective kind)))
                      :when  (not= :no value)
                      :let   [[group counts] (first (sort-by (fn [[_ counts]] (- (get counts [kind value] 0)))
                                                             counted))]
                      :when  (contains? counts [kind value])]
                  group)]
    (m/distinct-by :group-id (concat firsts groups))))

(defn- on-table
  "The values of one Table, `{kind value}`, from `values`, `{kind {table-id value}}`."
  [values table-id]
  (update-vals values #(get % table-id)))

(defn- person-table-lines [user table-id active? database]
  (let [{:keys [tables effective groups] :as reasons}
        (permission-debug/single-table-reasons {:user-id (:id user)} table-id)
        values   (on-table effective table-id)
        applies? (fn [group]
                   (let [view-data (get-in group [:values :view-data table-id])]
                     (and (= view-data (:view-data values)) (not= :blocked view-data))))]
    (concat (table-lines (first tables) database active?)
            (kind-lines value-text values)
            [(str "Groups (" (count groups) "), View data / Create queries / Download results:")]
            (doctor.common/capped-lines (for [group (explaining-groups-first (sort-by (complement applies?) groups)
                                                                             effective)]
                                          (str "- " (named-group group) ": "
                                               (str/join " / " (for [[kind] kinds]
                                                                 (value-text (get-in group [:values kind table-id]))))))
                                        max-groups
                                        "groups")
            (policy-lines reasons true)
            [(str "Note: The SQL editor and saved SQL questions need access to every table of the database. Call again "
                  "with database_id " (:id database) " to check it.")])))

(defn- group-table-lines [group table-id active? database]
  (let [{:keys [tables effective baseline with-baseline] :as reasons}
        (permission-debug/single-table-reasons {:group group} table-id)
        values (on-table effective table-id)]
    (concat (table-lines (first tables) database active?)
            (kind-lines value-text values)
            [(baseline-line baseline values (some-> with-baseline (on-table table-id)) values-line)]
            (policy-lines reasons false)
            [other-groups-note])))

;;; ------------------------------------------------- Database -------------------------------------------------

(defn- differing-table-lines
  "The Tables of `tables` whose values in `effective`, `{kind {table-id value}}`, differ from the most common ones,
  blocked Tables first."
  [tables effective]
  (let [rows      (for [{:keys [id] :as table} tables]
                    [table (into {} (for [[kind] kinds] [kind (get-in effective [kind id])]))])
        common    (some->> (seq rows) (map second) frequencies (apply max-key val) key)
        differing (->> rows
                       (remove #(= common (second %)))
                       (sort-by #(if (= :blocked (:view-data (second %))) 0 1)))]
    (when (seq differing)
      (concat [(str "Tables that differ from the rest (" (count differing) "):")]
              (doctor.common/capped-lines (for [[table values] differing]
                                            (str "- " (table-name table) " (id " (:id table) "): "
                                                 (values-line values)))
                                          max-tables
                                          "tables")))))

(defn- database-lines [database tables]
  [(str "Database: " (doctor.common/label database) ", " (count tables) " active tables")])

(defn- group-count-lines [groups]
  (concat [(str "Groups (" (count groups) "), on how many tables each value:")]
          (doctor.common/capped-lines
           (for [{:keys [values] :as group} groups]
             (str "- " (named-group group) ": " (counts-line values)))
           max-groups
           "groups")))

(defn- native-text [native?]
  (case native? true "yes" false "no" nil "unknown, the database has no active tables"))

(def ^:private saved-sql-label
  "Saved SQL questions, SQL models and questions based on them")

(defn- saved-sql-text [saved-sql?]
  (case saved-sql?
    true  "allowed by View data"
    false "refused, because no single group gives unrestricted View data on every table of this database"
    nil   "unknown, the database has no active tables"))

(defn- person-database-lines [user database]
  (let [{:keys [tables effective groups native? saved-sql? sandboxes] :as reasons}
        (permission-debug/database-reasons {:user-id (:id user)} (:id database))]
    (concat (database-lines database tables)
            (kind-lines counts-text effective)
            [(str "SQL editor and new SQL questions on this database: " (native-text native?))
             (str saved-sql-label ": " (saved-sql-text saved-sql?))]
            (group-count-lines (explaining-groups-first groups effective))
            (differing-table-lines tables effective)
            (policy-lines reasons true)
            [(when (and (false? native?) (seq (filter :enforced? sandboxes)))
               "Note: Row and column security applies to this person. It closes the SQL editor on this database.")])))

(defn- grants-line
  "One line about SQL on a Database: what the grants of a group give, `value`, and what they give with those of its
  `baseline` group, `with-baseline`. `text` writes each of the two."
  [label text {:keys [value with-baseline]} baseline]
  (str label ", from the grants of this group: " (text value)
       (when baseline (str "; with " (named-group baseline) ": " (text with-baseline)))))

(defn- group-database-lines [group database]
  (let [{:keys [tables effective with-baseline baseline native? saved-sql? sandboxes] :as reasons}
        (permission-debug/database-reasons {:group group} (:id database))]
    (concat (database-lines database tables)
            (kind-lines counts-text effective)
            [(baseline-line baseline effective with-baseline counts-line)
             (grants-line "SQL editor and new SQL questions" native-text native? baseline)
             (grants-line saved-sql-label saved-sql-text saved-sql? baseline)]
            (differing-table-lines tables effective)
            (policy-lines reasons false)
            [(when (some :enforced? sandboxes)
               "Note: A member to whom this row and column security applies gets no SQL editor on this database.")
             other-groups-note])))

;;; --------------------------------------------------- Tool ---------------------------------------------------

(defn- unlisted-note
  "Why the lists of Metabase leave out the target, as [[target-of]] gives it, whatever the permissions are. Nil for a
  target that they show."
  [{:keys [table collection]}]
  (cond
    (= :hidden (:data_layer table))
    "Note: This table is hidden in Metabase, so people do not see it where they browse data or start a question."

    (:archived collection)
    "Note: This collection is in the trash, so people do not see it where they browse collections."))

(defn- admin-lines
  "The lines for an admin: full access, and the database `routes` of a person, because routing sends the queries of an
  admin too."
  [subject-line routes]
  (concat [subject-line "Admin: full access to all data and collections of this instance."]
          (when (seq routes)
            (route-lines routes))))

(defn- target-of
  "The one target that `args` names, read: `{:kind :collection :collection row}` (nil for the root),
  `{:kind :table :table row :database row}` or `{:kind :database :database row}`."
  [{:keys [database_id table_id collection_id]}]
  (let [targets (cond-> []
                  database_id   (conj [:database database_id])
                  table_id      (conj [:table table_id])
                  collection_id (conj [:collection collection_id]))]
    (when-not (= 1 (count targets))
      (invalid-arguments! {:missing :target}))
    (let [[kind id] (first targets)]
      (case kind
        :collection {:kind :collection :collection (collection-target id)}
        :table      (let [table (tools/with-entity {:kind :table :id id}
                                  (api/check-404 (warehouse-schema/table id)))]
                      {:kind :table :table table :database (doctor.common/database (:db_id table))})
        :database   {:kind :database :database (doctor.common/database id)}))))

(defn- target-lines
  "The lines for `subject`, `[:user row]` or `[:group row]`, on `target`, as [[target-of]] gives it."
  [[subject-kind subject] {:keys [kind collection table database]}]
  (let [person?       (= :user subject-kind)
        collection-id (:id collection)]
    (case kind
      :collection (if person?
                    (person-collection-lines subject collection-id)
                    (group-collection-lines subject collection-id))
      :table      (if person?
                    (person-table-lines subject (:id table) (:active table) database)
                    (group-table-lines subject (:id table) (:active table) database))
      :database   (if person?
                    (person-database-lines subject database)
                    (group-database-lines subject database)))))

(defn- permission-status
  "What the person or group that `args` names gets on the Database, Table or Collection that it names, as text for the
  model."
  [{:keys [user user_id group group_id] :as args}]
  (when-not (= 1 (count (filter some? [user user_id group group_id])))
    (invalid-arguments! {:missing :subject}))
  (let [target (target-of args)
        [kind {:keys [found candidates]}]
        (cond
          user     [:user (find-subject :user user permission-debug/subject-user permission-debug/subject-users-named)]
          user_id  [:user {:found (or (permission-debug/subject-user user_id)
                                      (subject-not-found! {:kind :user}))}]
          group    [:group (find-subject :group group permission-debug/subject-group
                                         permission-debug/subject-groups-named)]
          group_id [:group {:found (or (permission-debug/subject-group group_id)
                                       (subject-not-found! {:kind :group}))}])
        subject-line (fn [] (if (= :user kind) (user-line found) (group-line found)))]
    (str/join
     "\n"
     (remove nil?
             (cond
               candidates
               (candidate-lines kind candidates)

               ;; Before the admin lines: Metabase refuses a direct query of a destination database, also of an admin.
               (some-> target :database :router_database_id)
               (cons (subject-line) (router-lines (:database target)))

               ;; Before the admin lines: a scoped API key of an admin is refused outside the endpoints of its scope.
               (and (= :user kind) (:api_key_scope found))
               [(subject-line)
                (str "Scope: " (name (:api_key_scope found)) ". Metabase accepts this API key only on the endpoints of "
                     "that scope and refuses it on all other endpoints, so it reads no data and no collections, whatever "
                     "its groups give.")]

               :else
               (concat (if (or (:is_superuser found) (= "admin" (:magic_group_type found)))
                         (admin-lines (subject-line)
                                      (when (= :user kind)
                                        (some->> target :database :id (permission-debug/user-routes (:id found)))))
                         (cons (subject-line) (target-lines [kind found] target)))
                       [(unlisted-note target)]))))))

(defrecord PermissionStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "permission_status"
     :description (str "Read what one person, API key or group gets on one database, table or collection, and which "
                       "group gives it: View data, Create queries and Download results per table, collection access, "
                       "and the row and column security, connection impersonation and database routing that apply. "
                       "Call this when someone cannot see data, a question, a dashboard, a collection or a download "
                       "button, before you ask the admin how permissions are set up. Give one of user, user_id, group "
                       "and group_id, and one of database_id, table_id and collection_id.")
     :scope       doctor.common/agent-doctor-read
     :args        [:map {:closed true}
                   [:user {:optional true}
                    [:maybe [:string {:min         1
                                      :description (str "One person or API key: their user id, email or full name. "
                                                        "Give only one of user, user_id, group and group_id.")}]]]
                   [:user_id {:optional true}
                    [:maybe [:int {:min         1
                                   :description (str "One person or API key by its user id only. Use it when user "
                                                     "lists an account whose name is the id of another account.")}]]]
                   [:group {:optional true}
                    [:maybe [:string {:min 1 :description "One permission group: its id or name."}]]]
                   [:group_id {:optional true}
                    [:maybe [:int {:min         1
                                   :description (str "One permission group by its id only. Use it when group lists "
                                                     "a group whose name is the id of another group.")}]]]
                   [:database_id {:optional true}
                    [:maybe [:int {:min 1 :description "The id of a database."}]]]
                   [:table_id {:optional true}
                    [:maybe [:int {:min 1 :description "The id of a table. Use search to find it."}]]]
                   [:collection_id {:optional true}
                    [:maybe [:or {:description (str "The id of a collection, or \"root\" for Our analytics. "
                                                    "question_status gives the collection of a question, and "
                                                    "read_resource the collection of a dashboard.")}
                             [:int {:min 1}]
                             [:enum "root"]]]]]})
  (handle [_ args _ctx]
    (doctor.common/tool-output (permission-status args))))

(def permission-status-tool
  "The `permission_status` tool."
  (->PermissionStatusTool))
